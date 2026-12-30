package com.dlchm.dlc.tools;

import com.dlchm.dlc.agent.ToolResultStatus;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class BashExecuteToolTest {
    @Test void reportsChildCrashEvenWhenScreenshotSucceeded() {
        String log = "/bin/bash: line 12:  1732 Segmentation fault: 11  python3 <<'EOF'\nok";
        assertTrue(ToolResultStatus.failed(BashExecuteTool.shellResult(0, log)));
        assertTrue(ToolResultStatus.failed(BashExecuteTool.shellResult(139, "")));
        assertEquals("Exit code: 0\nno segmentation fault", BashExecuteTool.shellResult(0, "no segmentation fault"));
    }
}
