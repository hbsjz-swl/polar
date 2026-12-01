package com.dlchm.dlc.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dlchm.dlc.sandbox.SandboxPathResolver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;

/**
 * Durable, human-readable session storage, laid out as an append-only event log.
 *
 * <p>The file is the {@link SessionRepository} of Spring AI 2.1's Session API. Each
 * record is one {@link SessionEvent}: a message, or a compaction boundary with the
 * summaries that follow it. Nothing older is ever rewritten. Compaction appends a
 * boundary that names, by id, which events the model still sees; the events it covers
 * stay in the file, which is what makes them recallable with {@link EventQuery} long
 * after they left the context window. The previous design replaced the covered turns
 * with the summary and saved that, so one compaction destroyed the only copy of the
 * original text.</p>
 *
 * <p>Provider credentials and application configuration are deliberately not written
 * here. Each record is a single-line JSON entry inside a Markdown document, so the file
 * stays useful to a person and can still be parsed without model APIs. Files written
 * by the previous format (a bare message record, no event wrapper) are read as message
 * events and rewritten in the current format on the next write.</p>
 */
public class MarkdownSessionStore implements SessionRepository {
    private static final Logger log = LoggerFactory.getLogger(MarkdownSessionStore.class);
    private static final String HEADER = "---";
    private static final String JSON_START = "```json";
    private static final String JSON_END = "```";
    /** Sessions have no practical expiry: the TTL is a Session API formality here. */
    private static final Duration SESSION_TTL = Duration.ofDays(3650);

    private final Path sessionsDirectory;
    private final ObjectMapper mapper;
    /** Per-session write locks: a version-checked append must be atomic per log. */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public MarkdownSessionStore(SandboxPathResolver paths) {
        this(paths.getWorkspaceRoot().resolve(".dlc").resolve("sessions"), new ObjectMapper());
    }

    MarkdownSessionStore(Path sessionsDirectory, ObjectMapper mapper) {
        this.sessionsDirectory = sessionsDirectory.toAbsolutePath().normalize();
        this.mapper = mapper;
    }

    public Path getSessionsDirectory() {
        return sessionsDirectory;
    }

    // ==================== DLC-facing API ====================

    /** The transcript the model should see: summaries plus the events after the newest boundary. */
    public List<Message> load(String sessionId) {
        return EventFilter.active().apply(read(sessionId).events()).stream()
                .map(SessionEvent::getMessage).toList();
    }

    /** Load the cross-turn task state. Falls back to an empty state when absent. */
    public TaskState loadTaskState(String sessionId) {
        String json = read(sessionId).header().taskState();
        return json == null || json.isBlank() ? new TaskState() : TaskState.fromJson(json);
    }

    /**
     * Sync the session's header (owner, task state, activity time) and create the file
     * when it does not exist yet. The event log is left as it is: events are appended
     * through the repository methods, never replaced from the in-memory transcript.
     */
    public void save(Session session) {
        Objects.requireNonNull(session, "session");
        synchronized (lock(session.getId())) {
            LogFile current = read(session.getId());
            Header header = current.header()
                    .withOwner(session.getChannelType(), session.getUserId())
                    .withCreatedAt(session.getCreatedAt())
                    .withTaskState(session.getTaskState().toJson());
            write(session.getId(), header, current.events(), current.version());
            session.touch();
        }
    }

    /** Forget the conversation: an empty log. The file stays, so the session id does. */
    public void clear(Session session) {
        Objects.requireNonNull(session, "session");
        synchronized (lock(session.getId())) {
            LogFile current = read(session.getId());
            Header header = current.header()
                    .withOwner(session.getChannelType(), session.getUserId())
                    .withTaskState(session.getTaskState().toJson());
            // The version still advances: an append prepared against the old log must
            // not land on the cleared one.
            write(session.getId(), header, List.of(), current.version() + 1);
            session.touch();
        }
    }

    /**
     * Copy a whole log — covered events and boundaries included — into another session
     * file, so a fork can recall what its source had already compacted away.
     */
    public void copyLog(String sourceId, Session target) {
        Objects.requireNonNull(target, "target");
        synchronized (lock(sourceId)) {
            LogFile source = read(sourceId);
            List<SessionEvent> events = source.events().stream()
                    .map(e -> withSession(e, target.getId())).toList();
            synchronized (lock(target.getId())) {
                Header header = new Header(target.getChannelType(), target.getUserId(),
                        target.getCreatedAt(), target.getTaskState().toJson());
                write(target.getId(), header, events, source.version());
                target.touch();
            }
        }
    }

    /**
     * Append events with the compare-and-set the log defines, retrying when another
     * writer moved the version first. Callers hold the session, so a conflict is rare;
     * a few rounds bound it either way.
     */
    public void append(String sessionId, List<SessionEvent> events) {
        if (events == null || events.isEmpty()) return;
        for (int attempt = 0; ; attempt++) {
            if (appendEvents(sessionId, events, getEventVersion(sessionId))) return;
            if (attempt >= 4) {
                throw new IllegalStateException("Session log kept changing while appending: " + sessionId);
            }
        }
    }

    public List<SessionFile> list() {
        if (!Files.isDirectory(sessionsDirectory)) return List.of();
        List<SessionFile> result = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(sessionsDirectory, "*.md")) {
            for (Path file : stream) {
                try {
                    String id = readHeader(Files.readAllLines(file, StandardCharsets.UTF_8), "session_id")
                            .orElseGet(() -> decodeFileId(file));
                    String updated = readHeader(Files.readAllLines(file, StandardCharsets.UTF_8), "updated_at")
                            .orElse("");
                    result.add(new SessionFile(id, updated, file));
                } catch (Exception ignored) {
                    // A partially written file should not hide the other sessions.
                }
            }
        } catch (IOException e) {
            log.debug("Cannot list sessions: {}", e.getClass().getSimpleName());
        }
        result.sort((a, b) -> b.updatedAt().compareTo(a.updatedAt()));
        return Collections.unmodifiableList(result);
    }

    public Optional<Path> findFile(String sessionId) {
        Path file = fileFor(sessionId);
        return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    // ==================== SessionRepository (Spring AI 2.1) ====================

    @Override
    public org.springframework.ai.session.Session save(org.springframework.ai.session.Session session) {
        synchronized (lock(session.id())) {
            LogFile current = read(session.id());
            Header header = current.header()
                    .withOwner(text(session.metadata().get("channel")), text(session.metadata().get("user")))
                    .withCreatedAt(session.createdAt());
            write(session.id(), header, current.events(), current.version());
        }
        return session;
    }

    @Override
    public boolean saveIfAbsent(org.springframework.ai.session.Session session) {
        synchronized (lock(session.id())) {
            if (Files.isRegularFile(fileFor(session.id()))) return false;
            Header header = new Header(text(session.metadata().get("channel")),
                    text(session.metadata().get("user")), session.createdAt(), null);
            write(session.id(), header, List.of(), 0);
            return true;
        }
    }

    @Override
    public org.springframework.ai.session.Session findById(String sessionId) {
        synchronized (lock(sessionId)) {
            if (!Files.isRegularFile(fileFor(sessionId))) return null;
            Header header = read(sessionId).header();
            Instant createdAt = header.createdAt() == null ? Instant.now() : header.createdAt();
            return org.springframework.ai.session.Session.builder().id(sessionId).createdAt(createdAt)
                    .expiresAt(createdAt.plus(SESSION_TTL))
                    .metadata(Map.of("channel", Objects.requireNonNullElse(header.channel(), ""),
                            "user", Objects.requireNonNullElse(header.user(), "")))
                    .build();
        }
    }

    @Override
    public List<org.springframework.ai.session.Session> findByMetadata(String name, String value) {
        List<org.springframework.ai.session.Session> result = new ArrayList<>();
        for (SessionFile file : list()) {
            org.springframework.ai.session.Session session = findById(file.id());
            if (session != null && Objects.equals(value, session.metadata().get(name))) result.add(session);
        }
        return result;
    }

    @Override
    public void delete(String sessionId) {
        synchronized (lock(sessionId)) {
            try {
                Files.deleteIfExists(fileFor(sessionId));
            } catch (IOException e) {
                log.warn("Cannot delete session {}: {}", sessionId, e.getClass().getSimpleName());
            }
        }
    }

    @Override
    public int deleteExpiredSessions(Instant before) {
        // Sessions do not expire: a transcript the user may resume tomorrow is not TTL state.
        return 0;
    }

    @Override
    public void appendEvent(SessionEvent event) {
        Objects.requireNonNull(event, "event");
        appendEvents(event.getSessionId(), List.of(event), getEventVersion(event.getSessionId()));
    }

    @Override
    public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
        Objects.requireNonNull(events, "events");
        synchronized (lock(sessionId)) {
            LogFile logFile = read(sessionId);
            if (logFile.version() != expectedVersion) return false;
            Set<String> ids = new HashSet<>();
            logFile.events().forEach(e -> ids.add(e.getId()));
            List<SessionEvent> appended = new ArrayList<>(logFile.events());
            for (SessionEvent event : events) {
                if (!sessionId.equals(event.getSessionId())) {
                    throw new IllegalArgumentException("Event " + event.getId() + " belongs to session "
                            + event.getSessionId() + ", not " + sessionId);
                }
                // The id is the unit of idempotence: re-delivering an event is a no-op.
                if (!ids.add(event.getId())) continue;
                appended.add(event);
            }
            if (appended.size() == logFile.events().size()) return true;
            write(sessionId, logFile.header(), appended, logFile.version() + 1);
            return true;
        }
    }

    @Override
    public long getEventVersion(String sessionId) {
        return read(sessionId).version();
    }

    @Override
    public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
        return filter.apply(read(sessionId).events());
    }

    @Override
    public List<SessionEvent> searchEvents(String sessionId, EventQuery query) {
        return query.apply(read(sessionId).events());
    }

    // ==================== File format ====================

    /** The front matter that makes the file addressable, independent of the log. */
    private record Header(String channel, String user, Instant createdAt, String taskState) {
        Header withOwner(String channel, String user) {
            return new Header(isBlank(channel) ? this.channel : channel, isBlank(user) ? this.user : user,
                    createdAt, taskState);
        }

        Header withCreatedAt(Instant created) {
            return new Header(channel, user, created == null ? createdAt : created, taskState);
        }

        Header withTaskState(String state) {
            return new Header(channel, user, createdAt, isBlank(state) ? null : state);
        }
    }

    private record LogFile(Header header, List<SessionEvent> events, long version) {}

    /** One log record: a message, a compaction boundary, or a summary. */
    public record PersistedEvent(String id, String t, String type, PersistedMessage message,
                                  Map<String, Object> payload, Map<String, Object> metadata) {}

    private LogFile read(String sessionId) {
        Path file = fileFor(sessionId);
        if (!Files.isRegularFile(file)) {
            return new LogFile(new Header(null, null, null, null), List.of(), 0);
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            Header header = new Header(null, null, null, null)
                    .withOwner(readHeader(lines, "channel").orElse(null), readHeader(lines, "user").orElse(null))
                    .withCreatedAt(readHeader(lines, "created_at").map(Instant::parse).orElse(null))
                    .withTaskState(readHeader(lines, "task_state").orElse(null));
            List<SessionEvent> events = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                if (!JSON_START.equals(lines.get(i).trim()) || i + 2 >= lines.size()) continue;
                String json = lines.get(++i).trim();
                if (!JSON_END.equals(lines.get(++i).trim())) continue;
                try {
                    JsonNode node = mapper.readTree(json);
                    SessionEvent event = node.has("type")
                            ? decodeEvent(sessionId, mapper.treeToValue(node, PersistedEvent.class))
                            : legacyEvent(sessionId, mapper.treeToValue(node, PersistedMessage.class), events.size());
                    if (event != null) events.add(event);
                } catch (Exception parseError) {
                    log.warn("Skipping invalid record in session {}: {}", sessionId,
                            parseError.getClass().getSimpleName());
                }
            }
            long version = readHeader(lines, "log_version").map(Long::parseLong)
                    // A file from before the versioned log: its event count is the
                    // closest there is to how many appends it has seen.
                    .orElse((long) events.size());
            return new LogFile(header, List.copyOf(events), version);
        } catch (IOException | java.time.DateTimeException e) {
            log.warn("Cannot load session {}: {}", sessionId, e.getClass().getSimpleName());
            return new LogFile(new Header(null, null, null, null), List.of(), 0);
        }
    }

    private void write(String sessionId, Header header, List<SessionEvent> events, long version) {
        StringBuilder markdown = new StringBuilder(1024 + events.size() * 256);
        Instant created = header.createdAt() == null ? Instant.now() : header.createdAt();
        markdown.append(HEADER).append('\n')
                .append("session_id: ").append(safeHeader(sessionId)).append('\n')
                .append("channel: ").append(safeHeader(header.channel())).append('\n')
                .append("user: ").append(safeHeader(header.user())).append('\n')
                .append("created_at: ").append(created).append('\n')
                .append("updated_at: ").append(Instant.now()).append('\n')
                .append("message_count: ").append(EventFilter.active().apply(events).size()).append('\n')
                .append("event_count: ").append(events.size()).append('\n')
                .append("log_version: ").append(version).append('\n')
                .append("task_state: ").append(safeHeader(header.taskState())).append('\n')
                .append(HEADER).append("\n\n")
                .append("# Polar session ").append(sessionId).append("\n\n")
                .append("<!-- This file is generated by Polar. It is an append-only event log: a record is")
                .append(" either a message, or a compaction boundary with the summaries that follow it.")
                .append(" Covered events stay here so they can be recalled. It contains transcript data")
                .append(" only; credentials are never persisted here. -->\n\n");
        int index = 0;
        for (SessionEvent event : events) {
            markdown.append("## Event ").append(++index).append(" · ").append(event.getType().name()).append("\n\n")
                    .append(JSON_START).append('\n');
            try {
                markdown.append(mapper.writeValueAsString(encode(event)));
            } catch (Exception e) {
                log.warn("Cannot serialize event {} in session {}: {}", event.getId(), sessionId,
                        e.getClass().getSimpleName());
                continue;
            }
            markdown.append('\n').append(JSON_END).append("\n\n");
        }
        try {
            Files.createDirectories(sessionsDirectory);
            Path target = fileFor(sessionId);
            Path temporary = Files.createTempFile(sessionsDirectory, target.getFileName().toString(), ".tmp");
            Files.writeString(temporary, markdown, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Cannot persist session {}: {}", sessionId, e.getClass().getSimpleName());
        }
    }

    private PersistedEvent encode(SessionEvent event) {
        PersistedMessage message = event.hasMessage() ? toRecord(event.getMessage()) : null;
        return new PersistedEvent(event.getId(), event.getTimestamp().toString(), event.getType().name(),
                message, event.getPayload(), event.getMetadata());
    }

    private SessionEvent decodeEvent(String sessionId, PersistedEvent record) {
        EventType type = EventType.of(record.type());
        Message message = type.canCarryMessage() && record.message() != null ? restore(record.message()) : null;
        return SessionEvent.builder().id(record.id()).sessionId(sessionId)
                .timestamp(record.t() == null ? Instant.now() : Instant.parse(record.t()))
                .type(type).message(message)
                .payload(record.payload() == null ? Map.of() : record.payload())
                .metadata(record.metadata() == null ? Map.of() : record.metadata())
                .build();
    }

    /** A record from the previous format: a bare message. It becomes a message event. */
    private SessionEvent legacyEvent(String sessionId, PersistedMessage record, int index) {
        Message message = restore(record);
        if (message == null) return null;
        // Deterministic, so reading the same legacy file twice yields the same ids and
        // an append prepared from either read still matches.
        return SessionEvent.builder().id("legacy-" + index).sessionId(sessionId)
                .timestamp(Instant.now()).type(EventType.MESSAGE).message(message).build();
    }

    private SessionEvent withSession(SessionEvent event, String sessionId) {
        SessionEvent.Builder builder = SessionEvent.builder().id(event.getId()).sessionId(sessionId)
                .timestamp(event.getTimestamp()).type(event.getType())
                .payload(event.getPayload()).metadata(event.getMetadata());
        // A boundary carries no message; asking one for it throws.
        if (event.hasMessage()) builder.message(event.getMessage());
        return builder.build();
    }

    private Object lock(String sessionId) {
        return locks.computeIfAbsent(sessionId == null ? "unknown" : sessionId, k -> new Object());
    }

    private Path fileFor(String sessionId) {
        String value = sessionId == null ? "unknown" : sessionId;
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
        return sessionsDirectory.resolve(encoded + ".md").normalize();
    }

    private String decodeFileId(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith(".md")) name = name.substring(0, name.length() - 3);
        try {
            return new String(Base64.getUrlDecoder().decode(name), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return name;
        }
    }

    /** Reads a key from the first front-matter block; the search ends at its closing fence. */
    private static Optional<String> readHeader(List<String> lines, String key) {
        String prefix = key + ":";
        int fences = 0;
        for (String line : lines) {
            if (line.equals(HEADER) && ++fences == 2) break;
            if (line.startsWith(prefix)) return Optional.of(line.substring(prefix.length()).trim());
        }
        return Optional.empty();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    // ==================== Message codec ====================

    private PersistedMessage toRecord(Message message) {
        if (message instanceof UserMessage user) {
            return new PersistedMessage("user", redact(user.getText()), List.of(), List.of());
        }
        if (message instanceof AssistantMessage assistant) {
            List<PersistedToolCall> calls = assistant.getToolCalls().stream()
                    .map(c -> new PersistedToolCall(c.id(), c.type(), c.name(), redact(c.arguments()))).toList();
            List<PersistedAssistantPart> parts = assistant.getParts().stream()
                    .map(this::toAssistantPart)
                    .filter(Objects::nonNull)
                    .toList();
            return new PersistedMessage("assistant", redact(assistant.getText()), calls, List.of(), parts);
        }
        if (message instanceof ToolResponseMessage tools) {
            List<PersistedToolResponse> responses = tools.getResponses().stream()
                    .map(r -> new PersistedToolResponse(r.id(), r.name(), redact(r.responseData()))).toList();
            return new PersistedMessage("tool", "", List.of(), responses);
        }
        return null;
    }

    private Message restore(PersistedMessage record) {
        if (record == null || record.role() == null) return null;
        return switch (record.role().toLowerCase(Locale.ROOT)) {
            case "user" -> new UserMessage(record.text() == null ? "" : record.text());
            case "assistant" -> {
                if (record.assistantParts() != null && !record.assistantParts().isEmpty()) {
                    List<MessagePart> parts = record.assistantParts().stream()
                            .map(this::restoreAssistantPart)
                            .filter(Objects::nonNull)
                            .toList();
                    yield AssistantMessage.builder().parts(parts).build();
                }
                List<AssistantMessage.ToolCall> calls = (record.toolCalls() == null ? List.<PersistedToolCall>of()
                        : record.toolCalls()).stream()
                        .map(c -> new AssistantMessage.ToolCall(c.id(), c.type(), c.name(), c.arguments())).toList();
                yield AssistantMessage.builder().content(record.text() == null ? "" : record.text())
                        .toolCalls(calls).build();
            }
            case "tool" -> {
                List<ToolResponseMessage.ToolResponse> responses = (record.toolResponses() == null
                        ? List.<PersistedToolResponse>of() : record.toolResponses()).stream()
                        .map(r -> new ToolResponseMessage.ToolResponse(r.id(), r.name(), r.responseData())).toList();
                yield ToolResponseMessage.builder().responses(responses).build();
            }
            default -> null;
        };
    }

    private String safeHeader(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ');
    }

    private PersistedAssistantPart toAssistantPart(MessagePart part) {
        if (part instanceof TextPart text) {
            return new PersistedAssistantPart("text", redact(text.text()), null,
                    payloadProvider(text.payload()), payloadKind(text.payload()), payloadData(text.payload()),
                    text.attributes(), null, null);
        }
        if (part instanceof ReasoningPart reasoning) {
            return new PersistedAssistantPart("reasoning", redact(reasoning.text()), redact(reasoning.summary()),
                    payloadProvider(reasoning.payload()), payloadKind(reasoning.payload()), payloadData(reasoning.payload()),
                    reasoning.attributes(), null, null);
        }
        if (part instanceof ToolCallPart toolCall) {
            AssistantMessage.ToolCall call = toolCall.toolCall();
            return new PersistedAssistantPart("tool_call", null, null,
                    payloadProvider(toolCall.payload()), payloadKind(toolCall.payload()), payloadData(toolCall.payload()),
                    toolCall.attributes(), null,
                    new PersistedToolCall(call.id(), call.type(), call.name(), redact(call.arguments())));
        }
        if (part instanceof UnknownPart unknown) {
            return new PersistedAssistantPart("unknown", null, null,
                    payloadProvider(unknown.payload()), payloadKind(unknown.payload()), payloadData(unknown.payload()),
                    unknown.attributes(), redact(unknown.rawJson()), null);
        }
        // Generated media is not part of the current DLC tool protocol. It was not
        // persisted by the older store either, so retain the established behavior.
        return null;
    }

    private MessagePart restoreAssistantPart(PersistedAssistantPart part) {
        if (part == null || part.type() == null) return null;
        OpaquePayload payload = part.payloadData() == null ? null
                : new OpaquePayload(part.payloadProvider(), part.payloadKind(), part.payloadData());
        var attributes = part.attributes() == null ? Map.<String, String>of() : part.attributes();
        return switch (part.type()) {
            case "text" -> new TextPart(part.text(), payload, attributes);
            case "reasoning" -> new ReasoningPart(part.text(), part.summary(), payload, attributes);
            case "tool_call" -> {
                PersistedToolCall call = part.toolCall();
                if (call == null) yield null;
                yield new ToolCallPart(new AssistantMessage.ToolCall(call.id(), call.type(), call.name(),
                        call.arguments()), payload, attributes);
            }
            case "unknown" -> new UnknownPart(part.payloadProvider(), part.payloadKind(), part.rawJson(), payload,
                    attributes);
            default -> null;
        };
    }

    private static String payloadProvider(OpaquePayload payload) {
        return payload == null ? null : payload.provider();
    }

    private static String payloadKind(OpaquePayload payload) {
        return payload == null ? null : payload.kind();
    }

    private static String payloadData(OpaquePayload payload) {
        return payload == null ? null : payload.data();
    }

    private String redact(String value) {
        if (value == null) return "";
        return value
                // The key may carry a suffix ("secret_token=", "passwordHash:"); the
                // earlier pattern only matched the bare keyword, so those leaked.
                .replaceAll("(?i)(api[_-]?key|access[_-]?token|secret|password|authorization)[\\w-]*\\s*([:=])\\s*([^\\s,;]+)",
                        "$1$2[REDACTED]")
                .replaceAll("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+", "Bearer [REDACTED]")
                .replaceAll("\\b(?:sk|ghp|github_pat)-[A-Za-z0-9_=-]{16,}", "[REDACTED]");
    }

    public record SessionFile(String id, String updatedAt, Path path) {}
    public record PersistedMessage(String role, String text, List<PersistedToolCall> toolCalls,
                                   List<PersistedToolResponse> toolResponses,
                                   List<PersistedAssistantPart> assistantParts) {
        public PersistedMessage(String role, String text, List<PersistedToolCall> toolCalls,
                                List<PersistedToolResponse> toolResponses) {
            this(role, text, toolCalls, toolResponses, List.of());
        }
    }
    public record PersistedToolCall(String id, String type, String name, String arguments) {}
    public record PersistedToolResponse(String id, String name, String responseData) {}
    public record PersistedAssistantPart(String type, String text, String summary, String payloadProvider,
                                         String payloadKind, String payloadData,
                                         java.util.Map<String, String> attributes, String rawJson,
                                         PersistedToolCall toolCall) {}
}
