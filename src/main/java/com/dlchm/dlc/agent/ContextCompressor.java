package com.dlchm.dlc.agent;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;

/**
 * The window arithmetic and the local fallbacks of context management.
 *
 * <p>Compaction itself is the Session API's ({@link SessionCompaction}): a boundary
 * appended to the log, a model-written summary, cuts only at turn boundaries. What is
 * left here is what that cannot do. The window strategy never splits a turn and always
 * keeps the newest one, so a single turn that is larger than the window stays large;
 * and the summarizer can fail, which leaves the view as it was. Both are handled with
 * a bounded local summary, in memory only: nothing is written to the log, so the next
 * turn sees the full view again and a model summary is attempted again.</p>
 */
public final class ContextCompressor {
    private static final int MAX_SUMMARY_INPUT_CHARS = 24_000;
    private static final int MAX_SUMMARY_CHARS = 2_400;

    /**
     * Ceiling applied to the configured window.
     *
     * <p>Was 32_768, which silently turned a 512K-token model into a 32K one: with a
     * 0.70 ratio the turn compacted at ~23K tokens no matter how much context the model
     * could actually hold, and every long task (multi-line flight search, repeated
     * browser queries) re-compacted every few steps.</p>
     *
     * <p>Now above every window in current use (1M), so the configured value passes
     * through untouched and the ceiling only exists to bound a value that is
     * nonsensical rather than merely large — otherwise a typo like 20000000 would
     * compact far too late and overflow the model.</p>
     */
    static final int MAX_WINDOW_CEILING = 1_048_576;
    /** Compaction fires once the estimate passes this fraction of the effective window. */
    static final double COMPACTION_RATIO = 0.75;

    /** The token count at which compaction fires, derived from the configured window. */
    static int compactionThreshold(int configuredWindow) {
        int budget = Math.max(2_048, Math.min(configuredWindow, MAX_WINDOW_CEILING));
        return (int) (budget * COMPACTION_RATIO);
    }

    /** What the request costs: every message of the working list plus the tool definitions. */
    static int estimate(List<Message> messages, ToolCallback[] tools) {
        return TokenEstimator.estimateMessages(messages) + TokenEstimator.estimateToolDefs(tools);
    }

    /**
     * Replaces everything before the current turn with a local summary: the fallback
     * for a summary request that failed while the view was already over the window.
     * Messages already logged stay in the log; only this turn's working copy shrinks.
     */
    boolean replacePrefixLocally(List<Message> messages) {
        int lastUser = findKeepBoundary(messages, 1);
        if (lastUser <= 1) return false;
        replacePrefix(messages, lastUser, localSummary(summarizeInput(messages.subList(1, lastUser))));
        return true;
    }

    /**
     * Summarises the current turn itself and restarts the model from the user's
     * request: the fallback for a turn that alone exceeds the window. The completed
     * steps were already logged, so they stay recallable even though the model no
     * longer replays them.
     */
    boolean summarizeOversizedTurn(List<Message> messages) {
        int lastUser = findKeepBoundary(messages, 1);
        if (lastUser <= 0 || lastUser >= messages.size() - 1) return false;
        String progress = localSummary(summarizeInput(messages.subList(lastUser + 1, messages.size())));
        messages.subList(lastUser + 1, messages.size()).clear();
        messages.add(new UserMessage("[本轮执行进度摘要]\n" + progress + "\n请继续完成用户请求。"));
        return true;
    }

    private void replacePrefix(List<Message> messages, int keepFrom, String summary) {
        List<Message> recent = new ArrayList<>(messages.subList(keepFrom, messages.size()));
        Message system = messages.get(0);
        messages.clear();
        messages.add(system);
        messages.add(new UserMessage("[上下文摘要]\n" + limit(summary, MAX_SUMMARY_CHARS)));
        messages.add(new AssistantMessage("已了解之前的对话，请继续。"));
        messages.addAll(recent);
    }

    /** Index of the n-th real user turn counted from the end; 0 when there are fewer. */
    private int findKeepBoundary(List<Message> messages, int turns) {
        int found = 0;
        for (int i = messages.size() - 1; i > 0; i--) {
            if (messages.get(i) instanceof UserMessage user
                    && user.getMedia().isEmpty()
                    && !user.getText().startsWith("[系统提示]")
                    && !user.getText().startsWith("[本轮执行进度摘要]")) {
                if (++found == turns) return i;
            }
        }
        return 0;
    }

    private String summarizeInput(List<Message> messages) {
        List<String> lines = new ArrayList<>();
        int chars = 0;
        for (int i = messages.size() - 1; i >= 0 && chars < MAX_SUMMARY_INPUT_CHARS; i--) {
            Message message = messages.get(i);
            String role = message.getMessageType().name().toLowerCase();
            String content = message.getText();
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                content += " [工具调用: " + assistant.getToolCalls().stream()
                        .map(AssistantMessage.ToolCall::name).toList() + "]";
            } else if (message instanceof ToolResponseMessage tools) {
                content = tools.getResponses().stream()
                        .map(r -> r.name() + ": " + limit(r.responseData(), 250))
                        .reduce("", (a, b) -> a + " " + b);
            }
            String line = "[" + role + "] " + limit(content, message instanceof ToolResponseMessage ? 400 : 1_200);
            if (chars + line.length() > MAX_SUMMARY_INPUT_CHARS) break;
            lines.add(0, line);
            chars += line.length();
        }
        return String.join("\n", lines);
    }

    private String localSummary(String input) {
        if (input == null) return "";
        // Preserve the most recent progress when a model summary is unavailable.
        return input.length() <= MAX_SUMMARY_CHARS
                ? input : "[早期详情已省略]\n" + input.substring(input.length() - MAX_SUMMARY_CHARS);
    }

    private String limit(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "\n[后续内容已省略]";
    }
}
