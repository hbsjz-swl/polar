package com.dlchm.dlc.agent;

import com.dlchm.dlc.config.DlcProperties;
import com.dlchm.dlc.sandbox.SandboxPathResolver;
import com.dlchm.dlc.session.Session;
import com.dlchm.dlc.session.MarkdownSessionStore;
import com.dlchm.dlc.tools.DlcMemoryTools;
import java.time.Duration;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/** Public facade shared by CLI, REST, WebSocket and WeCom channels. */
@Component
public class CodingAgent {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CodingAgent.class);

    private final AgentLoop loop;
    private final DlcProperties properties;
    private final AgnesRequestRateLimiter rateLimiter;
    private final ApprovalManager approvalManager;
    private final MemoryDreamer dreamer;
    private volatile OpenAiResponsesChatModel model;
    private volatile String baseUrl;
    private volatile String apiKey;
    private volatile String modelName;

    public CodingAgent(ToolCallbackProvider toolCallbacks, SandboxPathResolver pathResolver,
                       DlcMemoryTools memoryTool, DlcProperties properties, String systemPromptTemplate,
                       ApprovalManager approvalManager, MarkdownSessionStore sessionStore,
                       org.springframework.ai.session.SessionService sessionService,
                       AgnesRequestRateLimiter rateLimiter,
                       org.springframework.beans.factory.ObjectProvider<MemoryDreamer> dreamProvider,
                       @Value("${spring.ai.openai.responses.base-url}") String baseUrl,
                       @Value("${spring.ai.openai.api-key}") String apiKey,
                       @Value("${spring.ai.openai.responses.model}") String modelName) {
        this.rateLimiter = rateLimiter;
        this.approvalManager = approvalManager;
        this.loop = new AgentLoop(toolCallbacks, pathResolver, memoryTool, properties,
                systemPromptTemplate, rateLimiter, approvalManager, sessionStore, sessionService);
        this.properties = properties;
        // Resolved lazily: the dreamer needs the current model from this agent.
        this.dreamer = dreamProvider.getObject();
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.model = buildModel();
    }

    /** /config changes the model connection without restarting the channels. */
    public synchronized void reloadConfig() {
        String url = System.getProperty("spring.ai.openai.responses.base-url");
        String key = System.getProperty("spring.ai.openai.api-key");
        String name = System.getProperty("spring.ai.openai.responses.model");
        if (url != null && !url.isBlank()) baseUrl = url;
        if (key != null && !key.isBlank()) apiKey = key;
        if (name != null && !name.isBlank()) modelName = name;
        model = buildModel();
    }

    /** The model in use right now; replaced whenever {@code /config} changes the connection. */
    public OpenAiResponsesChatModel currentModel() {
        return model;
    }

    public MemoryDreamer dreamer() {
        return dreamer;
    }

    public void reloadAgentMd() {
        loop.reloadAgentMd();
    }

    public Flux<StreamEvent> stream(Session session, String userMessage) {
        return stream(session, userMessage, ExecutionContext.subagentDepth());
    }

    /**
     * Runs one turn at an explicit subagent depth.
     *
     * <p>The depth has to be captured by the caller and passed in: the turn body
     * runs on a different thread, so the thread-local in {@link ExecutionContext}
     * is already gone by then. Reading it inside the scheduled task would always
     * yield 0 and silently disable the nesting guard.</p>
     */
    public Flux<StreamEvent> stream(Session session, String userMessage, int subagentDepth) {
        return stream(session, userMessage, subagentDepth, null);
    }

    /** Runs a child turn with a role-specific system instruction. */
    public Flux<StreamEvent> stream(Session session, String userMessage, int subagentDepth,
                                    String roleInstruction) {
        return Flux.create(sink -> {
            OpenAiResponsesChatModel current = model;
            if (!sink.isCancelled()) {
                sink.next(new StreamEvent(StreamEvent.Type.TURN_STARTED,
                        "{\"sessionId\":\"" + escape(session.getId()) + "\"}"));
            }
            var task = Schedulers.boundedElastic().schedule(() -> {
                synchronized (session) {
                    try {
                        ExecutionContext.run(session, subagentDepth,
                                () -> loop.run(session, userMessage, sink, current, roleInstruction));
                        if (!sink.isCancelled()) {
                            sink.next(new StreamEvent(StreamEvent.Type.TURN_COMPLETED, "{}"));
                        }
                        if (!sink.isCancelled()) sink.complete();
                        // Memory consolidation counts user turns; it starts its own
                        // model requests, so it is queued only once the turn is over.
                        try {
                            dreamer.onTurnCompleted(session, subagentDepth);
                        } catch (RuntimeException e) {
                            log.warn("Memory consolidation not scheduled: {}", e.getClass().getSimpleName());
                        }
                    } catch (Throwable e) {
                        if (!sink.isCancelled()) {
                            sink.next(new StreamEvent(StreamEvent.Type.TURN_FAILED,
                                    "{\"error\":\"" + escape(String.valueOf(e.getMessage())) + "\"}"));
                            sink.error(e);
                        }
                    }
                }
            });
            sink.onCancel(() -> {
                task.dispose();
                approvalManager.cancelSession(session.getId());
            });
        });
    }

    /** Runs a turn synchronously at the current subagent depth. */
    public String chat(Session session, String userMessage) {
        return chat(session, userMessage, ExecutionContext.subagentDepth());
    }

    public String chat(Session session, String userMessage, int subagentDepth) {
        return chat(session, userMessage, subagentDepth, null);
    }

    public String chat(Session session, String userMessage, int subagentDepth, String roleInstruction) {
        StringBuilder result = new StringBuilder();
        stream(session, userMessage, subagentDepth, roleInstruction)
                .doOnNext(event -> {
                    if (event.type() == StreamEvent.Type.TOKEN) result.append(event.data());
                }).blockLast();
        return result.toString();
    }

    private OpenAiResponsesChatModel buildModel() {
        String url = baseUrl.strip().replaceAll("/+$", "");
        if (!url.endsWith("/v1")) url += "/v1";
        var builder = OpenAiResponsesChatOptions.builder()
                .baseUrl(url)
                .apiKey(apiKey)
                .model(modelName)
                .timeout(Duration.ofSeconds(180))
                .maxRetries(0)
                .reasoningEffort("low")
                .parallelToolCalls(true)
                .strict(false);
        if (properties.getMaxCompletionTokens() > 0) {
            builder.maxOutputTokens(properties.getMaxCompletionTokens());
        }
        return OpenAiResponsesChatModel.builder().options(builder.build()).build();
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\")
                .replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
