package com.dlchm.dlc.computer;

import com.sun.jna.*;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** AX Copy/Create results are owned by the caller. Array entries are borrowed. */
final class MacDesktop implements Desktop {
    interface AX extends Library {
        byte AXIsProcessTrusted();

        byte CGPreflightScreenCaptureAccess();

        byte CGPreflightPostEventAccess();

        byte CGEventSourceKeyState(int source, short code);

        Pointer AXUIElementCreateSystemWide();

        int AXUIElementGetPid(Pointer element, IntByReference pid);

        int AXUIElementSetMessagingTimeout(Pointer el, float seconds);

        int AXUIElementCopyAttributeValue(Pointer el, Pointer name, PointerByReference value);

        byte AXValueGetValue(Pointer value, int type, Pointer dest);

        long AXValueGetTypeID();
    }

    interface CF extends Library {
        Pointer CFStringCreateWithCString(Pointer allocator, String value, int encoding);

        byte CFStringGetCString(Pointer s, byte[] bytes, long size, int encoding);

        long CFStringGetTypeID();

        long CFArrayGetTypeID();

        long CFGetTypeID(Pointer ref);

        long CFArrayGetCount(Pointer array);

        Pointer CFArrayGetValueAtIndex(Pointer array, long i);

        void CFRelease(Pointer ref);
    }

    private final AX ax = Native.load("ApplicationServices", AX.class);
    private final CF cf = Native.load("CoreFoundation", CF.class);
    private final Map<String, Pointer> names = new HashMap<>();
    private static final int UTF8 = 0x08000100;

    MacDesktop() {
        var missing = new ArrayList<String>();
        if (ax.AXIsProcessTrusted() == 0) missing.add("辅助功能（读取窗口）");
        if (ax.CGPreflightPostEventAccess() == 0) missing.add("辅助功能（发送键鼠事件）");
        if (ax.CGPreflightScreenCaptureAccess() == 0) missing.add("屏幕录制");
        if (!missing.isEmpty())
            throw new IllegalStateException("当前进程缺少 " + String.join("、", missing)
                    + "。请在系统设置 → 隐私与安全性检查启动 Polar 的终端授权，完全退出该终端再重开。");
    }

    public boolean escape() {
        return ax.CGEventSourceKeyState(0, (short) 53) != 0;
    }

    public void close() {
        names.values().forEach(cf::CFRelease);
        names.clear();
    }

    private Pointer get(Pointer el, String key) {
        if (el == null) return null;
        Pointer name = names.computeIfAbsent(key, k -> cf.CFStringCreateWithCString(null, k, UTF8));
        var value = new PointerByReference();
        return ax.AXUIElementCopyAttributeValue(el, name, value) == 0 ? value.getValue() : null;
    }

    private void release(Pointer p) {
        if (p != null) cf.CFRelease(p);
    }

    private String text(Pointer el, String key) {
        Pointer value = get(el, key);
        try {
            byte[] b = new byte[512];
            if (value == null
                    || cf.CFGetTypeID(value) != cf.CFStringGetTypeID()
                    || cf.CFStringGetCString(value, b, b.length, UTF8) == 0) return "";
            return Native.toString(b, "UTF-8");
        } finally {
            release(value);
        }
    }

    private Rectangle bounds(Pointer el) {
        Pointer pos = get(el, "AXPosition"), size = get(el, "AXSize");
        try (Memory pair = new Memory(16)) {
            if (pos == null
                    || size == null
                    || cf.CFGetTypeID(pos) != ax.AXValueGetTypeID()
                    || cf.CFGetTypeID(size) != ax.AXValueGetTypeID()
                    || ax.AXValueGetValue(pos, 1, pair) == 0) return new Rectangle();
            int x = (int) pair.getDouble(0), y = (int) pair.getDouble(8);
            if (ax.AXValueGetValue(size, 2, pair) == 0) return new Rectangle();
            return new Rectangle(x, y, (int) pair.getDouble(0), (int) pair.getDouble(8));
        } finally {
            release(pos);
            release(size);
        }
    }

    private int visited;
    private long deadline;

    private void walk(Pointer el, List<Element> elements, int depth) {
        if (depth > 12 || ++visited > 300 || elements.size() >= 80 || System.nanoTime() > deadline)
            return;
        if ("AXSecureTextField".equals(text(el, "AXSubrole"))) return;
        String role = text(el, "AXRole");
        if (!List.of("AXGroup", "AXWindow", "AXSplitGroup", "AXScrollArea", "AXWebArea")
                .contains(role)) {
            String label = text(el, "AXTitle");
            if (label.isEmpty()) label = text(el, "AXDescription");
            if (label.isEmpty() && "AXStaticText".equals(role)) label = text(el, "AXValue");
            Rectangle b = bounds(el);
            if (!b.isEmpty()) elements.add(new Element(role, label, b));
        }
        Pointer children = get(el, "AXChildren");
        try {
            if (children == null || cf.CFGetTypeID(children) != cf.CFArrayGetTypeID()) return;
            long count = Math.min(100, cf.CFArrayGetCount(children));
            for (int i = 0; i < count && visited < 300 && System.nanoTime() < deadline; i++)
                walk(cf.CFArrayGetValueAtIndex(children, i), elements, depth + 1);
        } finally {
            release(children);
        }
    }

    public synchronized Window front(boolean elements) {
        Pointer system = ax.AXUIElementCreateSystemWide();
        Pointer app = null, window = null, focus = null;
        try {
            ax.AXUIElementSetMessagingTimeout(system, 0.4f);
            app = get(system, "AXFocusedApplication");
            window = get(app, "AXFocusedWindow");
            focus = get(app, "AXFocusedUIElement");
            IntByReference pid = new IntByReference();
            if (window == null || ax.AXUIElementGetPid(app, pid) != 0)
                throw new IllegalStateException("找不到前台窗口，请先激活目标应用");
            boolean secure = "AXSecureTextField".equals(text(focus, "AXSubrole"));
            var result = new ArrayList<Element>();
            if (!secure && elements) {
                visited = 0;
                deadline = System.nanoTime() + 800_000_000L;
                walk(window, result, 0);
            }
            return new Window(
                    pid.getValue(),
                    text(app, "AXTitle"),
                    text(window, "AXTitle"),
                    bounds(window),
                    secure,
                    result);
        } finally {
            release(focus);
            release(window);
            release(app);
            release(system);
        }
    }

    public String windows() throws Exception {
        return Desktop.run(
                "/usr/bin/osascript",
                "-l",
                "JavaScript",
                "-e",
                "ObjC.import('AppKit');"
                    + " $.NSWorkspace.sharedWorkspace.runningApplications.js.filter(a=>a.activationPolicy==0).map(a=>a.processIdentifier+'"
                    + " '+a.localizedName.js).join('\\n"
                    + "')");
    }

    @Override
    public Launch resolve(String name) {
        try {
            String result = Desktop.run("/usr/bin/osascript", "-l", "JavaScript", "-e",
                    "function run(argv) { ObjC.import('AppKit');"
                    + "const p=$.NSWorkspace.sharedWorkspace.fullPathForApplication(argv[0]);"
                    + "return p.js+'\\n'+$.NSBundle.bundleWithPath(p).executablePath.js; }", name);
            String[] lines = result.split("\\R");
            if (lines.length == 2 && lines[0].startsWith("/") && lines[0].endsWith(".app")
                    && lines[1].startsWith(lines[0] + "/Contents/MacOS/"))
                return new Launch(lines[0], java.nio.file.Path.of(lines[1]));
        } catch (Exception ignored) {
            // Fall back to a single approval when Launch Services cannot resolve the name.
        }
        return Desktop.super.resolve(name);
    }

    @Override
    public synchronized void afterPanel(long targetPid) throws Exception {
        // Clicking a non-focusable Swing panel can still activate the Java app on macOS.
        // Never take focus back from a different application the user selected.
        Pointer system = ax.AXUIElementCreateSystemWide(), app = null;
        try {
            app = get(system, "AXFocusedApplication");
            IntByReference pid = new IntByReference();
            if (app != null && ax.AXUIElementGetPid(app, pid) == 0
                    && pid.getValue() == ProcessHandle.current().pid()) {
                window("activate", Long.toString(targetPid));
                Thread.sleep(180);
            }
        } finally {
            release(app);
            release(system);
        }
    }

    public void window(String command, String target) throws Exception {
        if (command.equals("open")) {
            Desktop.run("/usr/bin/open", "-a", target);
        } else if (command.equals("activate")) {
            Desktop.run(
                    "/usr/bin/osascript",
                    "-l",
                    "JavaScript",
                    "-e",
                    "ObjC.import('AppKit');"
                            + " $.NSRunningApplication.runningApplicationWithProcessIdentifier("
                            + Integer.parseInt(target)
                            + ").activateWithOptions(3)");
        } else {
            String script =
                    switch (command) {
                        case "minimize" ->
                                "set value of attribute \"AXMinimized\" of front window to true";
                        case "maximize" ->
                                "set value of attribute \"AXFullScreen\" of front window to true";
                        case "restore" ->
                                "set value of attribute \"AXFullScreen\" of front window to false";
                        default -> throw new IllegalArgumentException(command);
                    };
            Desktop.run(
                    "/usr/bin/osascript",
                    "-e",
                    "tell application \"System Events\" to tell first application process whose"
                            + " frontmost is true to "
                            + script);
        }
    }
}
