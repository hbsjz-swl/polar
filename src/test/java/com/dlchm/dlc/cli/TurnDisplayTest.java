package com.dlchm.dlc.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TurnDisplayTest {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final TurnDisplay display = new TurnDisplay(
            new PrintStream(bytes, true, StandardCharsets.UTF_8), "polar> ");

    @Test void reasoningOnlyPrintsOncePerPhase() {
        for (int i = 0; i < 10000; i++) display.thinking();
        display.text("");
        display.thinking();
        display.text("第");
        display.text("一轮\n");
        display.thinking();
        display.text("继续");
        assertEquals("thinking...%npolar> 第一轮%nthinking...%npolar> 继续".formatted(),
                bytes.toString(StandardCharsets.UTF_8));
    }

    @Test void splitControlsCannotMoveCursorOrChangeWindowTitle() {
        display.text("中文🙂\r\033");
        display.text("]0;title\007\u009b2J\b\tOK\r\n");
        assertEquals("中文🙂]0;title2J\tOK\n", bytes.toString(StandardCharsets.UTF_8));
    }
}
