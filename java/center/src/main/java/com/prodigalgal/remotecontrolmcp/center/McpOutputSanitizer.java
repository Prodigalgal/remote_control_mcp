package com.prodigalgal.remotecontrolmcp.center;

import java.util.regex.Pattern;

/**
 * Stateless text projection sanitizer for MCP {@code command} output.
 *
 * <p>Strips ANSI terminal escape sequences (CSI/OSC/charset), collapses
 * carriage-return progress-bar overwrite frames ({@code \r}), and compresses
 * excessive blank-line runs while keeping raw database/Console logs untouched.</p>
 */
final class McpOutputSanitizer {
    // OSC sequences terminated by BEL (\u0007) or ST (\u001b\\)
    private static final Pattern ANSI_OSC = Pattern.compile("\\u001B\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)");
    // CSI sequences: ESC [ params intermediates final-byte
    private static final Pattern ANSI_CSI = Pattern.compile("\\u001B\\[[0-?]*[ -/]*[@-~]");
    // Charset designation & 2-byte ESC sequences
    private static final Pattern ANSI_OTHER = Pattern.compile("\\u001B(?:[()*+][0-9A-Za-z]|[@-Z\\\\-_])");
    // 3 or more consecutive newlines -> 2 newlines
    private static final Pattern EXCESS_BLANK_LINES = Pattern.compile("\\n{3,}");

    private McpOutputSanitizer() {}

    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) return raw;
        var text = raw;
        if (text.indexOf('\u001B') >= 0) {
            text = ANSI_OSC.matcher(text).replaceAll("");
            text = ANSI_CSI.matcher(text).replaceAll("");
            text = ANSI_OTHER.matcher(text).replaceAll("");
        }
        if (text.indexOf('\r') >= 0) {
            text = collapseCarriageReturns(text);
        }
        if (text.contains("\n\n\n")) {
            text = EXCESS_BLANK_LINES.matcher(text).replaceAll("\n\n");
        }
        return text;
    }

    private static String collapseCarriageReturns(String input) {
        // Normalize CRLF -> LF first so Windows line endings are never mistaken
        // for progress-bar overwrite frames.
        var normalized = input.replace("\r\n", "\n");
        if (normalized.indexOf('\r') < 0) return normalized;
        var out = new StringBuilder(normalized.length());
        int start = 0;
        int len = normalized.length();
        while (start <= len) {
            int nl = normalized.indexOf('\n', start);
            int lineEnd = nl < 0 ? len : nl;
            var line = normalized.substring(start, lineEnd);
            if (line.indexOf('\r') >= 0) {
                var segments = line.split("\r", -1);
                String chosen = "";
                for (int i = segments.length - 1; i >= 0; i--) {
                    if (!segments[i].isEmpty()) {
                        chosen = segments[i];
                        break;
                    }
                }
                out.append(chosen);
            } else {
                out.append(line);
            }
            if (nl < 0) break;
            out.append('\n');
            start = nl + 1;
        }
        return out.toString();
    }
}
