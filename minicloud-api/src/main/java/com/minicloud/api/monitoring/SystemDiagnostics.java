package com.minicloud.api.monitoring;

import com.minicloud.api.docker.DockerClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * SystemDiagnostics — Boot diagnostics checker.
 * Detects the presence of third-party command-line utilities and compilers.
 */
@Slf4j
@Component
public class SystemDiagnostics {

    private final Map<String, Boolean> runtimeStatus = Collections.synchronizedMap(new LinkedHashMap<>());
    private final DockerClient docker;

    public SystemDiagnostics(DockerClient docker) {
        this.docker = docker;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void runDiagnostics() {
        log.info("==================================================");
        log.info("         MINICLOUD ENVIRONMENT DIAGNOSTICS        ");
        log.info("==================================================");

        runtimeStatus.put("docker", docker.isAvailable());   // finds Docker Desktop even when it is not on PATH
        checkTool("python", new String[]{"python", "--version"});
        checkTool("node", new String[]{"node", "--version"});
        checkTool("java", new String[]{"java", "-version"});
        checkTool("ruby", new String[]{"ruby", "--version"});
        checkTool("go", new String[]{"go", "version"});
        checkTool("dotnet", new String[]{"dotnet", "--version"});

        log.info("--------------------------------------------------");
        runtimeStatus.forEach((tool, available) -> {
            String status = available ? "✅ ACTIVE" : "❌ INACTIVE (Fallback Mode)";
            log.info(String.format("  %-10s : %s", tool.toUpperCase(), status));
        });
        log.info("==================================================");
    }

    private void checkTool(String key, String[] command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            // A tool that hangs must not hold up startup.
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                runtimeStatus.put(key, false);
                return;
            }
            runtimeStatus.put(key, process.exitValue() == 0);
        } catch (Exception e) {
            runtimeStatus.put(key, false);
        }
    }

    public Map<String, Boolean> getRuntimeStatus() {
        return new LinkedHashMap<>(runtimeStatus);
    }
}
