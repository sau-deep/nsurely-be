package com.nsurely.collections;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** A provider or bank statement for one period, reconciled to receipts (NS-SH04-006). */
@Entity
@Table(name = "bil_statement")
public class Statement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_ref", nullable = false, unique = true, length = 20)
    private String ref;

    @Column(nullable = false, length = 40)
    private String provider;

    @Column(name = "period_from", nullable = false)
    private LocalDate periodFrom;

    @Column(name = "period_to", nullable = false)
    private LocalDate periodTo;

    @Column(name = "uploaded_by", nullable = false, length = 100)
    private String uploadedBy;

    @Column(name = "uploaded_at", nullable = false)
    private LocalDateTime uploadedAt;

    /** §11-BATCH-CONTRACT: present when the statement arrived with a manifest. */
    @Column(name = "schema_version", length = 40)
    private String schemaVersion;

    @Column(length = 80)
    private String source;

    @Column(name = "external_batch_id", length = 80)
    private String externalBatchId;

    @Column(length = 64)
    private String checksum;

    @Column(name = "control_total", precision = 18, scale = 2)
    private java.math.BigDecimal controlTotal;

    protected Statement() {
    }

    Statement(String ref, String provider, LocalDate periodFrom, LocalDate periodTo, String uploadedBy) {
        this.ref = ref;
        this.provider = provider;
        this.periodFrom = periodFrom;
        this.periodTo = periodTo;
        this.uploadedBy = uploadedBy;
        this.uploadedAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public String getRef() {
        return ref;
    }

    public String getProvider() {
        return provider;
    }

    public LocalDate getPeriodFrom() {
        return periodFrom;
    }

    public LocalDate getPeriodTo() {
        return periodTo;
    }

    public String getUploadedBy() {
        return uploadedBy;
    }

    public LocalDateTime getUploadedAt() {
        return uploadedAt;
    }

    public String getSchemaVersion() {
        return schemaVersion;
    }

    public String getSource() {
        return source;
    }

    public String getExternalBatchId() {
        return externalBatchId;
    }

    public String getChecksum() {
        return checksum;
    }

    void manifest(String schemaVersion, String source, String externalBatchId, String checksum,
            java.math.BigDecimal controlTotal) {
        this.schemaVersion = schemaVersion;
        this.source = source;
        this.externalBatchId = externalBatchId;
        this.checksum = checksum;
        this.controlTotal = controlTotal;
    }
}
