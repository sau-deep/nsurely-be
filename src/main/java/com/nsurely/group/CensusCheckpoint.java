package com.nsurely.group;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;

/**
 * NS-GL04-006: a persisted point in a census run. Staging records VALIDATED once the file has been checked; the
 * commit records APPLYING as each block of rows is applied and APPLIED when the batch is committed. A failed commit
 * rolls back with its checkpoints, so the batch can be committed again from the start.
 */
@Entity
@Table(name = "grp_census_checkpoint")
public class CensusCheckpoint {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "batch_ref", nullable = false, length = 20)
    private String batchRef;

    @Column(nullable = false, length = 30)
    private String phase;

    @Column(name = "last_line", nullable = false)
    private int lastLine;

    @Column(length = 300)
    private String note;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;

    protected CensusCheckpoint() {
    }

    CensusCheckpoint(String batchRef, String phase, int lastLine, String note) {
        this.batchRef = batchRef;
        this.phase = phase;
        this.lastLine = lastLine;
        this.note = note;
        this.recordedAt = LocalDateTime.now().withNano(0);
    }

    public String getPhase() {
        return phase;
    }

    public int getLastLine() {
        return lastLine;
    }

    public String getNote() {
        return note;
    }

    public LocalDateTime getRecordedAt() {
        return recordedAt;
    }
}
