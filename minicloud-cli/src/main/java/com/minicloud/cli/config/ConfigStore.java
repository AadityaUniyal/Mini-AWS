package com.minicloud.cli.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.minicloud.cli.CliException;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

/**
 * Reads and writes {@code ~/.minicloud/config.json}.
 *
 * Environment variables override the file for a single run without changing it:
 * {@code MINICLOUD_ENDPOINT} and {@code MINICLOUD_TOKEN}.
 */
public class ConfigStore {

    public static final String ENV_ENDPOINT = "MINICLOUD_ENDPOINT";
    public static final String ENV_TOKEN = "MINICLOUD_TOKEN";

    private final Path file;
    private final Map<String, String> environment;
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            // Tolerate files written by older CLI versions with extra fields.
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public ConfigStore(Path directory, Map<String, String> environment) {
        this.file = directory.resolve("config.json");
        this.environment = Map.copyOf(environment);
    }

    /** The store in the user's home directory, honouring the real environment. */
    public static ConfigStore inUserHome() {
        String home = System.getProperty("minicloud.cli.home");
        Path directory = home != null ? Path.of(home) : Path.of(System.getProperty("user.home"), ".minicloud");
        return new ConfigStore(directory, System.getenv());
    }

    public Path file() {
        return file;
    }

    /** What is saved on disk, ignoring environment overrides. Use this before {@link #save}. */
    public CliConfig loadStored() {
        if (!Files.exists(file)) {
            return CliConfig.defaults();
        }
        try {
            return mapper.readValue(file.toFile(), CliConfig.class);
        } catch (IOException e) {
            throw new CliException("Could not read " + file + ": " + e.getMessage()
                    + ". Fix or delete the file and try again.");
        }
    }

    /** The settings to use for this run: the saved file with environment overrides applied. */
    public CliConfig effective() {
        CliConfig stored = loadStored();
        String endpoint = environment.getOrDefault(ENV_ENDPOINT, stored.endpoint());
        String token = environment.getOrDefault(ENV_TOKEN, stored.token());
        return new CliConfig(endpoint, token, stored.username(), stored.accountId());
    }

    public CliConfig save(CliConfig config) {
        try {
            Files.createDirectories(file.getParent());
            mapper.writeValue(file.toFile(), config);
            restrictToOwner(file);
            return config;
        } catch (IOException e) {
            throw new CliException("Could not write " + file + ": " + e.getMessage());
        }
    }

    /** The file holds a bearer token, so keep it private where the file system allows it. */
    private static void restrictToOwner(Path path) throws IOException {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
    }
}
