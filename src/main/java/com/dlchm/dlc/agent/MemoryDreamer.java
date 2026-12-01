package com.dlchm.dlc.agent;

import com.dlchm.dlc.config.DlcProperties;
import com.dlchm.dlc.session.Session;
import com.dlchm.dlc.tools.DlcMemoryTools;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.agent.dream.AutoDreamService;
import org.springaicommunity.agent.dream.DreamMode;
import org.springaicommunity.agent.dream.DreamResult;
import org.springaicommunity.agent.dream.DreamState;
import org.springaicommunity.agent.dream.DreamTrigger;
import org.springaicommunity.agent.dream.DreamTriggers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.session.SessionService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Consolidates long-term memory with the agent-utils Dreamer.
 *
 * <h2>What it is for</h2>
 * <p>Saving is the model's call during a conversation, so memory only ever grows:
 * near-duplicates accumulate, a fact that changed leaves its old file behind, and
 * nothing is ever pruned. The Dreamer ({@link AutoDreamService}) is the other
 * direction: it reads a whole memory directory with the memory tools and rewrites it
 * — deduplicate, merge, drop what is stale — in one run. With a session service it
 * can also consult the user's past sessions to check what is still true.</p>
 *
 * <h2>When it runs</h2>
 * <p>Its advisor hook belongs to ChatClient, which this loop does not use, so the
 * trigger is evaluated here: after a user turn completes, for each scope's memory
 * root. It fires when both enough time and enough turns have passed since the last
 * cycle, and it runs in the background, after the turn — never inside it, because it
 * issues its own model requests and rewrites memory the next turn will read.</p>
 *
 * <p>The state lives in the memory root itself ({@code .dream-state.json}), so it is
 * shared by every instance pointing at the same directory, and the service's own lock
 * keeps two processes from dreaming over the same directory at once.</p>
 */
@Component
public class MemoryDreamer {
    private static final Logger log = LoggerFactory.getLogger(MemoryDreamer.class);

    private final DlcMemoryTools memory;
    private final SessionService sessionService;
    private final DlcProperties properties;
    private final AgnesRequestRateLimiter rateLimiter;
    private final ObjectProvider<CodingAgent> agent;
    private final AtomicBoolean running = new AtomicBoolean();
    /** Daemon on purpose: a cycle in flight must not keep a CLI process alive. */
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "memory-dream");
        thread.setDaemon(true);
        return thread;
    });

    public MemoryDreamer(DlcMemoryTools memory, SessionService sessionService, DlcProperties properties,
                         AgnesRequestRateLimiter rateLimiter, ObjectProvider<CodingAgent> agent) {
        this.memory = memory;
        this.sessionService = sessionService;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.agent = agent;
    }

    /**
     * Counts a completed user turn and starts a cycle in the background when the
     * trigger fires. Subagent turns do not count: they are part of the parent's turn.
     */
    public void onTurnCompleted(Session session, int subagentDepth) {
        DlcProperties.DreamConfig config = properties.getDream();
        if (!config.isEnabled() || subagentDepth > 0) return;
        DreamTrigger trigger = DreamTriggers.hoursAndSessions(
                Math.max(1, config.getAfterHours()), Math.max(1, config.getAfterSessions()));
        String userId = session.getUserId();
        for (Path root : roots()) {
            boolean fire;
            try {
                DreamState state = DreamState.load(root).withSessionIncrement();
                fire = trigger.shouldDream(state, Instant.now());
                state.save(root);
            } catch (RuntimeException e) {
                log.debug("Dream state unavailable for {}: {}", root, e.getClass().getSimpleName());
                continue;
            }
            if (fire) start(root, userId);
        }
    }

    /** Runs a cycle on every scope now, regardless of the trigger, and waits for it. */
    public List<String> dreamNow(String userId) {
        List<String> lines = new java.util.ArrayList<>();
        for (Path root : roots()) {
            DreamResult result = dream(root, userId);
            lines.add(rootLabel(root) + ": " + result.status() + " — " + result.summary());
        }
        return lines;
    }

    private void start(Path root, String userId) {
        if (!running.compareAndSet(false, true)) {
            log.info("Memory consolidation already running; skipping {}", root);
            return;
        }
        executor.submit(() -> {
            try {
                DreamResult result = dream(root, userId);
                log.info("Memory consolidation for {}: {} — {}", root, result.status(), result.summary());
            } finally {
                running.set(false);
            }
        });
    }

    private DreamResult dream(Path root, String userId) {
        OpenAiResponsesChatModel model = agent.getObject().currentModel();
        DreamMode mode = "propose".equalsIgnoreCase(properties.getDream().getMode())
                ? DreamMode.PROPOSE : DreamMode.AUTO_APPLY;
        // One fresh service per cycle: it binds a model, which /config can change.
        // ChatClient's call() is non-streaming, which the gateway rejects; the
        // decorator routes it through stream() without changing the Dreamer.
        AutoDreamService service = AutoDreamService.builder(ChatClient.builder(new StreamingCallChatModel(model)))
                .sessionService(sessionService)
                .dreamMode(mode)
                .build();
        rateLimiter.acquire();
        return service.runDreamCycle(root.toString(), userId);
    }

    private List<Path> roots() {
        return List.of(memory.projectRoot(), memory.globalRoot());
    }

    private String rootLabel(Path root) {
        return root.equals(memory.globalRoot()) ? "global" : "project";
    }
}
