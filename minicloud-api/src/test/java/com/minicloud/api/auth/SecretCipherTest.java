package com.minicloud.api.auth;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SecretCipherTest {

    private static byte[] key(int fill) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) fill);
        return key;
    }

    @Test
    void roundTripsAndNeverRepeatsCiphertext() {
        SecretCipher cipher = new SecretCipher(key(7));
        String first = cipher.encrypt("my-secret-access-key");
        String second = cipher.encrypt("my-secret-access-key");

        assertNotEquals(first, second, "a fresh IV per encryption");
        assertFalse(first.contains("my-secret"));
        assertEquals("my-secret-access-key", cipher.decrypt(first));
        assertEquals("my-secret-access-key", cipher.decrypt(second));
    }

    @Test
    void theWrongKeyCannotDecrypt() {
        String encrypted = new SecretCipher(key(7)).encrypt("my-secret-access-key");
        assertThrows(IllegalArgumentException.class, () -> new SecretCipher(key(8)).decrypt(encrypted));
    }

    @Test
    void tamperingIsDetected() {
        byte[] raw = Base64.getDecoder().decode(new SecretCipher(key(7)).encrypt("my-secret-access-key"));
        raw[raw.length - 1] ^= 1;
        String tampered = Base64.getEncoder().encodeToString(raw);
        assertThrows(IllegalArgumentException.class, () -> new SecretCipher(key(7)).decrypt(tampered));
    }
}
