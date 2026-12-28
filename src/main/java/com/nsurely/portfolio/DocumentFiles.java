package com.nsurely.portfolio;

import com.nsurely.common.exception.NotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/**
 * Claim and policy documents on local disk under {@code nsurely.documents.dir}, one folder per claim or policy
 * reference. Stored names are always generated, never the uploader's file name.
 *
 * <p>NS-SH09A-006 / NS-SH11-004, encryption at rest: when {@code nsurely.documents.encryption.keys} names one or more
 * keys ({@code id:base64-256-bit-key}, comma separated) every file is written AES-256-GCM encrypted under the
 * {@code active-key}. The file carries the key id, so a rotated key keeps decrypting what it sealed while new files
 * use the new key, and {@link #reEncrypt()} moves every file to the active key. A file written before encryption was
 * switched on (no envelope) still reads. GCM's tag means a tampered file fails to open rather than reading wrongly.
 * Keys come from the insurer's secret store through the environment, never from source control.
 */
@Component
public class DocumentFiles {

    private static final byte[] MAGIC = "NSE1".getBytes(StandardCharsets.US_ASCII);
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final Path root;
    private final Map<String, SecretKey> keys;
    private final String activeKey;
    private final SecureRandom random = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentFiles(@Value("${nsurely.documents.dir:data/documents}") String directory,
            @Value("${nsurely.documents.encryption.keys:}") String keys,
            @Value("${nsurely.documents.encryption.active-key:}") String activeKey) {
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.keys = parseKeys(keys);
        this.activeKey = activeKey == null || activeKey.isBlank()
                ? (this.keys.isEmpty() ? null : this.keys.keySet().iterator().next()) : activeKey.trim();
        if (this.activeKey != null && !this.keys.containsKey(this.activeKey)) {
            throw new IllegalStateException("nsurely.documents.encryption.active-key '" + this.activeKey
                    + "' is not one of the configured keys.");
        }
    }

    /** Plain storage (no key configured), for tests and the local demo. */
    public DocumentFiles(String directory) {
        this(directory, "", "");
    }

    /** True when new files are encrypted at rest. */
    public boolean encrypting() {
        return activeKey != null;
    }

    /** The key id new files are sealed under, or null when encryption is off. */
    public String activeKeyId() {
        return activeKey;
    }

    /** Saves the bytes and returns their path relative to the root, to store on the document row. */
    public String write(String folder, String extension, byte[] bytes) {
        String storagePath = folder + "/" + UUID.randomUUID() + "." + extension;
        Path target = resolve(storagePath);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, seal(bytes));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the document", e);
        }
        return storagePath;
    }

    /** The stored document, decrypted, for an authorised download. */
    public Resource read(String storagePath, String what) {
        return new ByteArrayResource(bytes(storagePath, what));
    }

    /** The SHA-256 of the stored document's content, to compare with the hash recorded when it was issued. */
    String sha256Of(String storagePath, String what) {
        return DocumentCustody.sha256(bytes(storagePath, what));
    }

    /** The stored document's content (decrypted when it was written encrypted). */
    byte[] bytes(String storagePath, String what) {
        Path path = resolve(storagePath);
        if (!Files.isRegularFile(path)) {
            throw new NotFoundException("The file for " + what + " is missing from storage.");
        }
        try {
            return open(Files.readAllBytes(path), what);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the document", e);
        }
    }

    /** The key id a stored file is sealed under, or null for a plain (unencrypted) file. */
    public String keyIdOf(String storagePath) {
        try {
            byte[] raw = Files.readAllBytes(resolve(storagePath));
            return sealed(raw) ? new String(raw, MAGIC.length + 1, raw[MAGIC.length], StandardCharsets.US_ASCII) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Key rotation: rewrites every stored file that is plain or sealed under another key under the active key, each
     * through a temporary file and an atomic move. Returns how many files were rewritten.
     */
    public int reEncrypt() {
        if (activeKey == null) {
            throw new IllegalStateException("Encryption at rest is not configured (nsurely.documents.encryption.keys).");
        }
        if (!Files.isDirectory(root)) {
            return 0;
        }
        int rewritten = 0;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).filter(p -> !p.getFileName().toString().endsWith(".tmp"))
                    .toList()) {
                byte[] raw = Files.readAllBytes(path);
                String kid = sealed(raw) ? new String(raw, MAGIC.length + 1, raw[MAGIC.length], StandardCharsets.US_ASCII)
                        : null;
                if (activeKey.equals(kid)) {
                    continue;
                }
                byte[] plain = open(raw, root.relativize(path).toString());
                Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
                Files.write(tmp, seal(plain));
                Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                rewritten++;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not re-encrypt the document store", e);
        }
        return rewritten;
    }

    /** Deletes a disposed document's file (NS-SH09A-006 approved disposal); true when it is gone. */
    public boolean dispose(String storagePath) {
        try {
            Files.deleteIfExists(resolve(storagePath));
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /** Removes a file whose row was not saved; an orphan left behind is harmless. */
    void deleteQuietly(String storagePath) {
        try {
            Files.deleteIfExists(resolve(storagePath));
        } catch (IOException | IllegalArgumentException ignored) {
            // Nothing points at it.
        }
    }

    // ── envelope: MAGIC | key id length (1 byte) | key id | IV (12) | ciphertext + GCM tag ─────────────────────

    byte[] seal(byte[] plain) {
        if (activeKey == null) {
            return plain;
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            byte[] kid = activeKey.getBytes(StandardCharsets.US_ASCII);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeKey), new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(kid);
            byte[] body = cipher.doFinal(plain);
            return ByteBuffer.allocate(MAGIC.length + 1 + kid.length + IV_BYTES + body.length)
                    .put(MAGIC).put((byte) kid.length).put(kid).put(iv).put(body).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt the document", e);
        }
    }

    byte[] open(byte[] raw, String what) {
        if (!sealed(raw)) {
            return raw; // written before encryption at rest was switched on
        }
        int kidLength = raw[MAGIC.length];
        String kid = new String(raw, MAGIC.length + 1, kidLength, StandardCharsets.US_ASCII);
        SecretKey key = keys.get(kid);
        if (key == null) {
            throw new IllegalStateException("The file for " + what + " is sealed under key '" + kid
                    + "', which this installation no longer holds.");
        }
        int ivAt = MAGIC.length + 1 + kidLength;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, raw, ivAt, IV_BYTES));
            cipher.updateAAD(kid.getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(raw, ivAt + IV_BYTES, raw.length - ivAt - IV_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The file for " + what + " failed its integrity check and was not opened.",
                    e);
        }
    }

    private static boolean sealed(byte[] raw) {
        return raw.length > MAGIC.length + 1 + IV_BYTES && Arrays.equals(raw, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
                && raw[MAGIC.length] > 0 && raw.length > MAGIC.length + 1 + raw[MAGIC.length] + IV_BYTES;
    }

    static Map<String, SecretKey> parseKeys(String configured) {
        Map<String, SecretKey> out = new LinkedHashMap<>();
        if (configured == null || configured.isBlank()) {
            return out;
        }
        for (String entry : configured.split(",")) {
            String[] parts = entry.trim().split(":", 2);
            if (parts.length != 2 || !parts[0].matches("[A-Za-z0-9_-]{1,40}")) {
                throw new IllegalStateException("nsurely.documents.encryption.keys entries are id:base64-key, e.g."
                        + " k2026:<44 base64 characters>.");
            }
            byte[] key;
            try {
                key = Base64.getDecoder().decode(parts[1].trim());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Document key '" + parts[0] + "' is not valid base64.", e);
            }
            if (key.length != 32) {
                throw new IllegalStateException("Document key '" + parts[0] + "' must be 256 bits (32 bytes).");
            }
            out.put(parts[0], new SecretKeySpec(key, "AES"));
        }
        return out;
    }

    private Path resolve(String storagePath) {
        Path path = root.resolve(storagePath).normalize();
        if (!path.startsWith(root)) {
            throw new IllegalArgumentException("Invalid document path");
        }
        return path;
    }
}
