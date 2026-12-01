package com.dlchm.dlc.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.UnknownPart;

/**
 * In-memory working set for one conversation. The {@link MarkdownSessionStore}
 * owns the durable Markdown copy; keeping this object small makes active turns
 * cheap while allowing a process restart to restore the transcript.
 */
public class Session {
    /**
     * Safety valves only. The 60-message limit used to sit here silently dropped the
     * start of a long task: one turn can hold dozens of tool exchanges, so a single
     * browser task ran past it and lost its own request. The context window is
     * managed by turn-boundary compaction now; these bounds only stop a runaway.
     */
    private static final int MAX_MESSAGES = 2_000;
    private static final int MAX_HISTORY_CHARS = 2_000_000;

    private final String id;
    private final String channelType;
    private final String userId;
    private final List<Message> history = new ArrayList<>();
    private final TaskState taskState = new TaskState();
    /**
     * The messages already in the durable log, by identity. The loop appends to its
     * working list and filters some entries out of the transcript, so a count would
     * drift as soon as one of those is removed; "this very object was written" does not.
     */
    private final Set<Message> logged = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Instant createdAt;
    private volatile Instant lastActiveAt;

    public Session(String channelType, String userId) {
        this(UUID.randomUUID().toString(), channelType, userId);
    }

    public Session(String id, String channelType, String userId) {
        this.id = id;
        this.channelType = channelType;
        this.userId = userId;
        this.createdAt = Instant.now();
        this.lastActiveAt = createdAt;
    }

    public String getId() { return id; }
    public String getChannelType() { return channelType; }
    public String getUserId() { return userId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastActiveAt() { return lastActiveAt; }
    public void touch() { lastActiveAt = Instant.now(); }

    public synchronized List<Message> getHistory() {
        return new ArrayList<>(history);
    }

    /**
     * Cross-turn task memory. Kept outside the transcript so history compaction
     * cannot drop the goal, the user's constraints or the observed facts.
     */
    public TaskState getTaskState() {
        return taskState;
    }

    public synchronized void replaceHistory(List<Message> messages) {
        history.clear();
        history.addAll(messages);
        // The transcript is only ever replaced with what the log already holds: it was
        // loaded from the log, or just appended to it. Objects that were logged before
        // stay logged — the loop keeps working with the originals after their truncated
        // copies were stored, and those must not be appended a second time.
        logged.addAll(messages);
        trimHistory();
        touch();
    }

    /** Whether this very message object has been written to the durable log. */
    public synchronized boolean isLogged(Message message) {
        return logged.contains(message);
    }

    /** Records that a message object is now in the durable log. */
    public synchronized void markLogged(Message message) {
        logged.add(message);
    }

    private void trimHistory() {
        int characters = history.stream().mapToInt(Session::size).sum();
        while (!history.isEmpty() && (history.size() > MAX_MESSAGES || characters > MAX_HISTORY_CHARS)) {
            characters -= size(history.remove(0));
        }
        // A provider conversation cannot start with an orphan tool result or
        // an assistant's function call. Trim through the next user turn.
        while (!history.isEmpty() && !(history.get(0) instanceof UserMessage)) {
            history.remove(0);
        }
    }

    private static int size(Message message) {
        int n = message.getText() == null ? 0 : message.getText().length();
        if (message instanceof AssistantMessage assistant) {
            n += assistant.getToolCalls().stream().mapToInt(c -> c.arguments().length()).sum();
            n += assistant.getParts().stream().mapToInt(Session::partSize).sum();
        } else if (message instanceof ToolResponseMessage tools) {
            n += tools.getResponses().stream().mapToInt(r -> r.responseData().length()).sum();
        }
        return n + 32;
    }

    private static int partSize(MessagePart part) {
        if (part instanceof ReasoningPart reasoning) {
            return length(reasoning.text()) + length(reasoning.summary()) + payloadSize(reasoning.payload());
        }
        if (part instanceof TextPart text) return payloadSize(text.payload());
        if (part instanceof ToolCallPart call) return payloadSize(call.payload());
        if (part instanceof UnknownPart unknown) {
            return length(unknown.rawJson()) + payloadSize(unknown.payload());
        }
        return 0;
    }

    private static int payloadSize(OpaquePayload payload) {
        return payload == null ? 0 : length(payload.data());
    }

    private static int length(String value) {
        return value == null ? 0 : value.length();
    }

    public synchronized void clearHistory() {
        history.clear();
        logged.clear();
        taskState.reset();
        touch();
    }
}
