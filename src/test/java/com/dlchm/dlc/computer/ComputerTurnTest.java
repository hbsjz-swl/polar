package com.dlchm.dlc.computer;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.jna.NativeLibrary;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.springframework.ai.tool.ToolCallback;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.*;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

class ComputerTurnTest {
    static class Fake implements DesktopIO, Desktop {
        boolean approve = true, secure, changed, switchOnApproval;
        AppGrants.Decision decision = AppGrants.Decision.ONCE;
        long pid = 23456789;
        volatile boolean esc;
        volatile Point pointer = new Point();
        int clicks, reviews;
        final java.awt.datatransfer.Clipboard board = new java.awt.datatransfer.Clipboard("mock");
        public java.awt.datatransfer.Clipboard clipboard() { return board; }
        List<String> events = new ArrayList<>();

        public boolean escape() {
            return esc;
        }

        public Window front(boolean elements) {
            return new Window(
                    changed ? 12345678 : pid,
                    "Notes",
                    "demo",
                    new Rectangle(-1600, 10, 1600, 600),
                    secure,
                    List.of(new Element("button", "Next", new Rectangle(-1400, 110, 100, 100))));
        }

        public String windows() {
            return "42 Notes";
        }

        public void window(String command, String target) {
            events.add(command + target);
        }

        public Rectangle[] displays() {
            return new Rectangle[] {new Rectangle(800, 600), new Rectangle(-1600, 0, 1600, 900)};
        }

        public Point pointer() {
            return pointer;
        }

        public BufferedImage createScreenCapture(Rectangle r) {
            return new BufferedImage(r.width, r.height, BufferedImage.TYPE_INT_RGB);
        }

        public void mouseMove(int x, int y) {
            pointer = new Point(x, y);
        }

        public void mousePress(int mask) {
            clicks++;
        }

        public void mouseRelease(int mask) {
            events.add("up");
        }

        public void mouseWheel(int amount) {}

        public void keyPress(int key) {
            events.add("down" + key);
        }

        public void keyRelease(int key) {
            events.add("up" + key);
        }

        public AppGrants.Decision approve(String text, BufferedImage preview, AppGrants.App app, BooleanSupplier stopped) {
            reviews++;
            if (switchOnApproval) changed = true;
            return approve ? decision : AppGrants.Decision.DENY;
        }
    }

    final Fake io = new Fake();

    @Test
    void taskGrantSkipsRepeatPromptsButNeverWindowLists(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var grants = new AppGrants("https://test.local", dir);
        var path = java.nio.file.Path.of(ProcessHandle.current().info().command().orElseThrow());
        var app = grants.executable(path);
        assertNotNull(app);
        grants.remember(app, AppGrants.Decision.TASK);
        assertTrue(grants.allows(app));
        assertFalse(new AppGrants("https://test.local", dir).allows(app));
        assertFalse(grants.allows(null));
        assertFalse(grants.allows(new AppGrants("https://other.local", dir).executable(path)));
    }

    @Test
    void persistentGrantCanBeListedAndRevoked(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var grants = new AppGrants("https://one.local", dir);
        var app = grants.process(ProcessHandle.current().pid());
        assertNotNull(app);
        grants.remember(app, AppGrants.Decision.ALWAYS);
        var again = new AppGrants("https://one.local", dir);
        assertTrue(again.allows(again.process(ProcessHandle.current().pid())));
        var other = new AppGrants("https://two.local", dir);
        assertFalse(other.allows(other.process(ProcessHandle.current().pid())));
        assertTrue(AppGrants.manage(dir, null).contains(app.id()));
        AppGrants.manage(dir, app.id());
        assertFalse(again.allows(app));
    }

    ComputerTurn turn() {
        return new ComputerTurn("localhost", io, io);
    }

    static final ComputerTurn.Action click =
            new ComputerTurn.Action("click", "e1", null, null, null, null, null, null, null, null);

    String view(ComputerTurn t) throws Exception {
        return t.view(null, null, null, null, null);
    }

    @Test
    void chatClicksThenPastesAndSendsOnceUsingFreshFrames() throws Exception {
        Fake chat = new Fake() {
            String draft = "";
            public Window front(boolean elements) {
                return new Window(pid, "飞书", clicks == 0 ? "消息" : "小为",
                        new Rectangle(0, 0, 800, 600), false,
                        List.of(new Element("AXStaticText", "小为", new Rectangle(20, 80, 80, 40)),
                                new Element("AXTextArea", draft, new Rectangle(300, 450, 200, 60))));
            }
            public void keyPress(int code) {
                super.keyPress(code);
                if (code == java.awt.event.KeyEvent.VK_V) {
                    try {
                        draft = (String) board.getData(java.awt.datatransfer.DataFlavor.stringFlavor);
                    } catch (Exception ex) { throw new AssertionError(ex); }
                }
                if (code == java.awt.event.KeyEvent.VK_ENTER) events.add("sent:" + draft);
            }
        };
        try (var t = new ComputerTurn("localhost", chat, chat)) {
            var tools = new HashMap<String, ToolCallback>();
            for (var tool : t.tools()) tools.put(tool.getToolDefinition().name(), tool);
            var act = tools.get("computer_action");
            assertTrue(view(t).contains("小为"));
            assertTrue(act.call("""
                    {"frameId":1,"actions":[{"type":"click","ref":"e1"}]}
                    """).contains("title=小为"));
            assertEquals(new Point(60, 100), chat.pointer);
            assertTrue(act.call("""
                    {"frameId":2,"actions":[{"type":"click","x":400,"y":480}]}
                    """).contains("frame=3"));
            assertEquals(new Point(400, 480), chat.pointer);
            assertTrue(act.call("""
                    {"frameId":3,"actions":[{"type":"type","text":"收到"}]}
                    """).contains("AXTextArea 收到"));
            assertTrue(act.call("""
                    {"frameId":4,"actions":[{"type":"key","key":"ENTER"}]}
                    """).contains("frame=5"));
            assertEquals(2, chat.clicks);
            assertEquals(List.of("sent:收到"), chat.events.stream().filter(e -> e.startsWith("sent:")).toList());
        }
    }

    @Test
    void handoffKeepsInstructionsAndProgressWithoutWindowContents() {
        try (var t = turn()) {
            var result = new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
                    "id", "computer_action", "Executed 1/2. frame=7 private-window-text");
            t.checkpoint(List.of(new org.springframework.ai.chat.messages.UserMessage("打开飞书"),
                    org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(result)).build(),
                    new org.springframework.ai.chat.messages.UserMessage("只读不发")));
            assertTrue(t.handoff().contains("打开飞书"));
            assertTrue(t.handoff().contains("只读不发"));
            assertTrue(t.handoff().contains("Executed 1/2"));
            assertFalse(t.handoff().contains("private-window-text"));
            assertTrue(t.getHistory().isEmpty());
        }
    }

    @Test
    void activateLarkByNameResolvesOnlyTheMainApplication() throws Exception {
        assertTrue(MacDesktop.matchesApplication("/Applications/Lark.app/Contents/MacOS/Feishu", "飞书"));
        assertFalse(MacDesktop.matchesApplication("/Applications/Lark.app/Contents/Frameworks/Helper.app/Contents/MacOS/Helper", "飞书"));
        assertFalse(MacDesktop.matchesApplication("/Applications/LarkTest.app/Contents/MacOS/Feishu", "飞书"));
        Fake target = new Fake() {
            public long runningPid(String name) { return name.equals("飞书") ? pid : 0; }
        };
        try (var turn = new ComputerTurn("localhost", target, target)) {
            turn.window("activate", "飞书");
            assertEquals(List.of("activate" + target.pid), target.events);
            assertEquals(1, target.reviews);
        }
    }

    @Test
    void wecomOwnerUsesOnlyNamedTaskAppWithoutPanelOrSavedGrant() throws Exception {
        var grants = org.mockito.Mockito.mock(AppGrants.class);
        var app = new AppGrants.App("id", "https://example.test  /Applications/Lark.app/Contents/MacOS/Feishu");
        org.mockito.Mockito.when(grants.process(io.pid)).thenReturn(app);
        try (var turn = new ComputerTurn("localhost", io, io, grants)) {
            turn.bindRemoteRequest("查看飞书最新消息");
            assertTrue(view(turn).contains("frame=1"));
            assertTrue(turn.action(1, List.of(click)).contains("Executed 1/1"));
            assertEquals(1, io.clicks);
            assertEquals(0, io.reviews);
            assertTrue(turn.window("list", null).startsWith("Error:"));
            io.pid++;
            assertThrows(IllegalStateException.class, () -> view(turn));
            assertEquals(0, io.reviews);
            org.mockito.Mockito.verify(grants, org.mockito.Mockito.never()).remember(
                    org.mockito.Mockito.any(), org.mockito.Mockito.any());
        }
    }

    @Test
    void realSpringToolsCanObserveAndClick() throws Exception {
        try (var t = turn()) {
            Map<String, ToolCallback> tools = new HashMap<>();
            for (var tool : t.tools()) tools.put(tool.getToolDefinition().name(), tool);
            assertEquals(
                    Set.of("computer_window", "computer_view", "computer_action", "computer_mark"),
                    tools.keySet());
            String result = tools.get("computer_view").call("{}");
            assertTrue(result.contains("display=1"), result);
            assertTrue(result.contains("e1 button Next"), result);
            assertTrue(t.takeImage().length > 0);
            assertNull(t.takeImage());
            String response =
                    tools.get("computer_action")
                            .call(
                                    """
                                    {"frameId":1,"actions":[{"type":"click","ref":"e1"}]}
                                    """);
            assertTrue(response.contains("frame=2"), response);
            assertEquals(new Point(-1350, 160), io.pointer);
            assertEquals(1, io.clicks);
            assertEquals(3, io.reviews);
            assertThrows(IllegalStateException.class, () -> t.action(1, List.of(click)));
        }
    }

    @Test
    void rejectBeforeReadingSensitiveInput() {
        try (var t = turn()) {
            io.secure = true;
            assertThrows(IllegalStateException.class, () -> view(t));
            assertNull(t.takeImage());
            assertEquals(0, io.reviews);
        }
    }

    @Test
    void denialStopsAndDiscardsCapture() {
        try (var t = turn()) {
            io.approve = false;
            assertThrows(CancellationException.class, () -> view(t));
            assertTrue(t.stopped());
            assertNull(t.takeImage());
        }
    }

    @Test
    void focusChangeDuringApprovalDoesNotClick() throws Exception {
        try (var t = turn()) {
            view(t);
            io.switchOnApproval = true;
            assertThrows(IllegalStateException.class, () -> t.action(1, List.of(click)));
            assertEquals(0, io.clicks);
        }
    }

    @Test
    void cropAndFallback() throws Exception {
        try (var t = turn()) {
            t.textOnly();
            String detail = t.view(1, 10, 10, 100, 100);
            assertTrue(detail.contains("100x100"));
            assertFalse(detail.contains("e1 button"));
            assertNull(t.takeImage());
            assertThrows(IllegalArgumentException.class, () -> t.action(1, List.of(click)));
            var xy =
                    new ComputerTurn.Action(
                            "click", null, 1, 2, null, null, null, null, null, null);
            assertThrows(IllegalStateException.class, () -> t.action(1, List.of(xy)));
            assertThrows(IllegalArgumentException.class, () -> t.view(1, 0, 0, 5000, 5000));
        }
    }

    @Test
    void prevalidateAllAndCheckScaling() {
        var area = io.front(true).bounds();
        var f = ScreenFrame.create(1, io.front(true), area, io.createScreenCapture(area), 800);
        assertEquals(new Point(-799, 311), f.point(null, 400, 150));
        assertThrows(IllegalArgumentException.class, () -> f.point(null, 800, 299));
        assertThrows(
                IllegalArgumentException.class,
                () -> ComputerTurn.validate(f, Collections.nCopies(11, click)));
        assertThrows(IllegalArgumentException.class, () -> ComputerTurn.keys("CTRL+badkey"));
        assertEquals(3, ComputerTurn.keys("CMD+SHIFT+S").length);
        assertArrayEquals(ComputerTurn.keys("ENTER"), ComputerTurn.keys("Return"));
    }

    @Test
    void delayedMousePositionIsNotAUserTakeover() throws Exception {
        Fake delayed = new Fake() {
            int polls;
            Point requested;
            public void mouseMove(int x, int y) { requested = new Point(x, y); }
            public Point pointer() {
                if (requested != null && ++polls >= 5) pointer = requested;
                return pointer;
            }
            public void mousePress(int mask) {
                assertEquals(requested, pointer);
                super.mousePress(mask);
            }
        };
        try (var turn = new ComputerTurn("localhost", delayed, delayed)) {
            view(turn);
            turn.action(1, List.of(click));
            assertEquals(1, delayed.clicks);
            assertFalse(turn.stopped());
        }
    }

    @Test
    void missedMoveNeverClicksAtOriginalPosition() throws Exception {
        Fake stuck = new Fake() { public void mouseMove(int x, int y) {} };
        try (var turn = new ComputerTurn("localhost", stuck, stuck)) {
            view(turn);
            assertThrows(IllegalStateException.class, () -> turn.action(1, List.of(click)));
            assertEquals(0, stuck.clicks);
        }
    }

    @Test
    void takeoverStopsTurn() throws Exception {
        try (var t = turn()) {
            view(t);
            io.pointer = new Point(88, 88);
            for (int i = 0; i < 50 && !t.stopped(); i++) Thread.sleep(10);
            assertTrue(t.stopped());
            assertThrows(CancellationException.class, () -> t.action(1, List.of(click)));
        }
    }

    @Test
    void doubleEscapeStopsTurn() throws Exception {
        try (var t = turn()) {
            io.esc = true;
            Thread.sleep(100);
            io.esc = false;
            Thread.sleep(100);
            io.esc = true;
            for (int i = 0; i < 50 && !t.stopped(); i++) Thread.sleep(10);
            assertTrue(t.stopped());
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macBindingsResolveWithoutRequestingDesktopAccess() {
        for (var type : List.of(MacDesktop.AX.class, MacDesktop.CF.class)) {
            NativeLibrary lib =
                    NativeLibrary.getInstance(
                            type == MacDesktop.AX.class ? "ApplicationServices" : "CoreFoundation");
            for (var method : type.getDeclaredMethods())
                assertNotNull(lib.getFunction(method.getName()));
        }
    }
}
