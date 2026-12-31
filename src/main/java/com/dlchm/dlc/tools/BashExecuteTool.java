package com.dlchm.dlc.tools;

import com.dlchm.dlc.config.DlcProperties;
import com.dlchm.dlc.agent.ApprovalManager;
import com.dlchm.dlc.agent.ExecutionContext;
import com.dlchm.dlc.sandbox.BashCommandSandbox;
import com.dlchm.dlc.sandbox.PermissionMode;
import com.dlchm.dlc.sandbox.SandboxPathResolver;
import com.dlchm.dlc.sandbox.SandboxViolationException;
import com.dlchm.dlc.sandbox.ProcessIsolation;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public class BashExecuteTool {

    // A following successful screenshot can mask a child crash in the shell exit code.
    private static final java.util.regex.Pattern SEGFAULT = java.util.regex.Pattern.compile(
            "(?im)^(?:[^\\r\\n]*?bash: )?(?:line \\d+: )?\\h*\\d+\\h+Segmentation fault(?:[: ]|$)");

    static String shellResult(int exit, String output) {
        if (exit == 0 && SEGFAULT.matcher(output).find()) {
            return "Error: shell reported a segmentation fault before the last command. "
                    + "Stop and check the crash report. Do not retry the script.\n" + output;
        }
        return "Exit code: " + exit + "\n" + output;
    }

    private final SandboxPathResolver pathResolver;
    private final BashCommandSandbox commandSandbox;
    private final ToolOutputTruncator truncator;
    private final int timeoutSeconds;
    private final PermissionMode mode;
    private final ApprovalManager approvalManager;

    public BashExecuteTool(SandboxPathResolver pathResolver, BashCommandSandbox commandSandbox,
                           ToolOutputTruncator truncator, DlcProperties props,
                           ApprovalManager approvalManager) {
        this.pathResolver = pathResolver;
        this.commandSandbox = commandSandbox;
        this.truncator = truncator;
        this.timeoutSeconds = props.getBashTimeoutSeconds();
        this.mode = PermissionMode.valueOf(props.getPermissionMode());
        this.approvalManager = approvalManager;
    }

    @Tool(name = "bash_execute", description = """
            Execute a shell command with a timeout, subject to sandbox restrictions.
            Do not simulate keyboard/mouse input via ctypes. Use /computer for desktop actions.
            Stop on native crashes. Never automate granting macOS permissions.

            The command runs in the host's shell — bash on macOS and Linux, PowerShell on \
            Windows — so write it in that syntax. The current platform is stated in the \
            system prompt under Environment. The working directory is the workspace root, \
            and the command's exit code is reported back in the result.""")
    public String bashExecute(
            @ToolParam(description = "Shell command to execute") String command,
            @ToolParam(required = false, description = "Timeout in seconds") Integer timeoutOverride) {
        if (mode == PermissionMode.READ_ONLY) throw new SandboxViolationException("Bash disabled in READ_ONLY mode.");

        BashCommandSandbox.ValidationResult v = commandSandbox.validate(command);
        if (v.requiresConfirmation() && mode == PermissionMode.STANDARD
                && !ExecutionContext.approvalBypass()) {
            ApprovalManager.Request request = approvalManager.request(
                    ExecutionContext.sessionId(), "bash_execute",
                    v.reason() + ": " + command);
            throw new ApprovalRequiredException(request.id(), request.toolName(), request.summary());
        }

        int timeout = (timeoutOverride != null && timeoutOverride > 0)
                ? Math.min(timeoutOverride, 300) : timeoutSeconds;
        Process process = null;
        try (var scratch = RuntimeCache.shellScratch(pathResolver.getWorkspaceRoot())) {
            ProcessBuilder pb = new ProcessBuilder(ProcessIsolation.command(pathResolver.getWorkspaceRoot(), command));
            pb.directory(pathResolver.getWorkspaceRoot().toFile());
            // Playwright's driver creates temp artifacts before Chrome is launched.
            // Set all temp variables on the parent process, without changing HOME.
            for (String key : java.util.List.of("TMPDIR", "TMP", "TEMP")) {
                pb.environment().put(key, scratch.directory().toString());
            }
            pb.redirectErrorStream(true);
            process = pb.start();
            Process running = process;

            StringBuilder output = new StringBuilder();
            Thread readerThread = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(running.getInputStream()))) {
                    char[] chunk = new char[4_096];
                    int count;
                    while ((count = reader.read(chunk)) != -1) {
                        synchronized (output) {
                            output.append(chunk, 0, count);
                            if (output.length() > 60_000) output.delete(20_000, output.length() - 20_000);
                        }
                    }
                } catch (Exception ignored) { }
            }, "dlc-bash-output");
            readerThread.setDaemon(true);
            readerThread.start();
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                ProcessIsolation.destroyTree(process);
                return truncator.truncate("Timed out after " + timeout + "s.\n" + output);
            }
            readerThread.join(1_000);
            return truncator.truncate(shellResult(process.exitValue(), output.toString()));
        } catch (InterruptedException e) {
            ProcessIsolation.destroyTree(process);
            Thread.currentThread().interrupt();
            return "Error: shell command cancelled";
        } catch (Exception e) {
            ProcessIsolation.destroyTree(process);
            return "Error: " + e.getMessage();
        }
    }
}
