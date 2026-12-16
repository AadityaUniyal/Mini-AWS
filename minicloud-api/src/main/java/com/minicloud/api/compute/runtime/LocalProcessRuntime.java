package com.minicloud.api.compute.runtime;

import com.minicloud.api.compute.CommandSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class LocalProcessRuntime implements ComputeRuntime {

    private final Map<UUID, Process> runningProcesses = new ConcurrentHashMap<>();

    @Override
    public String getRuntimeType() {
        return "LOCAL";
    }

    @Override
    public RuntimeHandle launch(LaunchSpec spec) {
        String sanitized = CommandSanitizer.sanitize(spec.getCommand() != null && !spec.getCommand().isBlank() ? spec.getCommand() : "sleep 3600");
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");

        ProcessBuilder pb;
        if (isWindows) {
            pb = new ProcessBuilder("cmd.exe", "/c", sanitized);
        } else {
            pb = new ProcessBuilder("sh", "-c", sanitized);
        }

        try {
            Process process = pb.start();
            runningProcesses.put(spec.getInstanceId(), process);
            long pid = process.pid();

            return RuntimeHandle.builder()
                    .instanceId(spec.getInstanceId())
                    .pid(pid)
                    .hostPort(spec.getPort())             // a local process listens on the host itself
                    .runtimeType("LOCAL")
                    .active(true)
                    .build();
        } catch (Exception e) {
            log.error("Failed to launch local process for instance {}: {}", spec.getInstanceId(), e.getMessage());
            throw new RuntimeException("Local process launch failed: " + e.getMessage(), e);
        }
    }

    @Override
    public RuntimeStatus status(RuntimeHandle handle) {
        Process p = runningProcesses.get(handle.getInstanceId());
        if (p != null && p.isAlive()) {
            return RuntimeStatus.builder()
                    .running(true)
                    .pid(p.pid())
                    .statusMessage("RUNNING")
                    .build();
        }
        Integer exit = p != null ? p.exitValue() : null;
        return RuntimeStatus.builder().running(false).exitCode(exit)
                .statusMessage(p == null ? "NO_PROCESS" : "EXITED").build();
    }

    @Override
    public void stop(RuntimeHandle handle) {
        Process p = runningProcesses.remove(handle.getInstanceId());
        if (p != null && p.isAlive()) {
            // The command runs under a shell; stop what the shell started too, or it lives on orphaned.
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
        }
    }

    @Override
    public void terminate(RuntimeHandle handle) {
        Process p = runningProcesses.remove(handle.getInstanceId());
        if (p != null && p.isAlive()) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }

    /**
     * Kills the process tree without forgetting the process, so the health check finds it
     * exited with a failure status, as it would after a real crash.
     */
    @Override
    public void kill(RuntimeHandle handle) {
        if (handle.getPid() == null) {
            return;
        }
        ProcessHandle.of(handle.getPid()).ifPresent(process -> {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            try {
                process.onExit().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("Process {} of instance {} did not exit within 5 seconds", handle.getPid(), handle.getInstanceId());
            }
        });
    }

    @Override
    public CommandResult exec(RuntimeHandle handle, CommandSpec command) {
        long start = System.currentTimeMillis();
        String sanitized = CommandSanitizer.sanitize(command.getCommand());
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");

        ProcessBuilder pb;
        if (isWindows) {
            pb = new ProcessBuilder("cmd.exe", "/c", sanitized);
        } else {
            pb = new ProcessBuilder("sh", "-c", sanitized);
        }

        try {
            Process process = pb.start();
            process.getOutputStream().close();
            // Read both pipes while the command runs: a command that writes more than the pipe
            // buffer would otherwise block forever and be reported as a timeout.
            int limit = command.getMaxOutputBytes() > 0 ? command.getMaxOutputBytes() : CappedReader.MAX_OUTPUT_BYTES;
            CappedReader out = CappedReader.start(process.getInputStream(), "exec-stdout-" + process.pid(), limit);
            CappedReader err = CappedReader.start(process.getErrorStream(), "exec-stderr-" + process.pid(), limit);
            boolean finished = process.waitFor(command.getTimeoutSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                return CommandResult.builder()
                        .timedOut(true)
                        .exitCode(124)
                        .stdout(out.text(2_000))
                        .stderr("Command timed out after " + command.getTimeoutSeconds() + " seconds")
                        .durationMs(System.currentTimeMillis() - start)
                        .build();
            }

            return CommandResult.builder()
                    .exitCode(process.exitValue())
                    .stdout(out.text(10_000))
                    .stderr(err.text(10_000))
                    .durationMs(System.currentTimeMillis() - start)
                    .build();
        } catch (Exception e) {
            log.warn("Command execution failed: {}", e.getMessage());
            return CommandResult.builder()
                    .exitCode(1)
                    .stdout("")
                    .stderr(e.getMessage() != null ? e.getMessage() : "Execution failed")
                    .durationMs(System.currentTimeMillis() - start)
                    .build();
        }
    }

    /** Drains a process stream on its own thread, keeping at most {@code limit} bytes of it. */
    static final class CappedReader {
        static final int MAX_OUTPUT_BYTES = 1024 * 1024;

        private final java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream();
        private final Thread thread;
        private final int limit;
        private volatile boolean truncated;

        private CappedReader(java.io.InputStream in, String name, int limit) {
            this.limit = Math.min(limit, MAX_OUTPUT_BYTES);
            thread = new Thread(() -> drain(in), name);
            thread.setDaemon(true);
        }

        static CappedReader start(java.io.InputStream in, String name, int limit) {
            CappedReader reader = new CappedReader(in, name, limit);
            reader.thread.start();
            return reader;
        }

        private void drain(java.io.InputStream in) {
            byte[] buffer = new byte[8192];
            try (in) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    synchronized (kept) {
                        int room = limit - kept.size();
                        if (room > 0) {
                            kept.write(buffer, 0, Math.min(room, n));
                        }
                        if (n > room) {
                            truncated = true;   // keep reading so the process never blocks on a full pipe
                        }
                    }
                }
            } catch (java.io.IOException ignored) {
                // the process was killed or closed its end
            }
        }

        /** What was read, after waiting up to {@code waitMs} for the stream to end. */
        String text(long waitMs) throws InterruptedException {
            thread.join(waitMs);
            synchronized (kept) {
                String text = kept.toString(StandardCharsets.UTF_8);
                return truncated ? text + "\n[output truncated after " + limit + " bytes]" : text;
            }
        }
    }
}
