package com.dlchm.dlc.computer;

import com.sun.jna.Platform;

import java.awt.Rectangle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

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

    /** Return a PID only for a unique running application. Never expose the full list to the model. */
    default long runningPid(String name) { return 0; }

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

    static String run(String... argv) throws Exception {
        Process p = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            p.getOutputStream().close();
            var output =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> {
                                try (var stream = p.getInputStream()) {
                                    return stream.readNBytes(512 * 1024);
                                } catch (IOException e) {
                                    throw new java.io.UncheckedIOException(e);
                                }
                            });
            if (!p.waitFor(8, TimeUnit.SECONDS) || p.exitValue() != 0)
                throw new IOException("桌面接口不可用，请检查辅助功能授权、窗口及平台依赖");
            return new String(output.get(2, TimeUnit.SECONDS), StandardCharsets.UTF_8).strip();
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }
}
