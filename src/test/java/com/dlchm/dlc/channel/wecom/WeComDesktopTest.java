package com.dlchm.dlc.channel.wecom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dlchm.dlc.agent.CodingAgent;
import com.dlchm.dlc.agent.ConversationIntent;
import com.dlchm.dlc.agent.StreamEvent;
import com.dlchm.dlc.computer.ComputerTurn;
import com.dlchm.dlc.session.MarkdownSessionStore;
import com.dlchm.dlc.session.Session;
import com.dlchm.dlc.session.SessionManager;
import com.dlchm.dlc.sandbox.SandboxPathResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Queue;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class WeComDesktopTest {
    private final CodingAgent agent = mock(CodingAgent.class);
    private final ComputerTurn turn = mock(ComputerTurn.class);
    private final AtomicInteger opened = new AtomicInteger();
    private final BlockingQueue<String> finished = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> ordinary = new LinkedBlockingQueue<>();
    private final ConversationIntent.Model model = mock(ConversationIntent.Model.class);
    private final AtomicReference<String> inherited = new AtomicReference<>();
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path workspace;
    private SessionManager sessions;
    private Session session;
    private WeComDesktop router;

    @BeforeEach void setup() {
        var paths = mock(SandboxPathResolver.class);
        when(paths.getWorkspaceRoot()).thenReturn(workspace);
        sessions = new SessionManager(new MarkdownSessionStore(paths));
        session = sessions.getOrCreate("wecom-private", "wecom", "owner");
        when(model.classify(anyString(), anyString())).thenReturn(
                "{\"route\":\"desktop\",\"app\":\"飞书\",\"source\":0}");
        router = new WeComDesktop("owner", agent, sessions, model, (req, stream, text, done) -> {
            if (done) finished.add(text);
        }, (task, app, source, context) -> {
            opened.incrementAndGet();
            inherited.set(source);
            return turn;
        });
    }

    private boolean handle(JsonNode event, String req, String text, Runnable stop) {
        return router.handle(event, req, text, stop, () -> session, (s, msg, headless) -> ordinary.add(msg));
    }

    private JsonNode body(String user, String type, String id) {
        var node = new ObjectMapper().createObjectNode().put("chattype", type).put("msgid", id);
        node.putObject("from").put("userid", user);
        return node;
    }

    @Test void ownerOnlyAndNoShellFallback() {
        for (var event : java.util.List.of(body("other","single","1"), body("owner","group","2"),
                body("owner","","3"), body("","single","4"))) {
            assertTrue(handle(event, "r", "打开飞书", () -> fail("unauthorized")));
        }
        verifyNoInteractions(model);
        when(model.classify(anyString(), anyString())).thenReturn("{\"route\":\"chat\"}");
        assertTrue(handle(body("owner","single","5"), "r", "你好", () -> {}));
        assertEquals("你好", assertDoesNotThrow(() -> ordinary.poll(4, TimeUnit.SECONDS)));
        assertEquals(0, opened.get());
        verifyNoInteractions(agent);
    }

    @Test void privateDesktopRequestAndRedelivery() throws Exception {
        String task = "看下我电脑里打开的飞书软件里 小明给我发的最新消息是什么";
        when(agent.streamInteractive(eq(turn), eq(task), any())).thenReturn(
                Flux.just(new StreamEvent(StreamEvent.Type.TOKEN, "已查看")));
        var event = body("owner","single","a");
        assertTrue(handle(event, "r", task, () -> {}));
        assertEquals("已查看", finished.poll(4, TimeUnit.SECONDS));
        assertTrue(handle(event, "retry", task, () -> fail()));
        assertEquals(1, opened.get());
        verify(turn, timeout(2000)).close();
    }

    @Test void updatesAndStopStayOnOneDesktopTask() throws Exception {
        var updates = new AtomicReference<Queue<String>>();
        var ready = new CountDownLatch(1);
        when(agent.streamInteractive(eq(turn), anyString(), any())).thenAnswer(inv -> {
            updates.set(inv.getArgument(2));
            return Flux.<StreamEvent>never().doOnSubscribe(s -> ready.countDown());
        });
        handle(body("owner","single","a"), "r", "打开飞书", () -> {});
        assertTrue(ready.await(4, TimeUnit.SECONDS));
        handle(body("owner","single","b"), "s", "只读不要发", () -> fail());
        assertEquals("只读不要发", updates.get().poll());
        handle(body("owner","single","c"), "t", "你停下吧  不对", () -> {});
        verify(turn).stop();
        verify(turn, timeout(2000)).close();
        assertEquals(1, opened.get());
    }

    @Test void unconfiguredChannelNeverStartsDesktop() {
        var disabled = new WeComDesktop("", agent, sessions, model, (a,b,c,d) -> {},
                (task, app, source, context) -> { throw new AssertionError(); });
        assertTrue(disabled.handle(body("owner","single","a"), "r", "查看飞书", () -> fail(),
                () -> fail(), (s, msg, headless) -> fail()));
        assertFalse(disabled.handle(body("owner","single","b"), "r", "你好", () -> fail(),
                () -> fail(), (s, msg, headless) -> fail()));
    }

    @Test void routesFollowUpUsingTheRestoredConversation() throws Exception {
        String first = "看看桌面飞书里小为发的最新消息";
        String followUp = "今天有消息吗？";
        when(agent.streamInteractive(eq(turn), anyString(), any())).thenAnswer(inv -> Flux.just(
                new StreamEvent(StreamEvent.Type.TOKEN, "小为上一条消息是昨天发的。")));
        handle(body("owner", "single", "first"), "r", first, () -> {});
        assertEquals("小为上一条消息是昨天发的。", finished.poll(4, TimeUnit.SECONDS));
        sessions.remove(session.getId());
        session = sessions.resume(session.getId(), "wecom", "owner");
        when(model.classify(anyString(), anyString())).thenAnswer(call -> {
            var input = json.readTree(call.getArgument(1, String.class));
            assertEquals(followUp, input.path("latest").path("text").asText());
            assertEquals(first, input.path("history").path(0).path("text").asText());
            assertEquals("小为上一条消息是昨天发的。", input.path("history").path(1).path("text").asText());
            return "{\"route\":\"desktop\",\"app\":\"飞书\",\"source\":1}";
        });
        handle(body("owner", "single", "second"), "s", followUp, () -> {});
        assertNotNull(finished.poll(4, TimeUnit.SECONDS));
        assertEquals(first, inherited.get());
        verify(agent).streamInteractive(eq(turn), eq(followUp), any());
        assertTrue(ordinary.isEmpty());
    }
}
