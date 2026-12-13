package com.prodigalgal.remotecontrolmcp.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.prodigalgal.remotecontrolmcp.protocol.OutputResponse;
import com.prodigalgal.remotecontrolmcp.protocol.ArtifactResponse;
import com.prodigalgal.remotecontrolmcp.protocol.PollRequest;
import com.prodigalgal.remotecontrolmcp.protocol.PollResponse;
import com.prodigalgal.remotecontrolmcp.protocol.RegisterResponse;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import com.prodigalgal.remotecontrolmcp.protocol.TaskKind;
import com.prodigalgal.remotecontrolmcp.protocol.TaskProgressUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.TaskUpdateRequest;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShellSessionManagerTest {
    private static final boolean IS_WIN = System.getProperty("os.name", "").toLowerCase().contains("win");

    @Test
    void persistsWorkingDirectoryAndEnvironmentWithoutResidentProcesses(@TempDir Path tempDir) throws Exception {
        var work = tempDir.resolve("workspace");
        var sub = work.resolve("nested");
        Files.createDirectories(sub);
        var state = tempDir.resolve("state");
        Files.createDirectories(state);

        var config = new AgentConfig(URI.create("http://127.0.0.1:8080"), "", "sess-agent", "sess-host",
                work.toString(), List.of("command"), false, state, Duration.ofSeconds(1), 2);
        var identity = new AgentIdentity("machine_sess", "token_sess");

        // Step 1: change directory + export variable inside session "alpha"
        var step1Cmd = IS_WIN
                ? "cd nested && set RCM_CUSTOM_FLAG=hello_session"
                : "cd nested && export RCM_CUSTOM_FLAG=hello_session";
        var transport1 = new CaptureTransport();
        new CommandRunner(config, identity, new TaskCommand(
                "task_s1", TaskKind.COMMAND, "command", step1Cmd, work.toString(),
                Map.of(ShellSessionManager.ENV_SESSION_KEY, "p1:alpha"), 15, null, Instant.now()), transport1).run();
        assertEquals("completed", transport1.lastStatus);
        assertTrue(transport1.sawPidProgress);

        // Step 2: verify cwd + variable persisted in session "alpha"
        var step2Cmd = IS_WIN
                ? "echo %CD%|%RCM_CUSTOM_FLAG%"
                : "printf '%s|%s\\n' \"$(pwd)\" \"$RCM_CUSTOM_FLAG\"";
        var transport2 = new CaptureTransport();
        new CommandRunner(config, identity, new TaskCommand(
                "task_s2", TaskKind.COMMAND, "command", step2Cmd, work.toString(),
                Map.of(ShellSessionManager.ENV_SESSION_KEY, "p1:alpha",
                        ShellSessionManager.ENV_SESSION_CLOSE, "true"), 15, null, Instant.now()), transport2).run();
        assertEquals("completed", transport2.lastStatus);
        var out2 = transport2.outputText().trim();
        assertTrue(out2.contains("nested"), "expected persisted cwd in output: " + out2);
        assertTrue(out2.endsWith("|hello_session"), "expected persisted env in output: " + out2);

        // Step 3: after close_session=true, session resets cleanly to base cwd
        var transport3 = new CaptureTransport();
        new CommandRunner(config, identity, new TaskCommand(
                "task_s3", TaskKind.COMMAND, "command", step2Cmd, work.toString(),
                Map.of(ShellSessionManager.ENV_SESSION_KEY, "p1:alpha"), 15, null, Instant.now()), transport3).run();
        assertEquals("completed", transport3.lastStatus);
        var out3 = transport3.outputText().trim();
        assertFalse(out3.contains("hello_session"), "closed session must not retain old env: " + out3);
    }

    private static final class CaptureTransport implements AgentTransport {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final List<String> statuses = new CopyOnWriteArrayList<>();
        private volatile String lastStatus = "";
        private volatile boolean sawPidProgress;

        @Override public RegisterResponse register(AgentConfig config) { throw new UnsupportedOperationException(); }
        @Override public PollResponse poll(String machineId, String token, PollRequest request) { return PollResponse.empty(); }

        @Override
        public void updateState(String machineId, String token, String taskId, int attempt, TaskUpdateRequest request) {
            statuses.add(request.status());
            lastStatus = request.status();
        }

        @Override
        public void updateProgress(String machineId, String token, String taskId, int attempt, TaskProgressUpdate progress) {
            if ("pid".equals(progress.unit()) && progress.current() != null && progress.current() > 0) {
                sawPidProgress = true;
            }
        }

        @Override
        public synchronized OutputResponse appendOutput(String machineId, String token, String taskId, int attempt, long offset, byte[] data) {
            out.write(data, 0, data.length);
            return new OutputResponse(out.size(), false);
        }

        @Override
        public ArtifactResponse appendArtifact(String machineId, String token, String taskId, int attempt, String mimeType, String sha256, byte[] data) {
            throw new UnsupportedOperationException();
        }

        @Override public TransferResume queryTransferResume(String machineId, String token, String transferId, int attempt) { throw new UnsupportedOperationException(); }
        @Override public com.prodigalgal.remotecontrolmcp.protocol.FileTransferResponse uploadTransfer(String machineId, String token, String transferId, Path source, String fileName, String mimeType, long expectedBytes, String expectedSha256, int attempt) { throw new UnsupportedOperationException(); }

        synchronized String outputText() {
            return out.toString(StandardCharsets.UTF_8);
        }
    }
}
