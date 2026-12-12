package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class McpOutputSanitizerTest {
    @Test
    void stripsAnsiCsiOscAndCharsetEscapesWhilePreservingPlainText() {
        var raw = "\u001B]0;Build Terminal\u0007"
                + "\u001B[1;32mPASS\u001B[0m \u001B[36mtests/auth\u001B[0m\n"
                + "\u001B]8;;https://example.com\u001B\\report\u001B]8;;\u001B\\\u001B(B done\n";
        assertEquals("PASS tests/auth\nreport done\n", McpOutputSanitizer.sanitize(raw));
    }

    @Test
    void collapsesCarriageReturnProgressBarsWithoutBreakingWindowsLineEndings() {
        var progress = "Downloading 10%\rDownloading 50%\rDownloading 100%\r\nDone\r\n";
        assertEquals("Downloading 100%\nDone\n", McpOutputSanitizer.sanitize(progress));

        var trailingCr = "frame-1\rframe-2\rframe-3\r";
        assertEquals("frame-3", McpOutputSanitizer.sanitize(trailingCr));

        var windowsLines = "first line\r\nsecond line\r\n";
        assertEquals("first line\nsecond line\n", McpOutputSanitizer.sanitize(windowsLines));
    }

    @Test
    void compressesExcessBlankLinesAndPreservesUnicodeAndReplacementChar() {
        assertEquals("中文\n\n😀\n\ufffd", McpOutputSanitizer.sanitize("中文\n\n\n\n\n😀\n\ufffd"));
        assertEquals("clean text\n", McpOutputSanitizer.sanitize("clean text\n"));
        assertEquals("", McpOutputSanitizer.sanitize(""));
        assertNull(McpOutputSanitizer.sanitize(null));
    }
}
