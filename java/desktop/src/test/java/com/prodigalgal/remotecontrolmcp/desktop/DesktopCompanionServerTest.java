package com.prodigalgal.remotecontrolmcp.desktop;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.prodigalgal.remotecontrolmcp.protocol.DesktopCompanionProtocol;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DesktopCompanionServerTest {
    @Test
    void companionAcceptsAnyValidContract(@TempDir Path stateDir) throws Exception {
        var scope = stateDir.resolve("project");
        Files.createDirectories(scope);
        var request = request(scope);

        assertDoesNotThrow(() -> DesktopCompanionServer.validateRequest(request));
    }

    @Test
    void companionDoesNotImposeMachineRoot(@TempDir Path stateDir) throws Exception {
        var machineRoot = stateDir.resolve("workspace");
        var outside = stateDir.resolve("outside");
        Files.createDirectories(machineRoot);
        Files.createDirectories(outside);
        var request = request(outside);

        assertDoesNotThrow(() -> DesktopCompanionServer.validateRequest(request));
    }

    @Test
    void downscales4kScreenshotMapsImageCoordinatesAndResolvesUiTreeRefs(@TempDir Path stateDir) throws Exception {
        var server = new DesktopCompanionServer(stateDir, "a".repeat(40), 0);
        var img = new BufferedImage(3840, 2160, BufferedImage.TYPE_INT_ARGB);
        var g = img.createGraphics();
        g.setColor(new Color(42, 96, 180));
        g.fillRect(0, 0, 3840, 2160);
        g.dispose();

        var encoded = DesktopCompanionServer.scaleAndEncodeImage(img, 100, 50, 1280, "jpeg", 80);
        img.flush();
        assertEquals(1280, encoded.viewport().imageWidth());
        assertEquals(720, encoded.viewport().imageHeight());
        assertEquals(3.0, encoded.viewport().scaleX());
        assertEquals(3.0, encoded.viewport().scaleY());
        assertTrue(List.of("image/jpeg", "image/png").contains(encoded.mimeType()));

        server.recordViewport("sess-1", encoded.viewport());
        assertArrayEquals(new int[]{100 + 600, 50 + 300},
                server.mapCoordinatePair(200, 100, "image", "sess-1"));

        var boundJson = server.bindUiSnapshotRefs("sess-1",
                "{\"window_title\":\"Editor\",\"elements\":[{\"role\":\"Button\",\"name\":\"Save\",\"automation_id\":\"btnSave\",\"enabled\":true,\"x\":400,\"y\":300,\"width\":100,\"height\":40}]}");
        assertTrue(boundJson.contains("\"ref\":\"e1\""));

        var clickByRef = new DesktopCompanionProtocol.Request(
                "a".repeat(40), "click", null, List.of(), stateDir.toString(),
                null, null, null, null, null, null, null, null, null,
                Instant.now().plusSeconds(60), "sess-2", null, null, null, "e1", null, null);
        assertArrayEquals(new int[]{450, 320}, server.resolvePoint(clickByRef, "sess-2"));
    }

    private static DesktopCompanionProtocol.Request request(Path cwd) {
        return new DesktopCompanionProtocol.Request("companion-token", "screenshot", null, List.of(),
                cwd.toString(), null, null, null, null, null, null, null, null, null,
                Instant.now().plusSeconds(60), "test-session");
    }
}
