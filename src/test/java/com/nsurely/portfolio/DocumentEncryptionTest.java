package com.nsurely.portfolio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** NS-SH09A-006 / NS-SH11-004: documents are encrypted at rest, keys rotate, and tampering is detected. */
class DocumentEncryptionTest {

    private static final String K1 = "k1:" + Base64.getEncoder().encodeToString(new byte[32]);
    private static final String K2 = "k2:" + Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef"
            .getBytes(StandardCharsets.US_ASCII));

    @TempDir
    Path dir;

    @Test
    void aStoredDocumentIsCiphertextOnDiskAndReadsBackExactly() throws Exception {
        DocumentFiles files = new DocumentFiles(dir.toString(), K1, "k1");
        byte[] pdf = "%PDF-1.7 policy schedule for POL-000001".getBytes(StandardCharsets.US_ASCII);
        String path = files.write("POL-000001", "pdf", pdf);

        byte[] onDisk = Files.readAllBytes(dir.resolve(path));
        assertThat(new String(onDisk, StandardCharsets.ISO_8859_1)).doesNotContain("POL-000001");
        assertThat(files.bytes(path, "schedule")).isEqualTo(pdf);
        assertThat(files.read(path, "schedule").getContentAsByteArray()).isEqualTo(pdf);
        assertThat(files.sha256Of(path, "schedule")).isEqualTo(DocumentCustody.sha256(pdf));
        assertThat(files.keyIdOf(path)).isEqualTo("k1");
    }

    @Test
    void aPlainFileFromBeforeEncryptionStillReadsAndRotationMovesEverythingToTheActiveKey() throws Exception {
        byte[] plain = "plain upload".getBytes(StandardCharsets.US_ASCII);
        String old = new DocumentFiles(dir.toString()).write("CLM-1", "png", plain);
        String sealedUnderK1 = new DocumentFiles(dir.toString(), K1, "k1").write("CLM-1", "png", plain);

        DocumentFiles rotated = new DocumentFiles(dir.toString(), K1 + "," + K2, "k2");
        assertThat(rotated.bytes(old, "upload")).isEqualTo(plain);
        assertThat(rotated.bytes(sealedUnderK1, "upload")).isEqualTo(plain);
        assertThat(rotated.reEncrypt()).isEqualTo(2);
        assertThat(rotated.keyIdOf(old)).isEqualTo("k2");
        assertThat(rotated.keyIdOf(sealedUnderK1)).isEqualTo("k2");
        assertThat(rotated.reEncrypt()).isZero();

        // Once everything is under k2, k1 can be retired.
        DocumentFiles k2Only = new DocumentFiles(dir.toString(), K2, "k2");
        assertThat(k2Only.bytes(old, "upload")).isEqualTo(plain);
    }

    @Test
    void aTamperedFileFailsItsIntegrityCheck() throws Exception {
        DocumentFiles files = new DocumentFiles(dir.toString(), K1, "k1");
        String path = files.write("POL-2", "pdf", "schedule".getBytes(StandardCharsets.US_ASCII));
        byte[] raw = Files.readAllBytes(dir.resolve(path));
        raw[raw.length - 1] ^= 1;
        Files.write(dir.resolve(path), raw);
        assertThatThrownBy(() -> files.bytes(path, "schedule")).hasMessageContaining("integrity check");
    }

    @Test
    void badKeyConfigurationIsRefusedAtStart() {
        assertThatThrownBy(() -> new DocumentFiles(dir.toString(), "k1:c2hvcnQ=", "k1"))
                .hasMessageContaining("256 bits");
        assertThatThrownBy(() -> new DocumentFiles(dir.toString(), K1, "k9")).hasMessageContaining("active-key");
    }
}
