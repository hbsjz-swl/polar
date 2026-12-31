package com.dlchm.dlc.agent;

import com.dlchm.dlc.config.DlcProperties;
import com.dlchm.dlc.sandbox.SandboxPathResolver;
import com.dlchm.dlc.session.Session;
import com.dlchm.dlc.session.MarkdownSessionStore;
import com.dlchm.dlc.tools.DlcMemoryTools;
import java.time.Duration;
import java.util.List;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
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
    private volatile OpenAiChatModel model;
    private volatile String baseUrl;
    private volatile String apiKey;
    private volatile String modelName;

    public CodingAgent(ToolCallbackProvider toolCallbacks, SandboxPathResolver pathResolver,
                       DlcMemoryTools memoryTool, DlcProperties properties, String systemPromptTemplate,
                       ApprovalManager approvalManager, MarkdownSessionStore sessionStore,
                       org.springframework.ai.session.SessionService sessionService,
                       AgnesRequestRateLimiter rateLimiter,
                       org.springframework.beans.factory.ObjectProvider<MemoryDreamer> dreamProvider,
                       @Value("${spring.ai.openai.chat.base-url}") String baseUrl,
                       @Value("${spring.ai.openai.api-key}") String apiKey,
                       @Value("${spring.ai.openai.chat.model}") String modelName) {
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
        String url = System.getProperty("spring.ai.openai.chat.base-url");
        String key = System.getProperty("spring.ai.openai.api-key");
        String name = System.getProperty("spring.ai.openai.chat.model");
        if (url != null && !url.isBlank()) baseUrl = url;
        if (key != null && !key.isBlank()) apiKey = key;
        if (name != null && !name.isBlank()) modelName = name;
        model = buildModel();
    }

    /** The model in use right now; replaced whenever {@code /config} changes the connection. */
    public OpenAiChatModel currentModel() {
        return model;
    }

    /** A routing decision uses the configured model without exposing any tools. */
    public String classifyIntent(String instructions, String context) {
        OpenAiChatModel current = model;
        var options = current.getOptions().mutate().toolCallbacks(List.of())
                .maxCompletionTokens(1500).timeout(Duration.ofSeconds(30)).build();
        rateLimiter.acquire();
        var response = new StreamingCallChatModel(current).call(
                new Prompt(List.of(new SystemMessage(instructions), new UserMessage(context)), options));
        return response == null || response.getResult() == null ? "" : response.getResult().getOutput().getText();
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
        return stream(session, userMessage, subagentDepth, roleInstruction, null);
    }

    public Flux<StreamEvent> streamInteractive(Session session, String userMessage,
                                               java.util.Queue<String> updates) {
        return streamInteractive(session, userMessage, updates, null);
    }

    public Flux<StreamEvent> streamInteractive(Session session, String userMessage,
                                               java.util.Queue<String> updates, String resolvedGoal) {
        return streamInteractive(session, userMessage, updates, resolvedGoal, false);
    }

    public Flux<StreamEvent> streamInteractive(Session session, String userMessage,
                                               java.util.Queue<String> updates, String resolvedGoal, boolean headless) {
        return stream(session, userMessage, ExecutionContext.subagentDepth(), null, updates, resolvedGoal, headless);
    }

    private Flux<StreamEvent> stream(Session session, String userMessage, int subagentDepth,
                                     String roleInstruction, java.util.Queue<String> updates) {
        return stream(session, userMessage, subagentDepth, roleInstruction, updates, null, false);
    }

    private Flux<StreamEvent> stream(Session session, String userMessage, int subagentDepth,
                                     String roleInstruction, java.util.Queue<String> updates, String resolvedGoal,
                                     boolean headless) {
        return Flux.create(sink -> {
            OpenAiChatModel current = model;
            if (!sink.isCancelled()) {
                sink.next(new StreamEvent(StreamEvent.Type.TURN_STARTED,
                        "{\"sessionId\":\"" + escape(session.getId()) + "\"}"));
            }
            var task = Schedulers.boundedElastic().schedule(() -> {
                synchronized (session) {
                    try {
                        ExecutionContext.run(session, subagentDepth, headless,
                                () -> loop.run(session, userMessage, sink, current, roleInstruction, updates, resolvedGoal));
                        if (!sink.isCancelled()) {
                            sink.next(new StreamEvent(StreamEvent.Type.TURN_COMPLETED, "{}"));
                        }
                        if (!sink.isCancelled()) sink.complete();
                        // Memory consolidation counts user turns; it starts its own
                        // model requests, so it is queued only once the turn is over.
                        try {
                            if (!(session instanceof com.dlchm.dlc.computer.ComputerTurn))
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

    private OpenAiChatModel buildModel() {
        return chatModel(baseUrl, apiKey, modelName, properties.getMaxCompletionTokens());
    }

    static String chatBaseUrl(String configured) {
        String url = configured.strip().replaceAll("/+$", "");
        var uri = java.net.URI.create(url);
        if (uri.getHost() == null || !java.util.Set.of("https", "http").contains(uri.getScheme())
                || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("请填写有效的 HTTP(S) Chat Completions 服务地址前缀");
        }
        // Existing config files may contain either a full endpoint or the service root.
        String path = uri.getRawPath();
        if (path.endsWith("/responses") || path.endsWith("/chat/completions")) {
            url = url.substring(0, url.length() - (path.endsWith("/responses") ? "/responses" : "/chat/completions").length());
        }
        return url.endsWith("/v1") ? url : url + "/v1";
    }

    static OpenAiChatModel chatModel(String baseUrl, String apiKey, String modelName, int maxTokens) {
        String url = chatBaseUrl(baseUrl);
        var builder = OpenAiChatOptions.builder()
                .baseUrl(url)
                .apiKey(apiKey)
                .model(modelName)
                .timeout(Duration.ofSeconds(180))
                .maxRetries(0)
                .streamUsage(true)
                .strict(false);
        if (maxTokens > 0) {
            builder.maxCompletionTokens(maxTokens);
        }
        return OpenAiChatModel.builder().options(builder.build()).build();
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\")
                .replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
