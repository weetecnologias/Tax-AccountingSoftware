package com.taxpilot.common.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import com.taxpilot.config.TaxpilotProperties;

/**
 * AES-256-GCM encryption for sensitive fields and stored files.
 * Format: [1 byte key version][12 byte IV][ciphertext + 16 byte tag].
 */
@Component
public class FieldEncryptor {

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    private final java.util.Map<Integer, SecretKey> keys = new java.util.TreeMap<>();
    private final int current;
    private final SecureRandom random = new SecureRandom();

    public FieldEncryptor(TaxpilotProperties props) {
        this.current = props.crypto().encryptionKeyVersion() == null ? 1 : props.crypto().encryptionKeyVersion();
        if (current < 1 || current > 127) throw new IllegalStateException("The encryption key version must be between 1 and 127");
        String old = props.crypto().encryptionOldKeys();
        if (old != null) for (String entry : old.split(",")) {
            if (entry.isBlank()) continue;
            int colon = entry.indexOf(':');
            if (colon < 1) throw new IllegalStateException("Old encryption keys are written as version:key, separated by commas");
            keys.put(Integer.parseInt(entry.substring(0, colon).trim()), new SecretKeySpec(decodeKey(entry.substring(colon + 1), "old encryption"), "AES"));
        }
        if (keys.put(current, new SecretKeySpec(decodeKey(props.crypto().encryptionKey(), "encryption"), "AES")) != null) {
            throw new IllegalStateException("The current encryption key version is also listed as an old key");
        }
    }

    public int currentVersion() {
        return current;
    }

    public java.util.List<Integer> versions() {
        return java.util.List.copyOf(keys.keySet());
    }

    public boolean isCurrent(byte[] payload) {
        return payload[0] == current;
    }

    public byte[] encrypt(byte[] plaintext) {
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(current), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plaintext);
            return ByteBuffer.allocate(1 + IV_LENGTH + ct.length).put((byte) current).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Encryption failed", e);
        }
    }

    public byte[] decrypt(byte[] payload) {
        if (payload == null || payload.length < 1 + IV_LENGTH + 16 || !keys.containsKey((int) payload[0])) {
            throw new IllegalStateException("Unrecognised ciphertext");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, keys.get((int) payload[0]), new GCMParameterSpec(TAG_BITS, payload, 1, IV_LENGTH));
            return cipher.doFinal(payload, 1 + IV_LENGTH, payload.length - 1 - IV_LENGTH);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Decryption failed", e);
        }
    }

    public byte[] encryptString(String value) {
        return encrypt(value.getBytes(StandardCharsets.UTF_8));
    }

    public String decryptString(byte[] payload) {
        return new String(decrypt(payload), StandardCharsets.UTF_8);
    }

    static byte[] decodeKey(String base64, String name) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalStateException("Missing " + name + " key (taxpilot.crypto)");
        }
        byte[] bytes = Base64.getDecoder().decode(base64.trim());
        if (bytes.length != 32) {
            throw new IllegalStateException("The " + name + " key must be 32 bytes (base64-encoded)");
        }
        return bytes;
    }
}
