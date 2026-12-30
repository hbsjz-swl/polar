package com.dlchm.dlc.channel.wecom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dlchm.dlc.agent.CodingAgent;
import com.dlchm.dlc.agent.StreamEvent;
import com.dlchm.dlc.computer.ComputerTurn;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Queue;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class WeComDesktopTest {
    private final CodingAgent agent = mock(CodingAgent.class);
    private final ComputerTurn turn = mock(ComputerTurn.class);
    private final AtomicInteger opened = new AtomicInteger();
    private final BlockingQueue<String> finished = new LinkedBlockingQueue<>();
    private final WeComDesktop router = new WeComDesktop("owner", agent, (req, stream, text, done) -> {
        if (done) finished.add(text);
    }, prompt -> { opened.incrementAndGet(); return turn; });

    private JsonNode body(String user, String type, String id) {
        var node = new ObjectMapper().createObjectNode().put("chattype", type).put("msgid", id);
        node.putObject("from").put("userid", user);
        return node;
    }

    @Test void ownerOnlyAndNoShellFallback() {
        for (var event : java.util.List.of(body("other","single","1"), body("owner","group","2"),
                body("owner","","3"), body("","single","4"))) {
            assertTrue(router.handle(event, "r", "打开飞书", () -> fail("unauthorized")));
        }
        assertFalse(router.handle(body("owner","single","5"), "r", "你好", () -> fail()));
        assertEquals(0, opened.get());
        verifyNoInteractions(agent);
    }

    @Test void privateDesktopRequestAndRedelivery() throws Exception {
        String task = "看下我电脑里打开的飞书软件里 小明给我发的最新消息是什么";
        when(agent.streamInteractive(eq(turn), eq(task), any())).thenReturn(
                Flux.just(new StreamEvent(StreamEvent.Type.TOKEN, "已查看")));
        var event = body("owner","single","a");
        assertTrue(router.handle(event, "r", task, () -> {}));
        assertEquals("已查看", finished.poll(4, TimeUnit.SECONDS));
        assertTrue(router.handle(event, "retry", task, () -> fail()));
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
        router.handle(body("owner","single","a"), "r", "打开飞书", () -> {});
        assertTrue(ready.await(4, TimeUnit.SECONDS));
        router.handle(body("owner","single","b"), "s", "只读不要发", () -> fail());
        assertEquals("只读不要发", updates.get().poll());
        router.handle(body("owner","single","c"), "t", "你停下吧  不对", () -> {});
        verify(turn).stop();
        verify(turn, timeout(2000)).close();
        assertEquals(1, opened.get());
    }

    @Test void unconfiguredChannelNeverStartsDesktop() {
        var disabled = new WeComDesktop("", agent, (a,b,c,d) -> {}, s -> { throw new AssertionError(); });
        assertTrue(disabled.handle(body("owner","single","a"), "r", "查看飞书", () -> fail()));
        assertFalse(disabled.handle(body("owner","single","b"), "r", "你好", () -> fail()));
    }
}
