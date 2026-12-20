package com.smartbuilder.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class ApiKeyVaultTest {

    @Test
    void aesGcmRoundTripsAndUsesFreshRandomIvs(@TempDir Path tempDir) {
        Path keyFile = tempDir.resolve("keystore.key");
        String secret = "sk-test-secret-value-12345";

        String enc1 = ApiKeyVault.encryptWithKeyFile(secret, keyFile);
        String enc2 = ApiKeyVault.encryptWithKeyFile(secret, keyFile);

        assertTrue(enc1.startsWith(ApiKeyVault.AES_PREFIX));
        assertTrue(ApiKeyVault.isEncrypted(enc1));
        assertNotEquals(enc1, enc2, "Each encryption must use a fresh random IV");
        assertFalse(enc1.contains(secret));
        assertTrue(Files.isRegularFile(keyFile));

        assertEquals(secret, ApiKeyVault.decryptWithKeyFile(enc1, keyFile));
        assertEquals(secret, ApiKeyVault.decryptWithKeyFile(enc2, keyFile));
    }

    @Test
    void tamperedCiphertextAndMissingKeyReturnEmpty(@TempDir Path tempDir) {
        Path keyFile = tempDir.resolve("keystore.key");
        String enc = ApiKeyVault.encryptWithKeyFile("sk-secret", keyFile);

        byte[] raw = Base64.getDecoder().decode(enc.substring(ApiKeyVault.AES_PREFIX.length()));
        raw[raw.length - 1] ^= 0x01;
        String tampered = ApiKeyVault.AES_PREFIX + Base64.getEncoder().encodeToString(raw);

        assertEquals("", ApiKeyVault.decryptWithKeyFile(tampered, keyFile));
        assertEquals("", ApiKeyVault.decryptWithKeyFile(enc, tempDir.resolve("missing.key")));
    }

    @Test
    void encryptIsIdempotentAndLegacyPlaintextStillDecrypts() {
        assertEquals("", ApiKeyVault.encrypt(""));
        assertEquals("", ApiKeyVault.encrypt("   "));
        assertEquals("", ApiKeyVault.decrypt(""));

        String legacy = "sk-legacy-plaintext";
        assertFalse(ApiKeyVault.isEncrypted(legacy));
        assertEquals(legacy, ApiKeyVault.decrypt(legacy));

        String fakeEnc = ApiKeyVault.AES_PREFIX + "AAAA";
        assertEquals(fakeEnc, ApiKeyVault.encrypt(fakeEnc));

        String roundTrip = ApiKeyVault.encrypt("sk-live-vault-roundtrip");
        assertTrue(ApiKeyVault.isEncrypted(roundTrip));
        assertEquals("sk-live-vault-roundtrip", ApiKeyVault.decrypt(roundTrip));
    }

    @Test
    void windowsDpapiRoundTripsWhenAvailable() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            return;
        }
        byte[] sample = "sk-dpapi-check".getBytes(StandardCharsets.UTF_8);
        byte[] protectedBytes = ApiKeyVault.tryDpapiProtect(sample);
        if (protectedBytes == null) {
            // JNA Crypt32Util absent on this classpath; AES-GCM fallback covers it.
            return;
        }
        byte[] unprotected = ApiKeyVault.tryDpapiUnprotect(protectedBytes);
        assertNotNull(unprotected);
        assertArrayEquals(sample, unprotected);
    }
}
