package com.minicloud.api.auth;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * The server's own secrets: the key that signs JWTs and the master key that encrypts
 * IAM access-key secrets at rest.
 *
 * <p>Each secret comes from configuration when one is given (for example the
 * {@code MINICLOUD_JWT_SECRET} environment variable). Otherwise a random 256-bit key is
 * generated on first start and kept in the secrets directory, readable only by the
 * server's user, so tokens and stored access keys survive restarts. Nothing secret is
 * ever written to the log.
 */
@Slf4j
@Component
public class ServerSecrets {

    static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] jwtKey;
    private final byte[] masterKey;
    private final Path directory;

    public ServerSecrets(@Value("${minicloud.secrets.dir:./minicloud-data/secrets}") String directory,
                         @Value("${minicloud.jwt.secret:}") String configuredJwtSecret,
                         @Value("${minicloud.master-key:}") String configuredMasterKey) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
        this.jwtKey = configuredJwtSecret.isBlank()
                ? loadOrCreate("jwt.key")
                : requireLength(configuredJwtSecret.getBytes(StandardCharsets.UTF_8), "minicloud.jwt.secret");
        this.masterKey = configuredMasterKey.isBlank()
                ? loadOrCreate("master.key")
                : requireLength(decodeBase64(configuredMasterKey), "minicloud.master-key");
    }

    /** HMAC key for signing and verifying JWTs (at least 256 bits). */
    public byte[] jwtKey() {
        return jwtKey.clone();
    }

    /** AES-256 key for encrypting secrets stored in the database. */
    public byte[] masterKey() {
        return masterKey.clone();
    }

    public Path directory() {
        return directory;
    }

    /** A random password of URL-safe characters, for first-boot credentials. */
    public static String randomPassword(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * Writes a file that only the server's user can read, unless it already exists.
     * Returns false when the file was already there.
     */
    public boolean writePrivateFileIfAbsent(String name, String content) {
        Path file = directory.resolve(name);
        try {
            Files.createDirectories(directory);
            Files.writeString(file, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            restrictToOwner(file);
            return true;
        } catch (FileAlreadyExistsException e) {
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }

    /** Writes (or replaces) a file that only the server's user can read, and returns its path. */
    public Path writePrivateFile(String name, String content) {
        try {
            Files.deleteIfExists(directory.resolve(name));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not replace " + directory.resolve(name), e);
        }
        writePrivateFileIfAbsent(name, content);
        return directory.resolve(name);
    }

    private byte[] loadOrCreate(String name) {
        Path file = directory.resolve(name);
        try {
            if (Files.exists(file)) {
                return requireLength(decodeBase64(Files.readString(file, StandardCharsets.US_ASCII).strip()), file.toString());
            }
            byte[] key = new byte[KEY_BYTES];
            RANDOM.nextBytes(key);
            if (writePrivateFileIfAbsent(name, Base64.getEncoder().encodeToString(key))) {
                log.info("Generated a new server secret: {}", file);
                return key;
            }
            // Another process created it first; use theirs.
            return requireLength(decodeBase64(Files.readString(file, StandardCharsets.US_ASCII).strip()), file.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read or create the server secret " + file, e);
        }
    }

    private static void restrictToOwner(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Windows: no POSIX permissions; fall back to the basic owner-only flags.
            var f = file.toFile();
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        }
    }

    private static byte[] decodeBase64(String value) {
        try {
            return Base64.getDecoder().decode(value.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("A configured MiniCloud key is not valid Base64", e);
        }
    }

    private static byte[] requireLength(byte[] key, String source) {
        if (key.length < KEY_BYTES) {
            throw new IllegalStateException(source + " must be at least " + KEY_BYTES + " bytes (256 bits); got " + key.length);
        }
        return key;
    }
}
