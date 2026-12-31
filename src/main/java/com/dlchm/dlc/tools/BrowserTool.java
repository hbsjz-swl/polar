package com.dlchm.dlc.tools;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.ConnectException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dlchm.dlc.agent.ExecutionContext;
import com.dlchm.dlc.sandbox.Platform;
import com.dlchm.dlc.sandbox.ProcessIsolation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Explicit headless requests only. Personal browser windows are operated by ComputerTurn.
 */
public class BrowserTool {

    private static final Path SCRIPTS_DIR = Path.of(System.getProperty("user.home"), ".dlc", "scripts");
    private static final int TIMEOUT_SECONDS = 120;
    private static final int CDP_PORT = 9222;
    private static final String CDP_URL = "http://127.0.0.1:" + CDP_PORT;
    /** Last known tab URLs, replayed on the next launch so a restart is not a blank slate. */
    private static final String TABS_FILE = "last-tabs.txt";
    private static final int MAX_RESTORED_TABS = 8;
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final String PYTHON_CMD = IS_WINDOWS ? "python" : "python3";

    private final ToolOutputTruncator truncator;
    private volatile Process ownedChrome;
    private String cdpUrl;
    private final boolean managedEndpoint;
    private final Path runtime;
    private final Path profile;
    private final Path script;
    private final ObjectMapper mapper = new ObjectMapper();
    private String cdpProblem;

    public BrowserTool(ToolOutputTruncator truncator) {
        this(truncator, CDP_URL, Path.of(System.getProperty("user.home"), ".dlc", "browser"));
    }

    BrowserTool(ToolOutputTruncator truncator, String cdpUrl, Path runtime) {
        this(truncator, cdpUrl, runtime, SCRIPTS_DIR.resolve("browser_cdp.py"));
    }

    BrowserTool(ToolOutputTruncator truncator, String cdpUrl, Path runtime, Path script) {
        this.truncator = truncator;
        this.managedEndpoint = CDP_URL.equals(cdpUrl);
        this.cdpUrl = managedEndpoint ? null : cdpUrl;
        this.runtime = runtime;
        this.profile = runtime.resolve(managedEndpoint ? "headless-profile" : "profile");
        this.script = script;
    }

    @Tool(name = "browser_start", description = "Start Polar's isolated headless Chrome for an explicit headless request. "
            + "It does not share the user's login. Returns the list of open tabs, and reopens the tabs "
            + "from the previous session so page context survives a restart. "
            + "Set force=true ONLY when browser_action/browser_view report the browser is unresponsive "
            + "(CDP connect timeouts): it restarts the DLC-managed Chrome and reopens the current tabs, "
            + "and never touches the user's own Chrome windows. "
            + "MUST call this before browser_view or browser_action.")
    public synchronized String browserStart(
            @ToolParam(required = false, description = "Restart the DLC-managed Chrome when it is unresponsive "
                    + "(CDP connect timeouts). Only affects the browser DLC launched, never the user's own Chrome. "
                    + "Default false.") Boolean force) {
        if (managedEndpoint && !ExecutionContext.headlessRequested())
            return "Error: 本轮未明确要求无头浏览器，请使用桌面浏览器。";
        try {
            Files.createDirectories(runtime);
            // Serialize startup across DLC instances, in addition to method synchronization.
            try (FileChannel channel = FileChannel.open(runtime.resolve("launch.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock lock;
                try { lock = channel.tryLock(); }
                catch (java.nio.channels.OverlappingFileLockException e) { lock = null; }
                if (lock == null) return "Error: Another DLC instance is starting Chrome. Wait and observe again.";
                try (FileLock acquired = lock) {
                    if (Boolean.TRUE.equals(force)) {
                        String problem = restartManagedChrome();
                        if (problem != null) return problem;
                    }
                    String tabs = listTabsViaCdp();
                    if (tabs != null) {
                        rememberTabs();
                        return "Chrome is already running.\n" + tabs;
                    }
                    if (cdpProblem != null && !managedEndpoint) return "Error: " + cdpProblem;
                    if ((ownedChrome != null && ownedChrome.isAlive()) || BrowserCacheCleaner.inUse(profile)) {
                        return "Error: DLC Chrome is running but CDP is unavailable. Do not launch another browser or delete profile locks.";
                    }
                    String os = System.getProperty("os.name", "").toLowerCase();
                    String executable = os.contains("mac") ? findChromeMac()
                            : os.contains("win") ? findChromeWindows() : findChromeLinux();
                    if (executable == null) return "Error: Google Chrome is not installed.";
                    Files.createDirectories(profile);
                    Path tmp = runtime.resolve("tmp/chrome");
                    Files.createDirectories(tmp);
                    Path startupLog = runtime.resolve("chrome-startup.log");
                    List<String> cmd = new ArrayList<>(List.of(executable, "--headless=new",
                            "--remote-debugging-address=127.0.0.1", "--remote-debugging-port=" + (managedEndpoint ? 0 : CDP_PORT),
                            "--user-data-dir=" + profile,
                            "--disk-cache-size=67108864", "--media-cache-size=33554432",
                            "--no-first-run", "--no-default-browser-check"));
                    // Reopen where the last session left off instead of dumping the
                    // agent back on about:blank with no page context.
                    List<String> reopened = rememberedTabs();
                    cmd.addAll(reopened.isEmpty() ? List.of("about:blank") : reopened);
                    ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                            .redirectOutput(startupLog.toFile());
                    setTemporaryEnvironment(pb, tmp);
                    ownedChrome = pb.start();
                    for (int i = 0; i < 30; i++) {
                        tabs = listTabsViaCdp();
                        if (tabs != null) {
                            rememberTabs();
                            return "Chrome started successfully.\n" + tabs;
                        }
                        if (!ownedChrome.isAlive()) break;
                        Thread.sleep(250);
                    }
                    // Only clean up the process we started. Never close the user's other Chrome.
                    ProcessIsolation.destroyTree(ownedChrome);
                    ownedChrome = null;
                    String detail = Files.readString(startupLog, StandardCharsets.UTF_8);
                    if (detail.length() > 2400) detail = detail.substring(detail.length() - 2400);
                    return "Error: Chrome did not expose a valid CDP endpoint. Startup log: "
                            + startupLog + "\n" + detail;
                }
            }
        } catch (InterruptedException e) {
            ProcessIsolation.destroyTree(ownedChrome);
            ownedChrome = null;
            Thread.currentThread().interrupt();
            return "Error: Chrome startup cancelled.";
        } catch (Exception e) {
            ProcessIsolation.destroyTree(ownedChrome);
            ownedChrome = null;
            return "Error starting Chrome: " + e.getMessage();
        }
    }

    /** No-argument form for callers that only need a connection. */
    String browserStart() {
        return browserStart(Boolean.FALSE);
    }

    /**
     * Kill and wait out the DLC-managed Chrome so a wedged session can be rebuilt.
     *
     * <p>Matched by this tool's own profile path, which appears in the command line
     * of the process DLC launched — so the user's other Chrome windows are never
     * touched. Returns an error string when restarting is not ours to do, or
     * {@code null} when the endpoint is gone and a fresh launch can proceed.</p>
     */
    private String restartManagedChrome() {
        if (!managedEndpoint) {
            return "Error: Cannot restart a browser DLC did not launch. "
                    + "Close the stuck window manually, then call browser_start.";
        }
        try {
            // destroyTree handles the common case. pkill is the belt-and-braces
            // path for a Chrome this process lost track of, so its absence must
            // not abort the restart: a slim container image often has no pkill,
            // and losing one round of cleanup is better than refusing to recover.
            ProcessIsolation.destroyTree(ownedChrome);
            if (!IS_WINDOWS && Platform.findOnPath("pkill") != null) {
                Process killed = new ProcessBuilder("pkill", "-f", profile.toString())
                        .redirectErrorStream(true).start();
                killed.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
            // Fall through: the wait loop below still gives an in-flight exit a chance.
        } finally {
            ownedChrome = null;
        }
        for (int i = 0; i < 25; i++) {
            if (listTabsViaCdp() == null) {
                return null;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "Error: Browser restart interrupted.";
            }
        }
        return "Error: The previous Chrome did not exit; close it manually and call browser_start again.";
    }

    @Tool(name = "browser_view", description = "Analyze the current page in the browser. "
            + "Returns success, title, URL, tab, viewport, screenshot, actionable element refs, "
            + "headings, iframe selectors and main text content. "
            + "interactive_elements entries carry obscured=true (and blocked_by) when something covers them: "
            + "those cannot be clicked right now, so pick another target instead of retrying them. "
            + "A page_blocked field appears when a large iframe or a CAPTCHA/verification widget covers the page; "
            + "in the captcha case no click will succeed and the user has to complete it in the visible window. "
            + "Call browser_start first, then use this to understand the page before performing actions.")
    public synchronized String browserView(
            @ToolParam(required = false, description = "Tab index to view (default: 0 = first tab)") Integer tab,
            @ToolParam(required = false, description = "Optional path to save screenshot, e.g. /tmp/page.png") String screenshot) {

        String notConnected = connectIfNeeded();
        if (notConnected != null) return notConnected;
        if (!Files.exists(script)) {
            return "Error: browser_cdp.py not found. Restart DLC to extract built-in scripts.";
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(PYTHON_CMD);
        cmd.add(script.toString());
        cmd.add("view");
        cmd.add("--cdp-url");
        cmd.add(cdpUrl);
        if (tab != null) {
            cmd.add("--tab");
            cmd.add(String.valueOf(tab));
        }
        // Auto-screenshot: always capture so the model can "see" the page
        cmd.add("--screenshot");
        cmd.add((screenshot != null && !screenshot.isBlank()) ? screenshot
                : screenshotPath("view").toString());
        return runProcess(cmd);
    }

    @Tool(name = "browser_action", description = "Perform actions on the current browser page. "
            + "Call browser_view first to understand the page layout, then use this to interact. "
            + "Supported actions: goto (navigate to URL), click, click_xy (click at pixel coordinates x,y), "
            + "fill, select, check, uncheck, hover, "
            + "press, type, scroll, screenshot, get_text, get_attr, evaluate, wait, assert, back, forward, reload. "
            + "Target elements using ref from the latest observation, selector, role/name, label, or text. "
            + "Returns success, failed_step, final page observation and screenshot; stops at the first failed action. "
            + "A step may also report narrowed=true (selector matched several elements and was narrowed) "
            + "or no_op=true (URL and page text unchanged, so the click likely did not register - re-observe). "
            + "If the target was COVERED by another element the result carries blocked_by (what is on top) and "
            + "blocked_kind:\"obscured\", or blocked_kind:\"captcha\" when a verification widget is gating the page. "
            + "These are NOT selector errors - the element was found and is usable, so another ref or selector "
            + "will be refused identically. Do not force the click. For blocked_kind:\"captcha\" the step needs "
            + "the user: tell them which step is blocked in the visible window, list what is already collected, "
            + "and wait; browser_view still works to confirm once they have finished it. "
            + "Observation elements carry obscured=true when something covers them, so do not target those. "
            + "For fill/type/select the value may also be passed as \"text\". "
            + "Actions execute in sequence. The browser stays open after actions complete - "
            + "login state, cookies, and page state are PRESERVED for next call.")
    public synchronized String browserAction(
            @ToolParam(description = "JSON array of actions. Examples:\n"
                    + "Navigate: [{\"action\":\"goto\",\"url\":\"https://example.com\"}]\n"
                    + "Fill + Click: [{\"action\":\"fill\",\"selector\":\"#username\",\"value\":\"admin\"},"
                    + "{\"action\":\"fill\",\"selector\":\"#password\",\"value\":\"123\"},"
                    + "{\"action\":\"click\",\"selector\":\"button[type=submit]\"}]\n"
                    + "Click coordinates: [{\"action\":\"click_xy\",\"x\":120,\"y\":340}]\n"
                    + "Get text: [{\"action\":\"get_text\",\"selector\":\".result\"}]\n"
                    + "Scroll: [{\"action\":\"scroll\",\"direction\":\"down\",\"amount\":500}]\n"
                    + "Selectors: text=Submit, #id, .class, input[name=email], button:has-text(\"OK\")") String actions,
            @ToolParam(required = false, description = "Tab index (default: 0)") Integer tab,
            @ToolParam(required = false, description = "Optional path to save final screenshot") String screenshot) {

        String notConnected = connectIfNeeded();
        if (notConnected != null) return notConnected;
        if (!Files.exists(script)) {
            return "Error: browser_cdp.py not found. Restart DLC to extract built-in scripts.";
        }

        // 将 JSON 写入临时文件，避免 Windows 命令行双引号转义问题
        Path actionsFile;
        try {
            var parsed = mapper.readTree(actions);
            if (parsed == null || !parsed.isArray() || parsed.isEmpty() || parsed.size() > 20) {
                return "Error: actions must be a JSON array with 1..20 actions.";
            }
            Files.createDirectories(runtime.resolve("worker-tmp"));
            actionsFile = Files.createTempFile(runtime.resolve("worker-tmp"), "dlc-actions-", ".json");
            Files.writeString(actionsFile, actions, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "Error: Failed to write actions file: " + e.getMessage();
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(PYTHON_CMD);
        cmd.add(script.toString());
        cmd.add("action");
        cmd.add("--cdp-url");
        cmd.add(cdpUrl);
        cmd.add("--actions-file");
        cmd.add(actionsFile.toString());
        if (tab != null) {
            cmd.add("--tab");
            cmd.add(String.valueOf(tab));
        }
        // Auto-screenshot: always capture so the model can "see" the result
        cmd.add("--screenshot");
        cmd.add((screenshot != null && !screenshot.isBlank()) ? screenshot
                : screenshotPath("action").toString());
        try {
            return runProcess(cmd);
        } finally {
            try { Files.deleteIfExists(actionsFile); } catch (Exception ignored) { }
        }
    }

    // ==================== Helpers ====================

    /**
     * Query CDP endpoint to list open tabs. Returns null if Chrome is not running.
     */
    private String listTabsViaCdp() {
        cdpProblem = null;
        try {
            discoverManagedEndpoint();
            var version = readCdpJson("/json/version");
            URI websocket = URI.create(version.path("webSocketDebuggerUrl").asText(""));
            if (!"ws".equals(websocket.getScheme()) || websocket.getPath() == null
                    || !websocket.getPath().startsWith("/devtools/browser/")) {
                cdpProblem = "Endpoint is occupied by a service without a Chrome CDP endpoint.";
                return null;
            }
            return formatTabs(readCdpJson("/json/list").toString());
        } catch (ConnectException ignored) {
            return null;
        } catch (Exception e) {
            cdpProblem = "CDP endpoint is invalid or unavailable: " + e.getMessage();
            return null;
        }
    }

    /**
     * Make sure a browser is reachable before a view/action call runs.
     *
     * <p>A turn often opens with browser_action and only then learns Chrome is not
     * connected, spending a round trip on an error the tool could have handled. The
     * user asked for the browser in the first place, so connecting on demand is
     * expected behaviour rather than a surprise — but only DLC's own Chrome is ever
     * launched; an attached external endpoint is never started behind the user's
     * back. Returns {@code null} when connected, otherwise the error to surface.</p>
     */
    private String connectIfNeeded() {
        if (managedEndpoint && !ExecutionContext.headlessRequested())
            return "Error: 本轮未明确要求无头浏览器，请使用桌面浏览器。";
        if (listTabsViaCdp() != null) return null;
        if (managedEndpoint) {
            String started = browserStart(Boolean.FALSE);
            if (listTabsViaCdp() != null) return null;
            if (started.startsWith("Error")) return started;
        }
        return "Error: " + (cdpProblem != null ? cdpProblem
                : "Chrome is not connected. Call browser_start once before operating.");
    }

    /**
     * Snapshot the live http(s) tabs so the next launch can reopen them. A failed
     * CDP read leaves the previous snapshot untouched — that file is the only
     * record of where the user was, and a dead endpoint is not evidence of a blank
     * session.
     */
    private void rememberTabs() {
        List<String> urls = openTabUrls();
        if (urls == null) return;
        try {
            Path file = runtime.resolve(managedEndpoint ? "headless-tabs.txt" : TABS_FILE);
            if (urls.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            Files.createDirectories(runtime);
            Files.write(file, urls, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // Tab restoration is a convenience; never fail a browser call over it.
        }
    }

    /** Live http(s) tab URLs, or {@code null} when CDP cannot be read. */
    private List<String> openTabUrls() {
        com.fasterxml.jackson.databind.JsonNode targets;
        try {
            discoverManagedEndpoint();
            targets = readCdpJson("/json/list");
        } catch (Exception e) {
            return null;
        }
        if (targets == null || !targets.isArray()) return null;
        List<String> urls = new ArrayList<>();
        for (var target : targets) {
            if (!"page".equals(target.path("type").asText())) continue;
            String url = target.path("url").asText("");
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue;
            // A blank title means the page never rendered: a DNS error, an HTTP error
            // page, or a navigation still stuck. Replaying that next session hands the
            // agent a zombie tab (one run reopened a dead search URL, then browser_view
            // showed about:blank while the tab list still advertised the old address).
            // Only pages that actually loaded are worth remembering.
            if (target.path("title").asText("").isBlank()) continue;
            urls.add(url);
        }
        return urls;
    }

    List<String> rememberedTabs() {
        try {
            Path file = runtime.resolve(managedEndpoint ? "headless-tabs.txt" : TABS_FILE);
            if (!Files.isRegularFile(file) || Files.size(file) > 8_192) return List.of();
            List<String> urls = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String url = line.trim();
                if (!url.startsWith("http://") && !url.startsWith("https://")) continue;
                urls.add(url);
                if (urls.size() >= MAX_RESTORED_TABS) break;
            }
            return urls;
        } catch (Exception e) {
            return List.of();
        }
    }

    private void discoverManagedEndpoint() throws Exception {
        if (!managedEndpoint) return;
        Path active = profile.resolve("DevToolsActivePort");
        if (!Files.isRegularFile(active) || Files.size(active) > 1024)
            throw new java.io.IOException("No managed headless browser endpoint");
        List<String> lines = Files.readAllLines(active, StandardCharsets.UTF_8);
        if (lines.size() < 2 || !lines.get(1).startsWith("/devtools/browser/"))
            throw new java.io.IOException("Invalid headless endpoint");
        int port = Integer.parseInt(lines.get(0));
        if (port < 1 || port > 65535) throw new java.io.IOException("Invalid headless port");
        cdpUrl = "http://127.0.0.1:" + port;
    }

    private com.fasterxml.jackson.databind.JsonNode readCdpJson(String endpoint) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) URI.create(cdpUrl + endpoint).toURL().openConnection();
        conn.setConnectTimeout(1500);
        conn.setReadTimeout(1500);
        try {
            if (conn.getResponseCode() != 200) throw new java.io.IOException(endpoint + " returned HTTP " + conn.getResponseCode());
            try (var input = conn.getInputStream()) { return mapper.readTree(input); }
        } finally { conn.disconnect(); }
    }

    String formatTabs(String jsonArray) throws Exception {
        var targets = mapper.readTree(jsonArray);
        if (targets == null || !targets.isArray()) throw new java.io.IOException("CDP tab list must be a JSON array");
        StringBuilder result = new StringBuilder("Open tabs:\n");
        int index = 0;
        for (var target : targets) {
            if (!"page".equals(target.path("type").asText())) continue;
            result.append("  [").append(index++).append("] ")
                    .append(target.path("title").asText()).append(" - ")
                    .append(target.path("url").asText()).append('\n');
        }
        if (index == 0) result.append("  (no tabs open)\n");
        return result.toString();
    }

    private Path screenshotPath(String operation) {
        String session = Integer.toHexString(String.valueOf(ExecutionContext.sessionId()).hashCode());
        return runtime.resolve("screenshots").resolve(session).resolve(operation + ".png");
    }

    private static void setTemporaryEnvironment(ProcessBuilder pb, Path tmp) {
        for (String name : List.of("TMPDIR", "TMP", "TEMP")) pb.environment().put(name, tmp.toString());
    }

    private String findChromeMac() {
        String[] paths = {
                "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                "/Applications/Chromium.app/Contents/MacOS/Chromium",
                System.getProperty("user.home") + "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
        };
        for (String p : paths) {
            if (Files.exists(Path.of(p))) return p;
        }
        return null;
    }

    private String findChromeWindows() {
        // The three default install locations, then the registry. A machine
        // where an admin relocated Chrome has none of them, and asking the user
        // to reinstall the browser is a poor answer when the registry knows.
        String[] paths = {
                "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
                "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
                System.getenv("PROGRAMFILES") + "\\Google\\Chrome\\Application\\chrome.exe",
                System.getenv("PROGRAMFILES(X86)") + "\\Google\\Chrome\\Application\\chrome.exe",
                System.getenv("LOCALAPPDATA") + "\\Google\\Chrome\\Application\\chrome.exe"
        };
        for (String p : paths) {
            if (p != null && Files.exists(Path.of(p))) return p;
        }
        String registered = chromePathFromRegistry();
        if (registered != null) return registered;
        // Last resort: the launcher is on PATH for some package managers.
        return Platform.findOnPath("chrome");
    }

    /**
     * Reads Chrome's install location from the registry.
     *
     * <p>Returns {@code null} on any failure: {@code reg} is absent on a
     * non-Windows host, the key may not exist, and the output layout varies
     * between registry views. All three are ordinary, not worth surfacing.</p>
     */
    private String chromePathFromRegistry() {
        try {
            Process process = new ProcessBuilder("reg", "query",
                    "HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\chrome.exe",
                    "/ve")
                    .redirectErrorStream(true).start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            for (String line : new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                int at = line.indexOf("REG_");
                if (at < 0) continue;
                String value = line.substring(line.indexOf(' ', at)).trim();
                if (value.toLowerCase().contains("chrome.exe") && Files.exists(Path.of(value))) {
                    return value;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private String findChromeLinux() {
        String[] names = {"google-chrome", "google-chrome-stable", "chromium-browser", "chromium"};
        for (String name : names) {
            // Scanning PATH beats shelling out to `which` once per candidate:
            // four process launches on a path that is usually present or absent
            // entirely, and `which` does not exist on a slim container image.
            String found = Platform.findOnPath(name);
            if (found != null) return found;
        }
        return "google-chrome";
    }

    private String runProcess(List<String> command) {
        Process process = null;
        RuntimeCache.Scratch scratch = null;
        try {
            scratch = RuntimeCache.scratch(runtime.resolve("worker-tmp"), "browser-", true);
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            setTemporaryEnvironment(pb, scratch.directory());
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            process = pb.start();
            Process running = process;

            StringBuilder output = new StringBuilder();
            Thread readerThread = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] chunk = new char[4_096];
                    int count;
                    while ((count = reader.read(chunk)) != -1) {
                        synchronized (output) {
                            output.append(chunk, 0, count);
                            if (output.length() > 60_000) output.delete(20_000, output.length() - 20_000);
                        }
                    }
                } catch (Exception ignored) { }
            }, "dlc-browser-output");
            readerThread.setDaemon(true);
            readerThread.start();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                ProcessIsolation.destroyTree(process);
                return "Error: Browser operation timed out after " + TIMEOUT_SECONDS + "s.";
            }
            readerThread.join(1_000);

            String result = normalizeProcessOutput(output.toString());

            if (process.exitValue() != 0) {
                if (result.contains("No module named 'playwright'")) {
                    return "Error: Playwright is not installed. "
                            + "Run: pip3 install playwright && playwright install chromium";
                }
                if (result.contains("connect") && result.contains("refused")) {
                    return "Error: Cannot connect to Chrome. Call browser_start first.";
                }
                if (result.contains("connect_over_cdp") && result.toLowerCase().contains("timeout")) {
                    // A wedged renderer (typically an unfinished navigation to an
                    // unreachable host) blocks the whole CDP session while the HTTP
                    // endpoints keep answering. The model must rebuild the browser,
                    // and saying so beats letting it retry a doomed call.
                    return "Error: 浏览器 CDP 无响应（页面可能卡死）。请调用 browser_start 并传 force=true "
                            + "重启 DLC 管理的浏览器，然后重新观察页面；不要重复原调用。原始错误: "
                            + result.substring(0, Math.min(300, result.length()));
                }
                // Structured Python failures retain the screenshot and actual page state.
                if (result.stripLeading().startsWith("{")) return result;
                return "Error (exit " + process.exitValue() + "): " + result;
            }

            // Let AgentLoop interpret structured status before it compacts the result.
            return result.stripLeading().startsWith("{") ? result : truncator.truncate(result);
        } catch (InterruptedException e) {
            ProcessIsolation.destroyTree(process);
            Thread.currentThread().interrupt();
            return "Error: Browser operation cancelled.";
        } catch (Exception e) {
            ProcessIsolation.destroyTree(process);
            return "Error: " + e.getMessage();
        } finally {
            if (scratch != null) scratch.close();
        }
    }

    String normalizeProcessOutput(String output) {
        String result = output.strip();
        // Playwright's Node driver writes deprecation warnings to stderr. The
        // Python protocol emits one JSON line, which must remain machine-readable.
        int jsonLine = result.lastIndexOf("\n{");
        String candidate = jsonLine >= 0 ? result.substring(jsonLine + 1) : result;
        try {
            if (mapper.readTree(candidate).isObject()) return candidate;
        } catch (Exception ignored) { }
        return result;
    }

    @PreDestroy
    public synchronized void closeOwnedBrowser() {
        if (ownedChrome != null) rememberTabs();
        ProcessIsolation.destroyTree(ownedChrome);
        ownedChrome = null;
    }
}
