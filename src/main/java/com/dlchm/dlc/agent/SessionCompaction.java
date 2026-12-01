package com.dlchm.dlc.agent;

import com.dlchm.dlc.session.Session;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.content.MediaContent;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.TokenCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.ai.tokenizer.TokenCountEstimator;
import org.springframework.ai.tool.ToolCallback;

/**
 * Context compaction on top of the Session API (Spring AI 2.1).
 *
 * <h2>What it replaces</h2>
 * <p>The loop used to rewrite its own message list: the turns before the window
 * became one summary {@code UserMessage}, and {@code persist()} then saved that list
 * over the session file. The covered turns were gone — from the model, which is the
 * point, and from disk, which is not. Here the Session API appends a compaction
 * boundary to the log and keeps the covered events; the model sees
 * {@code getActiveMessages()}, the summary plus the kept turns, and
 * {@code conversation_search} can still find what was covered.</p>
 *
 * <h2>How the pieces line up</h2>
 * <ul>
 * <li>{@link TokenCountTrigger} fires on the events' token estimate. It counts events
 * only, so the threshold is the window budget minus the system message and the tool
 * definitions, which take the same window without being events. The estimate is the
 * loop's own ({@link TokenEstimator}), behind the Session API's interface, so the
 * threshold means exactly what it meant before.</li>
 * <li>{@link WindowCompactionStrategy#lastTurns(int)} keeps the last two user turns,
 * as the old {@code findKeepBoundary(messages, 2)} did. It never splits a turn and
 * always keeps the newest one.</li>
 * <li>{@link ChatModelSummarizer} formats the covered events as text and sends one
 * request: no message history is replayed, so it cannot trip the gateway replay
 * compatibility handling. It is handed a {@link StreamingCallChatModel}, because
 * its non-streaming call is rejected by the gateway. On failure it returns nothing
 * and the view is unchanged.</li>
 * </ul>
 *
 * <p>What this cannot do is handled by {@link ContextCompressor}: a single turn that
 * alone exceeds the window, and a summary that failed while the view was already over
 * it.</p>
 */
public final class SessionCompaction {
    private static final Logger log = LoggerFactory.getLogger(SessionCompaction.class);
    private static final String SYSTEM_PROMPT = "压缩对话。保留用户目标、已完成操作、重要路径、待办和失败原因。纯文本，不超过500字。";
    /** The user turn that carries the summary, mirroring the old local summary. */
    private static final String SHADOW_PROMPT = "[上下文摘要]";
    private static final int TURNS_KEPT = 2;
    private static final int SUMMARY_MAX_TOKENS = 800;
    private static final int MIN_TRIGGER_THRESHOLD = 512;

    /** The loop's calibrated char-based estimate, behind the Session API's interface. */
    static final TokenCountEstimator ESTIMATOR = new TokenCountEstimator() {
        @Override
        public int estimate(String text) {
            return TokenEstimator.estimateTokens(text);
        }

        @Override
        public int estimate(MediaContent media) {
            return 0;
        }

        @Override
        public int estimate(Iterable<MediaContent> media) {
            return 0;
        }
    };

    private final SessionService sessionService;
    private final AgnesRequestRateLimiter rateLimiter;
    private final ContextCompressor fallback = new ContextCompressor();

    public SessionCompaction(SessionService sessionService, AgnesRequestRateLimiter rateLimiter) {
        this.sessionService = sessionService;
        this.rateLimiter = rateLimiter;
    }

    /**
     * Compacts the session when the working list is over the window, and reloads the
     * working list from the active view.
     *
     * <p>Callers persist their working list first: the strategy can only cover what is
     * in the log.</p>
     *
     * @return whether the working list changed.
     */
    public boolean compressIfNeeded(Session session, List<Message> messages, ToolCallback[] tools,
                                    int configuredWindow, OpenAiResponsesChatModel model) {
        int threshold = ContextCompressor.compactionThreshold(configuredWindow);
        if (ContextCompressor.estimate(messages, tools) <= threshold) return false;

        int fixedBudget = TokenEstimator.estimateTokens(messages.get(0).getText())
                + TokenEstimator.estimateToolDefs(tools);
        TokenCountTrigger trigger = TokenCountTrigger.builder()
                .threshold(Math.max(MIN_TRIGGER_THRESHOLD, threshold - fixedBudget))
                .tokenCountEstimator(ESTIMATOR)
                .build();
        // Through the streaming decorator: the summarizer issues a non-streaming
        // call(), which the gateway answers with a 500 (see StreamingCallChatModel).
        ChatModelSummarizer summarizer = ChatModelSummarizer.builder(new StreamingCallChatModel(model))
                .chatOptions(model.getOptions().mutate().maxOutputTokens(SUMMARY_MAX_TOKENS).build())
                .systemPrompt(SYSTEM_PROMPT)
                .shadowPrompt(SHADOW_PROMPT)
                .onSummarizationFailure(request -> log.warn(
                        "Session summary request failed; the covered turns stay in the view this turn"))
                .build();
        WindowCompactionStrategy strategy = WindowCompactionStrategy.builder()
                .lastTurns(TURNS_KEPT)
                .tokenCountEstimator(ESTIMATOR)
                .summarizer(summarizer)
                .build();

        rateLimiter.acquire();
        CompactionResult result = sessionService.compact(session.getId(), trigger, strategy);
        boolean changed = false;
        if (!result.isUnchanged()) {
            List<Message> active = sessionService.getActiveMessages(session.getId());
            messages.subList(1, messages.size()).clear();
            messages.addAll(active);
            session.replaceHistory(active);
            changed = true;
            log.info("Session compacted: {} events covered, about {} tokens saved ({} -> {} messages)",
                    result.coveredEventCount(), result.tokensEstimatedSaved(),
                    result.coveredEventCount() + active.size(), active.size());
        }

        // Either the view is still over the window (the current turn alone is too big
        // for a strategy that never cuts a turn) or the summary failed.
        if (ContextCompressor.estimate(messages, tools) > threshold) {
            if (result.isUnchanged() && fallback.replacePrefixLocally(messages)) {
                changed = true;
                log.info("Session compaction unavailable; replaced the earlier turns with a local summary");
            }
            if (ContextCompressor.estimate(messages, tools) > threshold
                    && fallback.summarizeOversizedTurn(messages)) {
                changed = true;
                log.info("The current turn alone exceeds the window; summarised its progress locally");
            }
        }
        return changed;
    }
}
