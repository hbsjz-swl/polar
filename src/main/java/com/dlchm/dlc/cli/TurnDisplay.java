package com.dlchm.dlc.cli;

import java.io.PrintStream;
import java.util.regex.Pattern;

/** Append-only output keeps terminal redraws independent of reasoning token rate. */
final class TurnDisplay {
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}&&[^\\n\\t]]");
    private final PrintStream out;
    private final String prompt;
    private boolean thinking;

    TurnDisplay(PrintStream out, String prompt) {
        this.out = out;
        this.prompt = prompt;
    }

    void thinking() {
        if (thinking) return;
        thinking = true;
        out.println("thinking...");
    }

    void text(String chunk) {
        String text = plain(chunk);
        if (text.isEmpty()) return;
        if (thinking) {
            out.print(prompt);
            thinking = false;
        }
        out.print(text);
    }

    // Neutralize even a lone escape in a split stream. Keep the printable payload visible.
    static String plain(String value) {
        return value == null ? "" : CONTROLS.matcher(value).replaceAll("");
    }
}
