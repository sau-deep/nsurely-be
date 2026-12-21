package com.nsurely.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * Identity evidence a customer uploaded for their KYC review (NS-SH01-004). The bytes live on disk at
 * {@code storagePath}, sealed with their SHA-256. Never updated: a better copy is a new upload.
 */
@Entity
@Table(name = "pty_identity_document")
public class IdentityDocument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @jakarta.persistence.Version
    @Column(name = "row_version", nullable = false)
    private long rowVersion;

    @Column(name = "customer_ref", nullable = false, length = 20)
    private String customerRef;

    @Column(name = "document_type", nullable = false, length = 60)
    private String documentType;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    @Column(name = "content_type", nullable = false, length = 100)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "storage_path", nullable = false, length = 255)
    private String storagePath;

    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(name = "uploaded_by", nullable = false, length = 100)
    private String uploadedBy;

    @Column(name = "uploaded_at", nullable = false)
    private LocalDateTime uploadedAt;

    // §09-DOCUMENT: CURRENT until a newer copy of the same document supersedes it; the file is kept either way.
    @Column(nullable = false, length = 20)
    private String status = DocumentCustody.CURRENT;

    @Column(name = "superseded_by")
    private Long supersededBy;

    @Column(name = "superseded_reason", length = 500)
    private String supersededReason;

    @Column(name = "superseded_at")
    private LocalDateTime supersededAt;

    protected IdentityDocument() {
    }

    void supersede(Long replacementId, String reason) {
        DocumentLifecycles.DOCUMENT.check(String.valueOf(id), status, DocumentCustody.SUPERSEDED);
        this.status = DocumentCustody.SUPERSEDED;
        this.supersededBy = replacementId;
        this.supersededReason = reason == null || reason.length() <= 500 ? reason : reason.substring(0, 500);
        this.supersededAt = LocalDateTime.now();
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

    IdentityDocument(String customerRef, String documentType, String fileName, String contentType, long sizeBytes,
            String storagePath, String sha256, String uploadedBy) {
        this.customerRef = customerRef;
        this.documentType = documentType;
        this.fileName = fileName;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.storagePath = storagePath;
        this.sha256 = sha256;
        this.uploadedBy = uploadedBy;
        this.uploadedAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public String getCustomerRef() {
        return customerRef;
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

    public String getSha256() {
        return sha256;
    }

    public String getUploadedBy() {
        return uploadedBy;
    }

    public LocalDateTime getUploadedAt() {
        return uploadedAt;
    }
}
