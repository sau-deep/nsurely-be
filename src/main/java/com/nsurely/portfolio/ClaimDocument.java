package com.nsurely.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * One file on a claim: uploaded evidence released from quarantine, or the generated claim summary. The bytes live on
 * disk at {@code storagePath}. Never updated; an old-layout summary is replaced, never edited. An upload that is still
 * in quarantine is a {@link QuarantinedUpload}, not a row here, so it can neither be opened through the normal download
 * nor satisfy an evidence checklist (AT-SH09A-02).
 */
@Entity
@Table(name = "ins_claim_document")
public class ClaimDocument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "claim_id", nullable = false)
    private Long claimId;

    @Column(name = "document_type", nullable = false, length = 60)
    private String documentType;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    @Column(name = "content_type", nullable = false, length = 100)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    // Relative to nsurely.documents.dir; always a generated name, never the uploader's file name.
    @Column(name = "storage_path", nullable = false, length = 255)
    private String storagePath;

    @Column(name = "uploaded_by", nullable = false, length = 100)
    private String uploadedBy;

    @Column(name = "uploaded_at", nullable = false)
    private LocalDateTime uploadedAt;

    // The claim summary layout the file was made with (ClaimSummaryPdf.LAYOUT_VERSION); 0 on uploaded evidence.
    @Column(name = "layout_version", nullable = false)
    private int layoutVersion;

    // Blueprint §8: the content hash of the file as issued or uploaded, checked on every download.
    @Column(name = "sha256", length = 64)
    private String sha256;

    // CURRENT, or SUPERSEDED by a controlled replacement; an issued document is never overwritten or deleted.
    @Column(name = "status", nullable = false, length = 20)
    private String status = DocumentCustody.CURRENT;

    @Column(name = "superseded_by")
    private Long supersededBy;

    @Column(name = "superseded_reason", length = 500)
    private String supersededReason;

    @Column(name = "superseded_at")
    private LocalDateTime supersededAt;

    // How the file came to be on record (DocumentIntake): GENERATED, CLEAN (a scanner passed it), RELEASED_UNSCANNED
    // (a person released it with no scan), or NOT_SCANNED (stored before uploads were quarantined).
    @Column(name = "scan_status", nullable = false, length = 30)
    private String scanStatus = DocumentIntake.GENERATED;

    // SYSTEM, STAFF or PORTAL; UPLOAD for files stored before the channel was recorded.
    @Column(name = "source_channel", nullable = false, length = 20)
    private String sourceChannel = DocumentIntake.SYSTEM;

    // Who released the upload from quarantine ("scanner:<name>" for an automatic release).
    @Column(name = "released_by", length = 100)
    private String releasedBy;

    // NS-SH09A-003: a generated summary keeps the frozen data it was rendered from (JSON beside the PDF) and its hash.
    @Column(name = "snapshot_path", length = 255)
    private String snapshotPath;

    @Column(name = "snapshot_sha256", length = 64)
    private String snapshotSha256;

    void frozenFrom(String snapshotPath, String snapshotSha256) {
        this.snapshotPath = snapshotPath;
        this.snapshotSha256 = snapshotSha256;
    }

    public String getSnapshotPath() {
        return snapshotPath;
    }

    public String getSnapshotSha256() {
        return snapshotSha256;
    }

    protected ClaimDocument() {
    }

    public ClaimDocument(Long claimId, String documentType, String fileName, String contentType, long sizeBytes,
            String storagePath, String uploadedBy, int layoutVersion) {
        this.layoutVersion = layoutVersion;
        this.claimId = claimId;
        this.documentType = documentType;
        this.fileName = fileName;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.storagePath = storagePath;
        this.uploadedBy = uploadedBy;
        this.uploadedAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public Long getClaimId() {
        return claimId;
    }

    public String getDocumentType() {
        return documentType;
    }

    public String getFileName() {
        return fileName;
    }

    public String getContentType() {
        return contentType;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getStoragePath() {
        return storagePath;
    }

    public String getUploadedBy() {
        return uploadedBy;
    }

    public LocalDateTime getUploadedAt() {
        return uploadedAt;
    }

    public int getLayoutVersion() {
        return layoutVersion;
    }

    /** Records how a released upload came on record. */
    void intake(String scanStatus, String sourceChannel, String releasedBy, LocalDateTime uploadedAt) {
        this.scanStatus = scanStatus;
        this.sourceChannel = sourceChannel;
        this.releasedBy = releasedBy;
        this.uploadedAt = uploadedAt;
    }

    public String getScanStatus() {
        return scanStatus;
    }

    public String getSourceChannel() {
        return sourceChannel;
    }

    public String getReleasedBy() {
        return releasedBy;
    }

    /** Records the content hash of the stored file. */
    public void seal(String sha256) {
        this.sha256 = sha256;
    }

    /** Marks this document as replaced by {@code replacementId}, keeping the file and the reason. */
    public void supersede(Long replacementId, String reason) {
        DocumentLifecycles.DOCUMENT.check(String.valueOf(id), status, DocumentCustody.SUPERSEDED);
        this.status = DocumentCustody.SUPERSEDED;
        this.supersededBy = replacementId;
        this.supersededReason = reason;
        this.supersededAt = LocalDateTime.now();
    }

    public void linkReplacement(Long replacementId) {
        this.supersededBy = replacementId;
    }

    public boolean isCurrent() {
        return DocumentCustody.CURRENT.equals(status);
    }

    public String getSha256() {
        return sha256;
    }

    public String getStatus() {
        return status;
    }

    public Long getSupersededBy() {
        return supersededBy;
    }

    public String getSupersededReason() {
        return supersededReason;
    }

    public LocalDateTime getSupersededAt() {
        return supersededAt;
    }
}
