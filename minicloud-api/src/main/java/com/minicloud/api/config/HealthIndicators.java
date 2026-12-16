package com.minicloud.api.config;

import com.minicloud.api.docker.DockerClient;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;

/**
 * Custom health indicators for Actuator /actuator/health endpoint.
 * Reports on database, storage directory, and Docker daemon status.
 */
@Component("storageHealth")
class StorageHealthIndicator implements HealthIndicator {

    @Override
    public Health health() {
        Path storagePath = Path.of("minicloud-data/storage");
        if (Files.exists(storagePath) && Files.isWritable(storagePath)) {
            try {
                long usableSpace = Files.getFileStore(storagePath).getUsableSpace();
                return Health.up()
                        .withDetail("path", storagePath.toAbsolutePath().toString())
                        .withDetail("usableSpaceMB", usableSpace / (1024 * 1024))
                        .build();
            } catch (IOException e) {
                return Health.down().withException(e).build();
            }
        }
        return Health.down().withDetail("path", storagePath.toString()).withDetail("reason", "not writable").build();
    }
}

@Component("dockerHealth")
class DockerHealthIndicator implements HealthIndicator {

    private final DockerClient docker;

    DockerHealthIndicator(DockerClient docker) {
        this.docker = docker;
    }

    /** UP either way: without Docker, instances and functions run as local processes instead. */
    @Override
    public Health health() {
        return docker.serverVersion()
                .map(version -> Health.up()
                        .withDetail("status", "Docker daemon is running")
                        .withDetail("serverVersion", version)
                        .withDetail("binary", docker.binary())
                        .build())
                .orElseGet(() -> Health.up()
                        .withDetail("status", "INACTIVE")
                        .withDetail("binary", docker.binary())
                        .withDetail("warning", "Docker daemon not responding; local processes are used instead")
                        .build());
    }
}
