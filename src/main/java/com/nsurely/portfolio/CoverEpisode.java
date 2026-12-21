package com.nsurely.portfolio;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * NS-IL03-001/006: one period of cover, separate from the contract's status. The policy row still holds the contract
 * status; this row says whether cover itself was on, and from when until when.
 */
@Entity
@Table(name = "pol_cover_episode")
public class CoverEpisode {

    public static final String IN_COVER = "IN_COVER";
    public static final String NO_COVER = "NO_COVER";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "policy_ref", nullable = false, length = 20)
    private String policyRef;

    @Column(name = "life_ref", length = 20)
    private String lifeRef;

    @Column(name = "benefit_code", length = 40)
    private String benefitCode;

    @Column(name = "cover_status", nullable = false, length = 20)
    private String coverStatus;

    @Column(name = "contract_status", nullable = false, length = 40)
    private String contractStatus;

    @Column(name = "started_on", nullable = false)
    private LocalDate startedOn;

    @Column(name = "ended_on")
    private LocalDate endedOn;

    @Column(length = 200)
    private String reason;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    protected CoverEpisode() {
    }

    CoverEpisode(String policyRef, String coverStatus, String contractStatus, LocalDate startedOn, String reason) {
        this.policyRef = policyRef;
        this.coverStatus = coverStatus;
        this.contractStatus = contractStatus;
        this.startedOn = startedOn;
        this.reason = reason;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }

    void end(LocalDate on, String why) {
        this.endedOn = on;
        if (why != null && !why.isBlank()) {
            this.reason = why.length() <= 200 ? why : why.substring(0, 200);
        }
    }

    public String getPolicyRef() {
        return policyRef;
    }

    public String getCoverStatus() {
        return coverStatus;
    }

    public String getContractStatus() {
        return contractStatus;
    }

    public LocalDate getStartedOn() {
        return startedOn;
    }

    public LocalDate getEndedOn() {
        return endedOn;
    }

    public String getReason() {
        return reason;
    }
}
