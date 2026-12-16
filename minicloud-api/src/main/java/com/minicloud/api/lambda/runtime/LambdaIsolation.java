package com.minicloud.api.lambda.runtime;

import com.minicloud.api.docker.DockerClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Decides whether Lambda functions run in containers or as host processes, from
 * {@code minicloud.lambda.isolation}: {@code DOCKER} always uses containers, {@code PROCESS}
 * never does, and {@code AUTO} (the default) uses them whenever the Docker daemon answers.
 */
@Component
public class LambdaIsolation {

    public static final String CONTAINER = "CONTAINER";
    public static final String PROCESS = "PROCESS";

    private final DockerClient docker;
    private final String mode;

    public LambdaIsolation(DockerClient docker, @Value("${minicloud.lambda.isolation:AUTO}") String mode) {
        this.docker = docker;
        this.mode = mode == null ? "AUTO" : mode.trim().toUpperCase(Locale.ROOT);
    }

    public boolean useContainers() {
        return switch (mode) {
            case "DOCKER", "CONTAINER" -> true;
            case "PROCESS", "LOCAL" -> false;
            default -> docker.isAvailable();
        };
    }

    public String mode() {
        return mode;
    }

    public DockerClient docker() {
        return docker;
    }
}
