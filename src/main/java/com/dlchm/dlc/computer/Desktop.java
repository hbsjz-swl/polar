package com.dlchm.dlc.computer;

import com.sun.jna.Platform;

import java.awt.Rectangle;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** OS bindings used directly by Polar. Coordinates are logical screen units. */
interface Desktop extends AutoCloseable {
    record Element(String role, String label, Rectangle bounds) {}

    record Window(
            long pid,
            String app,
            String title,
            Rectangle bounds,
            boolean secure,
            List<Element> elements) {
        boolean sameTarget(Window other) {
            return !other.secure
                    && pid == other.pid
                    && bounds.equals(other.bounds)
                    && title.equals(other.title)
                    && app.equals(other.app);
        }
    }

    Window front(boolean elements) throws Exception;

    String windows() throws Exception;

    void window(String command, String target) throws Exception;

    record Launch(String target, java.nio.file.Path executable) {}
    record AppWindow(String title, Rectangle bounds) {}
    record Browser(String name, long pid) {}

    default Browser personalBrowser() throws Exception {
        try (var processes = ProcessHandle.allProcesses()) {
            var browsers = processes.filter(p -> {
                String command = p.info().command().orElse("");
                String name = Path.of(command).getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                return name.matches("(chrome|msedge|firefox|brave|chromium)(\\.exe)?")
                        && personalProfile(p.info().arguments().orElse(new String[0]));
            }).limit(2).toList();
            if (browsers.size() == 1) return new Browser("browser", browsers.get(0).pid());
        }
        throw new IllegalStateException("无法唯一核验日常浏览器，请指定浏览器名称。");
    }

    static boolean personalProfile(String[] arguments) {
        for (String argument : arguments) {
            if (argument.startsWith("--headless") || argument.startsWith("--type=")
                    || argument.startsWith("--user-data-dir=") || argument.equals("--user-data-dir")
                    || argument.equals("--enable-automation") || argument.equals("--incognito")
                    || argument.equals("--guest") || argument.equals("-headless")
                    || argument.equals("-contentproc")) return false;
        }
        return true;
    }

    default List<AppWindow> appWindows(long pid) throws Exception {
        throw new IllegalStateException("当前平台不支持读取单个应用的窗口");
    }

    default void selectAppWindow(long pid, AppWindow target) throws Exception {
        throw new IllegalStateException("当前平台不支持切换单个应用的窗口");
    }

    default void closeAppWindow(Window target) throws Exception {
        throw new IllegalStateException("当前平台不支持按窗口身份关闭窗口");
    }

    /** The foreground app and its visible window are temporarily out of sync. */
    final class FocusUnavailable extends IllegalStateException {
        FocusUnavailable(String message) { super("desktop_window_unavailable：" + message); }
    }

    /** Return a PID only for a unique running application. Never expose the full list to the model. */
    default long runningPid(String name) { return 0; }

    /** OS fallback when Java cannot report the executable for a known PID. */
    default Path executableForPid(long pid) { return null; }

    default Launch resolve(String name) {
        return new Launch(name, null);
    }

    default void afterPanel(long targetPid) throws Exception {}

    boolean escape();

    default void close() {}

    static Desktop create() {
        if (Platform.isMac()) return new MacDesktop();
        return new SystemDesktop();
    }

    static String run(String operation, String... argv) throws Exception {
        String helper = argv[0].replaceFirst("^.*[/\\\\]", "");
        Process p;
        try {
            p = new ProcessBuilder(argv).start();
        } catch (IOException e) {
            throw new IOException(operation + "失败，无法启动系统工具 " + helper + "。", e);
        }
        try {
            p.getOutputStream().close();
            var output = readOutput(p.getInputStream(), 512 * 1024);
            var errors = readOutput(p.getErrorStream(), 2048);
            if (!p.waitFor(8, TimeUnit.SECONDS))
                throw new IOException(operation + "超时，系统工具 " + helper + " 在 8 秒内没有退出。");
            if (p.exitValue() != 0) {
                String detail = errors.get(2, TimeUnit.SECONDS).replaceAll("[\\p{Cc}\\p{Cf}\\s]+", " ").strip();
                if (detail.length() > 300) detail = detail.substring(0, 300) + "…";
                throw new CommandFailure(operation, helper, p.exitValue(), detail);
            }
            return output.get(2, TimeUnit.SECONDS).strip();
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException(operation + "失败，无法读取系统工具 " + helper + " 的输出。", e);
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    private static CompletableFuture<String> readOutput(InputStream stream, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                byte[] bytes = stream.readNBytes(limit);
                // Drain the rest so a noisy helper can still exit without blocking on its pipe.
                stream.transferTo(OutputStream.nullOutputStream());
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    final class CommandFailure extends IOException {
        private final String diagnostic;

        CommandFailure(String operation, String helper, int code, String diagnostic) {
            super(operation + "失败（" + helper + " 退出码 " + code + "）。"
                    + (diagnostic.isBlank() ? "系统工具未提供错误详情。" : "系统诊断：" + diagnostic));
            this.diagnostic = diagnostic;
        }

        String diagnostic() { return diagnostic; }
    }
}
