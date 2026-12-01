package com.dlchm.dlc.agent;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;

/**
 * A {@link ChatModel} whose {@code call()} is answered through {@code stream()}.
 *
 * <h2>Why it exists</h2>
 * <p>The loop only ever streams. Framework code does not: the Session API's
 * {@code ChatModelSummarizer} and ChatClient (which the agent-utils Dreamer is
 * built on) issue a non-streaming {@code call()}. On the agnes gateway that request
 * fails every time with {@code 500: invalid character 'd' looking for beginning of
 * value}, while the same prompt streamed succeeds — verified with one prompt through
 * both paths. Nothing in those callers needs the non-streaming response shape; they
 * read {@code getResult().getOutput().getText()} once.</p>
 *
 * <p>Handing them this decorator keeps their own prompt logic — the summarizer's
 * overlap, shadow prompt and event formatting — intact, and changes only the
 * transport. The earlier local summarizer called {@code call()} too and fell back to
 * a mechanical local summary whenever it failed, so compaction never produced a
 * model-written summary on this gateway without anyone noticing.</p>
 */
public final class StreamingCallChatModel implements ChatModel {
    private final OpenAiResponsesChatModel delegate;

    public StreamingCallChatModel(OpenAiResponsesChatModel delegate) {
        this.delegate = delegate;
    }

    /** Streams the request and returns the aggregated final response. */
    @Override
    public ChatResponse call(Prompt prompt) {
        AtomicReference<ChatResponse> last = new AtomicReference<>();
        // The aggregator re-emits a consolidated chunk after the stream ends; the
        // last one seen carries the whole text, the usage and the finish reason.
        new MessageAggregator().aggregate(delegate.stream(prompt), last::set).blockLast();
        return last.get();
    }

    @Override
    public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
        return delegate.stream(prompt);
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return delegate.getDefaultOptions();
    }
}
