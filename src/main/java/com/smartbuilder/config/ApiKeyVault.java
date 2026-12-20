package com.smartbuilder.config;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

/**
 * Encrypts API keys stored in the local client configuration.
 *
 * <p>Format prefixes:
 * <ul>
 *   <li>{@code dpapi:v1:<base64>} — Windows DPAPI (via JNA {@code Crypt32Util} reflection), bound to the current OS user.</li>
 *   <li>{@code enc:v1:<base64>} — AES-256-GCM using a per-user random key stored outside {@code .minecraft/config/}
 *       at {@code ~/.smartbuilder/keystore.key} with POSIX {@code 0600} permissions when supported.</li>
 *   <li>Unprefixed legacy plaintext values are accepted on read so {@link SmartBuilderConfig} can migrate them in place.</li>
 * </ul>
 */
public final class ApiKeyVault {
    private static final Logger LOGGER = LogUtils.getLogger();
    static final String DPAPI_PREFIX = "dpapi:v1:";
    static final String AES_PREFIX = "enc:v1:";
    private static final byte[] AAD = "smartbuilder:apikey:v1".getBytes(StandardCharsets.UTF_8);
    private static final int KEY_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiKeyVault() {}

    public static boolean isEncrypted(@Nullable String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        return trimmed.startsWith(DPAPI_PREFIX) || trimmed.startsWith(AES_PREFIX);
    }

    public static String encrypt(@Nullable String plaintext) {
        if (plaintext == null) return "";
        String trimmed = plaintext.trim();
        if (trimmed.isEmpty()) return "";
        if (isEncrypted(trimmed)) return trimmed;

        if (isWindows()) {
            byte[] protectedBytes = tryDpapiProtect(trimmed.getBytes(StandardCharsets.UTF_8));
            if (protectedBytes != null) {
                return DPAPI_PREFIX + Base64.getEncoder().encodeToString(protectedBytes);
            }
        }
        return encryptWithKeyFile(trimmed, defaultKeyPath());
    }

    public static String decrypt(@Nullable String stored) {
        if (stored == null) return "";
        String trimmed = stored.trim();
        if (trimmed.isEmpty()) return "";

        if (trimmed.startsWith(DPAPI_PREFIX)) {
            byte[] decoded = decodeBase64(trimmed.substring(DPAPI_PREFIX.length()));
            if (decoded == null) {
                LOGGER.warn("Stored SmartBuilder API key has invalid DPAPI encoding; ignoring.");
                return "";
            }
            byte[] plain = tryDpapiUnprotect(decoded);
            if (plain == null) {
                LOGGER.warn("Failed to decrypt SmartBuilder API key with Windows DPAPI; ignoring.");
                return "";
            }
            return new String(plain, StandardCharsets.UTF_8).trim();
        }
        if (trimmed.startsWith(AES_PREFIX)) {
            return decryptWithKeyFile(trimmed, defaultKeyPath());
        }
        // Legacy plaintext configuration value
        return trimmed;
    }

    static Path defaultKeyPath() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".smartbuilder", "keystore.key");
    }

    static String encryptWithKeyFile(String plaintext, Path keyPath) {
        try {
            byte[] keyBytes = loadOrCreateKey(keyPath);
            byte[] iv = new byte[GCM_IV_BYTES];
            RANDOM.nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(AAD);
            byte[] cipherText = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            byte[] combined = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherText, 0, combined, iv.length, cipherText.length);
            return AES_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt SmartBuilder API key locally", ex);
        }
    }

    static String decryptWithKeyFile(String stored, Path keyPath) {
        if (!stored.startsWith(AES_PREFIX)) return stored.trim();
        if (!Files.isRegularFile(keyPath)) {
            LOGGER.warn("SmartBuilder local keystore file is missing; cannot decrypt stored API key.");
            return "";
        }
        try {
            byte[] keyBytes = Files.readAllBytes(keyPath);
            if (keyBytes.length != KEY_BYTES) {
                LOGGER.warn("SmartBuilder local keystore file has invalid length; cannot decrypt stored API key.");
                return "";
            }
            byte[] combined = decodeBase64(stored.substring(AES_PREFIX.length()));
            if (combined == null || combined.length <= GCM_IV_BYTES) {
                LOGGER.warn("Stored SmartBuilder API key payload is malformed; ignoring.");
                return "";
            }
            byte[] iv = new byte[GCM_IV_BYTES];
            byte[] cipherText = new byte[combined.length - GCM_IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
            System.arraycopy(combined, GCM_IV_BYTES, cipherText, 0, cipherText.length);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(AAD);
            byte[] plain = cipher.doFinal(cipherText);
            return new String(plain, StandardCharsets.UTF_8).trim();
        } catch (Exception ex) {
            LOGGER.warn("Failed to decrypt SmartBuilder API key with local keystore; ignoring.");
            return "";
        }
    }

    private static byte[] loadOrCreateKey(Path keyPath) throws IOException {
        if (Files.isRegularFile(keyPath)) {
            byte[] existing = Files.readAllBytes(keyPath);
            if (existing.length == KEY_BYTES) {
                return existing;
            }
        }
        Path parent = keyPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            setPosixPermissionsQuietly(parent, "rwx------");
        }
        byte[] keyBytes = new byte[KEY_BYTES];
        RANDOM.nextBytes(keyBytes);
        Path tmp = Files.createTempFile(parent != null ? parent : Path.of("."), "keystore-", ".tmp");
        try {
            setPosixPermissionsQuietly(tmp, "rw-------");
            Files.write(tmp, keyBytes);
            try {
                Files.move(tmp, keyPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, keyPath, StandardCopyOption.REPLACE_EXISTING);
            }
            setPosixPermissionsQuietly(keyPath, "rw-------");
        } finally {
            Files.deleteIfExists(tmp);
        }
        return keyBytes;
    }

    private static void setPosixPermissionsQuietly(Path path, String perms) {
        try {
            PosixFileAttributeView view = Files.getFileAttributeView(path, PosixFileAttributeView.class);
            if (view != null) {
                view.setPermissions(PosixFilePermissions.fromString(perms));
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    @Nullable
    static byte[] tryDpapiProtect(byte[] plaintext) {
        return invokeCrypt32("cryptProtectData", plaintext);
    }

    @Nullable
    static byte[] tryDpapiUnprotect(byte[] protectedBytes) {
        return invokeCrypt32("cryptUnprotectData", protectedBytes);
    }

    @Nullable
    private static byte[] invokeCrypt32(String methodName, byte[] input) {
        try {
            Class<?> util = Class.forName("com.sun.jna.platform.win32.Crypt32Util");
            Method method = util.getMethod(methodName, byte[].class);
            Object result = method.invoke(null, (Object) input);
            return result instanceof byte[] bytes ? bytes : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static byte[] decodeBase64(String encoded) {
        try {
            return Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
