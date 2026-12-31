package com.dlchm.dlc.computer;

import com.sun.jna.*;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;

import java.awt.Rectangle;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** AX Copy/Create results are owned by the caller. Array entries are borrowed. */
final class MacDesktop implements Desktop {
    interface AX extends Library {
        byte AXIsProcessTrusted();

        byte CGPreflightScreenCaptureAccess();

        byte CGPreflightPostEventAccess();

        byte CGEventSourceKeyState(int source, short code);

        Pointer AXUIElementCreateSystemWide();

        Pointer AXUIElementCreateApplication(int pid);

        Pointer CGWindowListCopyWindowInfo(int options, int relativeToWindow);

        byte CGRectMakeWithDictionaryRepresentation(Pointer dictionary, Pointer rectangle);

        int AXUIElementGetPid(Pointer element, IntByReference pid);

        int AXUIElementSetMessagingTimeout(Pointer el, float seconds);

        int AXUIElementCopyAttributeValue(Pointer el, Pointer name, PointerByReference value);

        int AXUIElementPerformAction(Pointer element, Pointer action);

        int AXUIElementSetAttributeValue(Pointer element, Pointer attribute, Pointer value);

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

        Pointer CFDictionaryGetValue(Pointer dictionary, Pointer key);

        long CFNumberGetTypeID();

        byte CFNumberGetValue(Pointer number, int type, IntByReference value);

        void CFRelease(Pointer ref);
    }

    private final AX ax = Native.load("ApplicationServices", AX.class);
    private final CF cf = Native.load("CoreFoundation", CF.class);
    private final Map<String, Pointer> names = new HashMap<>();
    private static final int UTF8 = 0x08000100;
    private record AppName(String bundle, String id) {}
    private static final AppName WECHAT = new AppName("WeChat", "com.tencent.xinWeChat");
    private static final AppName WECOM = new AppName("企业微信", "com.tencent.WeWorkMac");
    private static final Map<String, AppName> APP_NAMES = Map.of(
            "微信", WECHAT, "wechat", WECHAT, "企业微信", WECOM, "企微", WECOM, "wecom", WECOM,
            "chrome", new AppName("Google Chrome", "com.google.Chrome"),
            "edge", new AppName("Microsoft Edge", "com.microsoft.edgemac"));
    private static final Set<String> BROWSERS = Set.of("Safari", "Google Chrome", "Microsoft Edge",
            "Firefox", "Brave Browser", "Arc", "Chromium", "Opera", "Vivaldi", "Dia", "Orion");
    private static final String RESOLVE_APP = """
            function run(argv) {
                ObjC.import('AppKit');
                const [requested, bundleName, bundleId] = argv;
                const ws = $.NSWorkspace.sharedWorkspace;
                const paths = [
                    bundleId && ObjC.unwrap(ws.URLForApplicationWithBundleIdentifier(bundleId).path),
                    ObjC.unwrap(ws.fullPathForApplication(bundleName)),
                    '/Applications/' + bundleName + '.app',
                    '/System/Applications/' + bundleName + '.app',
                    '/System/Applications/Utilities/' + bundleName + '.app',
                    ObjC.unwrap($.NSHomeDirectory()) + '/Applications/' + bundleName + '.app'
                ];
                if (requested !== bundleName) paths.push(ObjC.unwrap(ws.fullPathForApplication(requested)));
                for (const path of paths) {
                    if (!path) continue;
                    const bundle = $.NSBundle.bundleWithPath(path);
                    if (bundleId && ObjC.unwrap(bundle.bundleIdentifier) !== bundleId) continue;
                    const exe = ObjC.unwrap(bundle.executablePath);
                    if (exe && $.NSFileManager.defaultManager.isExecutableFileAtPath(exe))
                        return path + '\\n' + exe;
                }
                return '';
            }
            """;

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
        String subrole = text(el, "AXSubrole");
        if ("AXSecureTextField".equals(subrole)) return;
        String role = text(el, "AXRole");
        if ("AXButton".equals(role) && Set.of("AXCloseButton", "AXMinimizeButton", "AXZoomButton",
                "AXFullScreenButton").contains(subrole)) role = subrole;
        if (!List.of("AXGroup", "AXWindow", "AXSplitGroup", "AXScrollArea", "AXWebArea")
                .contains(role)) {
            String label = text(el, "AXTitle");
            if (label.isEmpty()) label = text(el, "AXDescription");
            if (label.isEmpty() && !"AXStaticText".equals(role)) label = text(el, "AXHelp");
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

    private Pointer entry(Pointer dictionary, String key) {
        Pointer name = names.computeIfAbsent(key, k -> cf.CFStringCreateWithCString(null, k, UTF8));
        return cf.CFDictionaryGetValue(dictionary, name);
    }

    private int number(Pointer dictionary, String key) {
        Pointer value = entry(dictionary, key);
        var out = new IntByReference();
        if (value == null || cf.CFGetTypeID(value) != cf.CFNumberGetTypeID()
                || cf.CFNumberGetValue(value, 3, out) == 0) throw new IllegalStateException("缺少窗口信息 " + key);
        return out.getValue();
    }

    // Some applications expose an AX application but no AXFocusedWindow.
    // The WindowServer list is front-to-back. Never search behind another app.
    private Window visibleWindow(int pid, String app, boolean secure) {
        Pointer list = ax.CGWindowListCopyWindowInfo(1 | 16, 0);
        if (list == null) throw new IllegalStateException("无法读取屏幕窗口列表");
        try (Memory rect = new Memory(32)) {
            for (int i = 0; i < cf.CFArrayGetCount(list); i++) {
                Pointer item = cf.CFArrayGetValueAtIndex(list, i);
                if (number(item, "kCGWindowLayer") != 0) continue;
                if (number(item, "kCGWindowOwnerPID") != pid)
                    throw new Desktop.FocusUnavailable("前台应用与屏幕窗口不一致");
                Pointer value = entry(item, "kCGWindowBounds");
                if (value == null || ax.CGRectMakeWithDictionaryRepresentation(value, rect) == 0) break;
                Rectangle area = new Rectangle((int) rect.getDouble(0), (int) rect.getDouble(8),
                        (int) rect.getDouble(16), (int) rect.getDouble(24));
                if (area.isEmpty()) break;
                return new Window(pid, app, "window-" + number(item, "kCGWindowNumber"), area, secure, List.of());
            }
            throw new Desktop.FocusUnavailable("目标应用没有可见窗口，请展开窗口");
        } finally {
            release(list);
        }
    }

    // AXFocusedApplication can be absent while NSWorkspace still knows which app is active.
    // Bind AX to that PID, then require the same PID from the frontmost on-screen window.
    private int frontmostPid() throws Exception {
        String value = Desktop.run("查询前台应用", "/usr/bin/osascript", "-l", "JavaScript", "-e",
                "ObjC.import('AppKit'); $.NSWorkspace.sharedWorkspace.frontmostApplication.processIdentifier");
        if (!value.matches("[1-9][0-9]{0,8}")) throw new IllegalStateException("无法验证前台进程");
        return Integer.parseInt(value);
    }

    public synchronized Window front(boolean elements) throws Exception {
        Pointer system = ax.AXUIElementCreateSystemWide();
        Pointer app = null, window = null, focus = null;
        try {
            ax.AXUIElementSetMessagingTimeout(system, 0.4f);
            app = get(system, "AXFocusedApplication");
            IntByReference pid = new IntByReference();
            boolean workspaceFallback = app == null || ax.AXUIElementGetPid(app, pid) != 0;
            if (workspaceFallback) {
                int active = frontmostPid();
                release(app);
                app = null;
                app = ax.AXUIElementCreateApplication(active);
                if (app == null || ax.AXUIElementGetPid(app, pid) != 0 || pid.getValue() != active)
                    throw new IllegalStateException("无法确认前台应用的进程号");
                ax.AXUIElementSetMessagingTimeout(app, 0.4f);
            }
            window = get(app, "AXFocusedWindow");
            focus = get(app, "AXFocusedUIElement");
            boolean secure = "AXSecureTextField".equals(text(focus, "AXSubrole"));
            Window serverWindow = null;
            if (window == null || bounds(window).isEmpty()) {
                String name = text(app, "AXTitle");
                if (name.isBlank()) name = ProcessHandle.of(pid.getValue()).flatMap(p -> p.info().command())
                        .map(path -> java.nio.file.Path.of(path).getFileName().toString()).orElse("");
                serverWindow = visibleWindow(pid.getValue(), name, secure);
                release(window);
                window = get(app, "AXMainWindow");
                // Some apps omit AXFocusedWindow. Only use the main AX window if it
                // corresponds to the verified frontmost WindowServer surface.
                if (window == null || !matchingSurface(bounds(window), serverWindow.bounds())) return serverWindow;
            }
            if (workspaceFallback && serverWindow == null) {
                Window visible = visibleWindow(pid.getValue(), text(app, "AXTitle"), secure);
                if (!visible.bounds().intersects(bounds(window)))
                    throw new IllegalStateException("前台窗口位置不匹配，请重新观察");
            }
            var result = new ArrayList<Element>();
            if (!secure && elements) {
                visited = 0;
                deadline = System.nanoTime() + 800_000_000L;
                walk(window, result, 0);
            }
            if (serverWindow != null) {
                return new Window(serverWindow.pid(), serverWindow.app(), serverWindow.title(),
                        serverWindow.bounds(), secure, result);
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

    private static boolean matchingSurface(Rectangle ax, Rectangle visible) {
        return !ax.isEmpty() && Math.abs(ax.x - visible.x) <= 4 && Math.abs(ax.y - visible.y) <= 4
                && Math.abs(ax.width - visible.width) <= 8 && Math.abs(ax.height - visible.height) <= 8;
    }

    public String windows() throws Exception {
        return Desktop.run(
                "查询正在运行的应用",
                "/usr/bin/osascript",
                "-l",
                "JavaScript",
                "-e",
                "ObjC.import('AppKit');"
                    + " $.NSWorkspace.sharedWorkspace.runningApplications.js.filter(a=>a.activationPolicy==0).map(a=>a.processIdentifier+'"
                    + " '+a.localizedName.js).join('\\n"
                    + "')");
    }

    static boolean matchesApplication(String executable, String requested) {
        if (executable == null || !executable.contains(".app/Contents/MacOS/")) return false;
        int split = executable.indexOf(".app/Contents/MacOS/");
        String bundle = executable.substring(executable.lastIndexOf('/', split) + 1, split);
        String binary = executable.substring(split + ".app/Contents/MacOS/".length());
        if (binary.contains("/")) return false;
        AppName known = APP_NAMES.get(requested.toLowerCase(Locale.ROOT));
        if (known != null && bundle.equalsIgnoreCase(known.bundle()) && binary.equalsIgnoreCase(known.bundle()))
            return true;
        return bundle.equalsIgnoreCase(requested) || binary.equalsIgnoreCase(requested)
                || ("飞书".equals(requested) && bundle.equalsIgnoreCase("Lark") && binary.equalsIgnoreCase("Feishu"));
    }

    @Override
    public synchronized Browser personalBrowser() throws Exception {
        // WindowServer order picks the most recently visible browser without reading tab titles.
        Pointer list = ax.CGWindowListCopyWindowInfo(1 | 16, 0);
        try {
            if (list != null) for (int i = 0; i < cf.CFArrayGetCount(list); i++) {
                Pointer item = cf.CFArrayGetValueAtIndex(list, i);
                if (number(item, "kCGWindowLayer") != 0) continue;
                int pid = number(item, "kCGWindowOwnerPID");
                var process = ProcessHandle.of(pid);
                if (process.isEmpty()) continue;
                var info = process.get().info();
                String name = browserName(info.command().orElse(""), info.arguments().orElse(new String[0]));
                if (name != null) return new Browser(name, pid);
            }
        } finally {
            release(list);
        }
        String bundle = Desktop.run("查询系统默认浏览器", "/usr/bin/osascript", "-l", "JavaScript", "-e",
                "ObjC.import('AppKit'); $.NSWorkspace.sharedWorkspace.URLForApplicationToOpenURL("
                        + "$.NSURL.URLWithString('https://example.invalid')).lastPathComponent.js");
        String name = bundle.replaceFirst("\\.app$", "");
        if (!BROWSERS.contains(name)) throw new IllegalStateException("无法核验默认浏览器，请指定要操作的浏览器。");
        return new Browser(name, runningPid(name));
    }

    static String browserName(String command, String[] args) {
        if (!Desktop.personalProfile(args)) return null;
        for (String name : BROWSERS) {
            String suffix = "/" + name + ".app/Contents/MacOS/" + name;
            if (command.equalsIgnoreCase("/Applications" + suffix)
                    || command.equalsIgnoreCase("/System/Applications" + suffix)) return name;
        }
        return null;
    }

    @Override
    public long runningPid(String name) {
        try (var processes = ProcessHandle.allProcesses()) {
            var matches = processes.filter(p -> matchesApplication(p.info().command().orElse(null), name))
                    .filter(p -> Desktop.personalProfile(p.info().arguments().orElse(new String[0])))
                    .mapToLong(ProcessHandle::pid).limit(2).toArray();
            if (matches.length > 1) throw new IllegalStateException("找到多个同名应用，请指定进程号");
            return matches.length == 1 ? matches[0] : 0;
        }
    }

    @Override
    public Launch resolve(String name) {
        try {
            Launch launch = installedApplication(name);
            if (launch != null) return launch;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // An unresolved target can only receive one-time approval.
        }
        return Desktop.super.resolve(name);
    }

    static Launch installedApplication(String name) throws Exception {
        AppName known = APP_NAMES.get(name.toLowerCase(Locale.ROOT));
        String result = Desktop.run("查找应用「" + name + "」", "/usr/bin/osascript", "-l", "JavaScript", "-e",
                RESOLVE_APP, name, known == null ? name : known.bundle(), known == null ? "" : known.id());
        String[] lines = result.split("\\R");
        if (lines.length != 2 || !lines[0].startsWith("/") || !lines[0].endsWith(".app")
                || !lines[1].startsWith(lines[0] + "/Contents/MacOS/")) return null;
        return new Launch(lines[0], Path.of(lines[1]));
    }

    @Override
    public synchronized List<AppWindow> appWindows(long pid) throws Exception {
        return inspectAppWindows(pid, null);
    }

    @Override
    public synchronized void selectAppWindow(long pid, AppWindow target) throws Exception {
        inspectAppWindows(pid, target);
    }

    @Override
    public synchronized void closeAppWindow(Window target) throws Exception {
        Pointer app = ax.AXUIElementCreateApplication(Math.toIntExact(target.pid()));
        Pointer window = null, close = null;
        if (app == null) throw new Desktop.FocusUnavailable("未找到需要关闭的应用窗口");
        try {
            ax.AXUIElementSetMessagingTimeout(app, .4f);
            window = get(app, "AXFocusedWindow");
            if (window == null || !matchingSurface(bounds(window), target.bounds())
                    || !target.title().equals(text(window, "AXTitle")))
                throw new Desktop.FocusUnavailable("需要关闭的窗口已改变，请先重新观察");
            close = get(window, "AXCloseButton");
            Pointer press = names.computeIfAbsent("AXPress", k -> cf.CFStringCreateWithCString(null, k, UTF8));
            if (close == null || ax.AXUIElementPerformAction(close, press) != 0)
                throw new IllegalStateException("当前窗口未提供可核验的关闭按钮");
        } finally {
            release(close);
            release(window);
            release(app);
        }
    }

    private List<AppWindow> inspectAppWindows(long pid, AppWindow selected) throws Exception {
        if (pid <= 0 || pid > Integer.MAX_VALUE) throw new IllegalArgumentException("应用进程号无效");
        Pointer app = ax.AXUIElementCreateApplication((int) pid), windows = null;
        if (app == null) throw new Desktop.FocusUnavailable("不能读取目标应用的窗口");
        try {
            ax.AXUIElementSetMessagingTimeout(app, .4f);
            windows = get(app, "AXWindows");
            if (windows == null || cf.CFGetTypeID(windows) != cf.CFArrayGetTypeID())
                throw new Desktop.FocusUnavailable("目标应用未提供窗口列表");
            List<AppWindow> available = new ArrayList<>();
            Pointer match = null;
            int total = (int) Math.min(24, cf.CFArrayGetCount(windows));
            for (int i = 0; i < total; i++) {
                Pointer candidate = cf.CFArrayGetValueAtIndex(windows, i);
                Rectangle area = bounds(candidate);
                if (area.isEmpty()) continue;
                var choice = new AppWindow(text(candidate, "AXTitle"), area);
                available.add(choice);
                if (choice.equals(selected)) {
                    if (match != null) throw new IllegalStateException("目标窗口不唯一，请重新观察");
                    match = candidate;
                }
            }
            if (selected == null) return List.copyOf(available);
            if (match == null) throw new IllegalStateException("目标窗口已经变更，请重新列出同应用窗口");
            Pointer raise = names.computeIfAbsent("AXRaise", k -> cf.CFStringCreateWithCString(null, k, UTF8));
            Pointer focused = names.computeIfAbsent("AXFocusedWindow", k -> cf.CFStringCreateWithCString(null, k, UTF8));
            if (ax.AXUIElementPerformAction(match, raise) != 0
                    && ax.AXUIElementSetAttributeValue(app, focused, match) != 0)
                throw new Desktop.FocusUnavailable("目标窗口无法被切换到前台");
            return List.of();
        } finally {
            release(windows);
            release(app);
        }
    }

    @Override
    public Path executableForPid(long pid) {
        if (pid <= 0 || pid > Integer.MAX_VALUE) return null;
        try {
            String result = Desktop.run("核验应用进程 " + pid, "/usr/bin/osascript", "-l", "JavaScript", "-e",
                    """
                    function run(argv) {
                        ObjC.import('AppKit');
                        const pid = Number(argv[0]);
                        const app = $.NSRunningApplication.runningApplicationWithProcessIdentifier(pid);
                        return app.processIdentifier === pid ? (ObjC.unwrap(app.executableURL.path) || '') : '';
                    }
                    """, Long.toString(pid));
            if (result.startsWith("/") && result.lines().count() == 1) return Path.of(result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // A window title alone cannot identify an executable for an app grant.
        }
        return null;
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
            try {
                Desktop.run("启动应用「" + target + "」", "/usr/bin/open", "-a", target);
            } catch (Desktop.CommandFailure e) {
                String detail = e.diagnostic().toLowerCase(Locale.ROOT);
                if (detail.contains("unable to find application") || detail.contains("klsapplicationnotfounderr")
                        || detail.contains("code=-10814"))
                    throw new IOException("macOS 无法按「" + target + "」定位应用，无法据此确认它是否安装。"
                            + "如要启动，请核对应用名称，或先从 Finder 打开再切换。", e);
                throw e;
            }
        } else if (command.equals("activate")) {
            String result = Desktop.run(
                    "切换到应用进程 " + target,
                    "/usr/bin/osascript",
                    "-l",
                    "JavaScript",
                    "-e",
                    "ObjC.import('AppKit');"
                            + " $.NSRunningApplication.runningApplicationWithProcessIdentifier("
                            + Integer.parseInt(target)
                            + ").activateWithOptions(3)");
            if ("false".equals(result)) throw new IOException("macOS 未能激活目标应用，请确认应用仍在运行。");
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
                    "调整前台窗口（" + command + "）",
                    "/usr/bin/osascript",
                    "-e",
                    "tell application \"System Events\" to tell first application process whose"
                            + " frontmost is true to "
                            + script);
        }
    }
}
