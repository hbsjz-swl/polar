package com.dlchm.dlc.computer;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.jna.NativeLibrary;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.springframework.ai.tool.ToolCallback;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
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

    @Test
    void verifiedExecutableFallbackOffersAnAppGrant(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        Path executable = Path.of(ProcessHandle.current().info().command().orElseThrow());
        List<AppGrants.App> reviewed = new ArrayList<>();
        Fake withPlatformIdentity = new Fake() {
            @Override public Path executableForPid(long target) { return target == pid ? executable : null; }
            @Override public AppGrants.Decision approve(String text, BufferedImage preview, AppGrants.App app,
                                                        BooleanSupplier stopped) {
                reviewed.add(app);
                return app == null ? AppGrants.Decision.ONCE : AppGrants.Decision.TASK;
            }
        };
        var grants = new AppGrants("https://test.local", dir);
        try (var turn = new ComputerTurn("https://test.local", withPlatformIdentity, withPlatformIdentity, grants)) {
            assertTrue(view(turn).contains("frame=1"));
            assertEquals(List.of(grants.executable(executable)), reviewed);
            assertTrue(turn.action(1, List.of(click)).contains("Executed 1/1"));
            assertEquals(1, reviewed.size());
            assertEquals("42 Notes", turn.window("list", null));
            assertEquals(2, reviewed.size());
            assertNull(reviewed.get(1));
        }
    }

    @Test
    void mouseMovementWhileFinishingApprovalDoesNotTriggerTakeover() throws Exception {
        Fake approving = new Fake() {
            volatile long panelClosed;
            @Override public void afterPanel(long pid) { panelClosed = System.nanoTime(); }
            @Override public Point pointer() {
                if (panelClosed != 0) {
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - panelClosed);
                    if (elapsed < 200) return new Point((int) (elapsed / 25) * 7, 0);
                }
                return super.pointer();
            }
        };
        try (var turn = new ComputerTurn("localhost", approving, approving)) {
            assertTrue(view(turn).contains("frame=1"));
            assertFalse(turn.stopped());
            approving.pointer = new Point(88, 88);
            for (int i = 0; i < 50 && !turn.stopped(); i++) Thread.sleep(10);
            assertTrue(turn.stopped());
            assertTrue(turn.stopReason().contains("检测到鼠标移动"));
        }
    }

    @Test
    void distinguishesTheRunningWeChatAndWeComApplications() {
        String wechat = "/Applications/WeChat.app/Contents/MacOS/WeChat";
        String wecom = "/Applications/企业微信.app/Contents/MacOS/企业微信";
        assertTrue(MacDesktop.matchesApplication(wechat, "微信"));
        assertTrue(MacDesktop.matchesApplication(wecom, "企微"));
        assertFalse(MacDesktop.matchesApplication(wechat, "企微"));
        assertFalse(MacDesktop.matchesApplication(wecom, "微信"));
    }

    @Test
    void openCanReopenAWindowEvenWhenTheApplicationIsRunning() throws Exception {
        Fake running = new Fake() {
            @Override public long runningPid(String name) { return pid; }
        };
        try (var turn = new ComputerTurn("localhost", running, running)) {
            turn.window("open", "Notes");
            assertEquals(List.of("openNotes"), running.events);
        }
    }

    @Test
    void activationWithoutAVisibleTargetReportsHowToReopenIt() throws Exception {
        Fake hidden = new Fake() {
            @Override public long runningPid(String name) { return pid; }
        };
        hidden.changed = true;
        try (var turn = new ComputerTurn("localhost", hidden, hidden)) {
            String result = turn.window("activate", "Notes");
            assertTrue(result.startsWith("Error: desktop_window_unavailable"), result);
            assertTrue(result.contains("open"), result);
            assertEquals(List.of("activate" + hidden.pid), hidden.events);
        }
    }

    @Test
    void windowSelectionIsScopedToThePreviouslyObservedApplication() throws Exception {
        var main = new Desktop.AppWindow("Main", new Rectangle(0, 0, 800, 600));
        Fake multiple = new Fake() {
            @Override public List<AppWindow> appWindows(long appPid) {
                assertEquals(pid, appPid);
                return List.of(new AppWindow("Search", new Rectangle(10, 10, 1024, 720)), main);
            }
            @Override public void selectAppWindow(long appPid, AppWindow selected) {
                assertEquals(pid, appPid);
                assertEquals(main, selected);
                events.add("selected");
            }
        };
        try (var turn = new ComputerTurn("localhost", multiple, multiple)) {
            assertTrue(turn.window("app_windows", null).contains("w2 Main"));
            multiple.changed = true;
            assertThrows(IllegalArgumentException.class, () -> turn.window("select_window", "w2"));
            multiple.changed = false;
            assertTrue(turn.window("select_window", "w2").contains("Same-app window switch issued"));
            assertEquals(List.of("selected"), multiple.events);
        }
    }

    @Test
    void nativeCloseUsesTheLatestVerifiedWindowRatherThanItsDisplayedTitle() throws Exception {
        Fake closing = new Fake() {
            @Override public void closeAppWindow(Window window) {
                assertEquals(pid, window.pid());
                assertEquals("demo", window.title());
                events.add("close");
            }
        };
        try (var turn = new ComputerTurn("localhost", closing, closing)) {
            assertThrows(IllegalArgumentException.class, () -> turn.window("close_window", "current"));
            view(turn);
            assertThrows(IllegalArgumentException.class, () -> turn.window("close_window", "other"));
            assertEquals(List.of(), closing.events);
            view(turn);
            assertTrue(turn.window("close_window", "current").contains("verified auxiliary window"));
            assertEquals(List.of("close"), closing.events);
        }
    }

    @Test
    void frameWithNoAccessibilityIdsDoesNotClickForAGuessedReference() throws Exception {
        Fake visualOnly = new Fake() {
            @Override public Window front(boolean elements) {
                var w = super.front(elements);
                return new Window(w.pid(), w.app(), w.title(), w.bounds(), false, List.of());
            }
        };
        try (var turn = new ComputerTurn("localhost", visualOnly, visualOnly)) {
            assertTrue(view(turn).contains("No accessibility element IDs"));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> turn.action(1, List.of(click))).getMessage().contains("desktop_ref_not_found"));
            assertEquals(0, visualOnly.clicks);
        }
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
            var failure = assertThrows(IllegalStateException.class, () -> t.action(1, List.of(click)));
            assertTrue(failure.getMessage().contains("等待 5 秒"));
            assertTrue(t.stopped());
            assertEquals(0, io.clicks);
        }
    }

    @Test
    void transientPopupRestoresFreshFrameWithoutReplayingClicks() throws Exception {
        Fake withPopup = new Fake() {
            int popupPolls;
            public void mouseRelease(int mask) {
                super.mouseRelease(mask);
                if (clicks == 1) popupPolls = 3;
            }
            public Window front(boolean elements) {
                if (popupPolls > 0) {
                    popupPolls--;
                    return new Window(pid, "Notes", "Popup", new Rectangle(-1300, 80, 400, 350),
                            false, List.of());
                }
                return super.front(elements);
            }
            public BufferedImage createScreenCapture(Rectangle area) {
                assertEquals(0, popupPolls, "Do not capture the popup while waiting");
                return super.createScreenCapture(area);
            }
        };
        try (var t = new ComputerTurn("localhost", withPopup, withPopup)) {
            assertTrue(view(t).contains("frame=1"));
            String result = t.action(1, List.of(click, click));
            assertTrue(result.contains("Executed 1/2"), result);
            assertTrue(result.contains("焦点已恢复"), result);
            assertTrue(result.contains("frame=2"), result);
            assertFalse(t.stopped());
            assertEquals(1, withPopup.clicks);
            assertThrows(IllegalStateException.class, () -> t.action(1, List.of(click)));
            assertTrue(t.action(2, List.of(click)).contains("Executed 1/1"));
            assertEquals(2, withPopup.clicks);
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
    void completionInspectionEnlargesTheApprovedViewWithoutAnotherCapture() throws Exception {
        var tracked = new Fake() {
            int captures;
            @Override public BufferedImage createScreenCapture(Rectangle area) {
                captures++;
                return super.createScreenCapture(area);
            }
        };
        try (var turn = new ComputerTurn("localhost", tracked, tracked)) {
            assertTrue(turn.inspectionTiles().isEmpty());
            view(turn);
            int captures = tracked.captures;
            assertTrue(turn.needsVisualDetail());
            var tiles = turn.inspectionTiles();
            assertEquals(4, tiles.size());
            assertEquals(0, tiles.get(0).region().x);
            assertTrue(tiles.get(3).region().x > 0 && tiles.get(3).region().y > 0);
            assertTrue(tiles.stream().allMatch(tile -> tile.jpeg().length > 0));
            assertEquals(captures, tracked.captures);
            turn.invalidateObservation();
            assertTrue(turn.inspectionTiles().isEmpty());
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
