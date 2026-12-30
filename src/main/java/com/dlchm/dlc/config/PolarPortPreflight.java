package com.dlchm.dlc.config;

import com.dlchm.dlc.DlcApplication;
import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.boot.web.server.AbstractConfigurableWebServerFactory;
import org.springframework.boot.web.server.PortInUseException;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Runs after Spring has applied server.port and server.address, before Netty starts. */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
final class PolarPortPreflight implements WebServerFactoryCustomizer<AbstractConfigurableWebServerFactory> {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final ProcessHandle SELF = ProcessHandle.current();

    @Override
    public void customize(AbstractConfigurableWebServerFactory factory) {
        int port = factory.getPort();
        if (port <= 0) return;
        InetAddress address = factory.getAddress();
        try {
            if (address != null && !address.isAnyLocalAddress()
                    && NetworkInterface.getByInetAddress(address) == null) return;
            if (available(address, port)) return;

            ProcessHandle old = listener(port);
            if (old == null || !sameInstallation(old)) {
                if (available(address, port)) return;
                System.err.printf("Polar: 端口 %d 的监听者%s无法确认为本安装的旧实例，已保留。"
                                + "可用 --server.port=0 或 --spring.main.web-application-type=none 启动。%n",
                        port, old == null ? "" : " (PID " + old.pid() + ") ");
                throw new PortInUseException(port);
            }

            System.err.printf("Polar: 端口 %d 正由旧实例 PID %d 使用，正在停止旧实例…%n", port, old.pid());
            stop(old, address, port);
            System.err.printf("Polar: 端口 %d 已释放，继续启动。%n", port);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Polar 启动预检被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("Polar 无法检查端口 " + port + "，请检查监听地址和进程访问权限", e);
        }
    }

    private static boolean available(InetAddress address, int port) throws IOException, InterruptedException {
        // On macOS SO_REUSEADDR can bind 127.0.0.1 even while *:port is listening.
        // Allow reuse for TIME_WAIT sockets only when no TCP listener remains.
        return canBind(address, port, false)
                || (!WINDOWS && canBind(address, port, true) && listeningPids(port).isEmpty());
    }

    private static boolean canBind(InetAddress address, int port, boolean reuse) throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(reuse);
            socket.bind(new InetSocketAddress(address, port));
            return true;
        } catch (BindException occupied) {
            return false;
        }
    }

    private static void stop(ProcessHandle old, InetAddress address, int port) throws IOException, InterruptedException {
        if (canBind(address, port, false)) return;
        if (!old.isAlive() || !old.equals(listener(port))) {
            if (available(address, port)) return;
            throw new PortInUseException(port);
        }
        // A job suspended with Ctrl-Z cannot run its JVM shutdown hooks until resumed.
        boolean suspended = !WINDOWS && run("/bin/ps", "-p", Long.toString(old.pid()), "-o", "stat=")
                .strip().startsWith("T");
        if (!old.destroy() && old.isAlive()) throw new IllegalStateException("无法停止旧实例 PID " + old.pid());
        if (suspended && old.isAlive()) run("/bin/kill", "-CONT", Long.toString(old.pid()));
        if (awaitRelease(address, port, 10)) return;

        // Reconfirm the listener and process identity after the graceful shutdown period.
        if (old.equals(listener(port)) && sameInstallation(old)) {
            System.err.printf("Polar: 旧实例 PID %d 退出超时，正在强制停止。%n", old.pid());
            old.destroyForcibly();
            if (awaitRelease(address, port, 3)) return;
        }
        throw new PortInUseException(port);
    }

    // A terminated child can remain visible as a zombie until its parent reaps it.
    private static boolean awaitRelease(InetAddress address, int port, int seconds)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        do {
            Thread.sleep(200);
            if (available(address, port)) return true;
        } while (System.nanoTime() < deadline);
        return false;
    }

    private static boolean sameInstallation(ProcessHandle old) throws IOException, InterruptedException {
        ProcessHandle.Info current = SELF.info();
        ProcessHandle.Info info = old.info();
        if (old.pid() == SELF.pid() || current.user().isEmpty() || !current.user().equals(info.user())
                || current.startInstant().isEmpty() || info.startInstant().isEmpty()
                || !info.startInstant().get().isBefore(current.startInstant().get())) return false;
        String executable = Path.of(info.command().orElse("")).getFileName().toString().toLowerCase(Locale.ROOT);
        if (!executable.equals(WINDOWS ? "java.exe" : "java")) return false;

        File jar = new ApplicationHome(DlcApplication.class).getSource();
        if (jar == null || !jar.isFile()) return false;
        String[] args = info.arguments().orElse(null);
        if (args == null && WINDOWS) {
            // Windows JDKs may omit other processes' arguments. Match the official launcher only.
            String command = powershell("(Get-CimInstance Win32_Process -Filter 'ProcessId=" + old.pid()
                    + "').CommandLine").strip();
            return windowsLaunch(command, jar.getAbsolutePath());
        }
        if (args == null) return false;
        int index = 0;
        while (index < args.length && (args[index].startsWith("-D") || args[index].startsWith("-X"))) index++;
        if (index + 1 >= args.length || !args[index].equals("-jar")) return false;
        Path other = Path.of(args[index + 1]);
        return other.isAbsolute() && Files.isSameFile(other, jar.toPath());
    }

    private static boolean windowsLaunch(String command, String jar) {
        String target = Pattern.quote(jar);
        return command.matches("(?i)^(?:\"[^\"]*java(?:\\.exe)?\"|[^\\s\"]*java(?:\\.exe)?)"
                + "(?:\\s+-D\\S+)*\\s+-jar\\s+(?:\"" + target + "\"|" + target + ")(?:\\s+.*)?$");
    }

    /** Only a unique TCP listener is eligible. Never pick an arbitrary process on a shared port. */
    private static ProcessHandle listener(int port) throws IOException, InterruptedException {
        List<Long> pids = listeningPids(port);
        if (pids.size() != 1) return null;
        return ProcessHandle.of(pids.get(0)).orElse(null);
    }

    private static List<Long> listeningPids(int port) throws IOException, InterruptedException {
        String output;
        if (WINDOWS) {
            output = powershell("Get-NetTCPConnection -State Listen -LocalPort " + port
                    + " | Select-Object -ExpandProperty OwningProcess -Unique");
        } else {
            String lsof = Files.isExecutable(Path.of("/usr/sbin/lsof")) ? "/usr/sbin/lsof" : "/usr/bin/lsof";
            if (Files.isExecutable(Path.of(lsof))) {
                output = run(lsof, "-nP", "-a", "-t", "-iTCP:" + port, "-sTCP:LISTEN");
            } else {
                String ss = Files.isExecutable(Path.of("/usr/bin/ss")) ? "/usr/bin/ss" : "/usr/sbin/ss";
                String sockets = run(ss, "-H", "-ltnp", "sport = :" + port);
                if (sockets.lines().anyMatch(line -> !line.contains("pid="))) {
                    throw new IOException("无法读取监听进程 PID");
                }
                output = Pattern.compile("pid=(\\d+)").matcher(sockets).results()
                        .map(match -> match.group(1)).collect(java.util.stream.Collectors.joining("\n"));
            }
        }
        return output.lines().map(String::strip).filter(line -> !line.isEmpty())
                .map(Long::parseLong).distinct().toList();
    }

    private static String powershell(String script) throws IOException, InterruptedException {
        String shell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0",
                "powershell.exe").toString();
        return run(shell, "-NoProfile", "-NonInteractive", "-Command",
                "[Console]::OutputEncoding=[Text.Encoding]::UTF8; " + script);
    }

    private static String run(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IOException("执行超时 " + command[0]);
            if (process.exitValue() != 0) return "";
            return new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
