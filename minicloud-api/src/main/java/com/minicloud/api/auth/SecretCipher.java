package com.minicloud.api.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * AES-256-GCM encryption for secrets the server must be able to read back, such as IAM
 * access-key secrets (SigV4 verification needs the raw secret, so a one-way hash is not
 * enough). Output is Base64 of {@code version || 12-byte IV || ciphertext+tag}; GCM's
 * tag means a tampered value fails to decrypt instead of returning garbage.
 */
@Component
public class SecretCipher {

    private static final byte VERSION = 1;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    @Autowired
    public SecretCipher(ServerSecrets secrets) {
        this(secrets.masterKey());
    }

    SecretCipher(byte[] masterKey) {
        this.key = new SecretKeySpec(Arrays.copyOf(masterKey, ServerSecrets.KEY_BYTES), "AES");
    }

    public String encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(1 + IV_BYTES + ciphertext.length)
                    .put(VERSION).put(iv).put(ciphertext).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Encryption failed", e);
        }
    }

    public String decrypt(String encoded) {
        try {
            ByteBuffer in = ByteBuffer.wrap(Base64.getDecoder().decode(encoded));
            if (in.remaining() < 1 + IV_BYTES + TAG_BITS / 8 || in.get() != VERSION) {
                throw new IllegalArgumentException("Unknown secret format");
            }
            byte[] iv = new byte[IV_BYTES];
            in.get(iv);
            byte[] ciphertext = new byte[in.remaining()];
            in.get(ciphertext);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Secret could not be decrypted (wrong master key or tampered value)", e);
        }
    }
}
