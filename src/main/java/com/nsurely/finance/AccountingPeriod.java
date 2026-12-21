package com.nsurely.finance;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/** A monthly accounting period: Open → SoftClosed → Closed; reopening needs Finance authority (spec §09). */
@Entity
@Table(name = "fin_period")
public class AccountingPeriod {

    public static final String OPEN = "OPEN";
    public static final String SOFT_CLOSED = "SOFT_CLOSED";
    public static final String CLOSED = "CLOSED";

    /**
     * §09-FINANCIAL-PERIOD: Open → SoftClosed → Closed; a soft-closed or closed period goes back to Open only once
     * someone with REOPEN_PERIOD authorises another person's request. Every status write is checked here.
     */
    public static final com.nsurely.common.lifecycle.Lifecycle LIFECYCLE = com.nsurely.common.lifecycle.Lifecycle
            .of("Accounting period")
            .initial(OPEN)
            .person("soft-close", "CLOSE_PERIOD", SOFT_CLOSED, OPEN)
            .person("close", "CLOSE_PERIOD", CLOSED, SOFT_CLOSED)
            .person("reopen", "REOPEN_PERIOD", OPEN, SOFT_CLOSED, CLOSED)
            .build();

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "period_code", nullable = false, unique = true, length = 7)
    private String code;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(length = 500)
    private String note;

    @Column(name = "updated_by", nullable = false, length = 100)
    private String updatedBy;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    // NS-SH08-005: reopening a period is asked for by one person and authorised by another.
    @Column(name = "reopen_requested_by", length = 100)
    private String reopenRequestedBy;

    @Column(name = "reopen_requested_at")
    private LocalDateTime reopenRequestedAt;

    @Column(name = "reopen_reason", length = 500)
    private String reopenReason;

    // AT-SH08-03: closing with open items is asked for by one CLOSE_PERIOD holder and authorised by another.
    @Column(name = "close_requested_by", length = 100)
    private String closeRequestedBy;

    @Column(name = "close_requested_at")
    private LocalDateTime closeRequestedAt;

    @Column(name = "close_reason", length = 500)
    private String closeReason;

    @Column(name = "close_items", length = 1000)
    private String closeItems;

    protected AccountingPeriod() {
    }

    void requestClose(String reason, String items, String actor) {
        this.closeReason = reason;
        this.closeItems = items == null || items.length() <= 1000 ? items : items.substring(0, 997) + "...";
        this.closeRequestedBy = actor;
        this.closeRequestedAt = LocalDateTime.now();
    }

    void clearClose() {
        this.closeReason = null;
        this.closeItems = null;
        this.closeRequestedBy = null;
        this.closeRequestedAt = null;
    }

    public String getCloseRequestedBy() {
        return closeRequestedBy;
    }

    public LocalDateTime getCloseRequestedAt() {
        return closeRequestedAt;
    }

    public String getCloseReason() {
        return closeReason;
    }

    public String getCloseItems() {
        return closeItems;
    }

    void requestReopen(String reason, String actor) {
        this.reopenReason = reason;
        this.reopenRequestedBy = actor;
        this.reopenRequestedAt = LocalDateTime.now();
    }

    void clearReopen() {
        this.reopenReason = null;
        this.reopenRequestedBy = null;
        this.reopenRequestedAt = null;
    }

    public String getReopenRequestedBy() {
        return reopenRequestedBy;
    }

    public LocalDateTime getReopenRequestedAt() {
        return reopenRequestedAt;
    }

    public String getReopenReason() {
        return reopenReason;
    }

    AccountingPeriod(String code, String actor) {
        this.code = code;
        this.status = OPEN;
        this.updatedBy = actor;
        this.updatedAt = LocalDateTime.now();
    }

    void moveTo(String status, String note, String actor) {
        LIFECYCLE.check(code, this.status, status);
        this.status = status;
        this.note = note;
        this.updatedBy = actor;
        this.updatedAt = LocalDateTime.now();
    }

    /** System events still post to a soft-closed period; only a closed period redirects them. */
    boolean acceptsPostings() {
        return !CLOSED.equals(status);
    }

    public String getCode() {
        return code;
    }

    public String getStatus() {
        return status;
    }

    public String getNote() {
        return note;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}
