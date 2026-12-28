package com.nsurely.portfolio;

import com.nsurely.common.lifecycle.Lifecycle;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The application state machine (spec §09-APPLICATION):
 *
 * <pre>
 *   Draft ──submit──▶ Under review ◀──evidence complete── Evidence needed
 *   Under review ──underwriting──▶ Offered / Postponed / Ready to issue / Declined
 *   Offered ──offer accepted──▶ Ready to issue        Offered ──offer refused──▶ Withdrawn
 *   Ready to issue ──issue──▶ Issued
 *   any decided state ──reopen (reason)──▶ Under review
 *   any open state ──withdraw (reason)──▶ Withdrawn       ──validity ends (system)──▶ Expired
 * </pre>
 *
 * Issued, Withdrawn and Expired are terminal; Declined is final unless underwriting reopens the case with a reason.
 * {@link InsuranceApplication#setStatus} checks every status write against {@link #LIFECYCLE}, so no path can make a
 * move the table does not list (409 ILLEGAL_TRANSITION).
 */
@Service
public class ApplicationWorkflow {

    public static final String DRAFT = ApplicationCapture.DRAFT;
    public static final String UNDER_REVIEW = ApplicationCapture.UNDER_REVIEW;
    public static final String EVIDENCE_NEEDED = ApplicationCapture.EVIDENCE_NEEDED;
    public static final String OFFERED = "Offered";
    public static final String POSTPONED = "Postponed";
    public static final String READY_TO_ISSUE = "Ready to issue";
    public static final String ISSUED = "Issued";
    public static final String DECLINED = "Declined";
    public static final String WITHDRAWN = "Withdrawn";
    /** §09: the application's validity ended before it was issued; a new application is needed. */
    public static final String EXPIRED = "Expired";

    /** States from which the application can still go on to be issued. */
    public static final Set<String> OPEN = Set.of(DRAFT, UNDER_REVIEW, EVIDENCE_NEEDED, OFFERED, POSTPONED,
            READY_TO_ISSUE);
    /** States nothing leads out of. */
    public static final Set<String> TERMINAL = Set.of(ISSUED, WITHDRAWN, EXPIRED);

    public static final Lifecycle LIFECYCLE = Lifecycle.of("Application")
            .initial(DRAFT, UNDER_REVIEW, EVIDENCE_NEEDED)
            .move("submit", UNDER_REVIEW, DRAFT)
            .move("await-evidence", EVIDENCE_NEEDED, DRAFT, UNDER_REVIEW, READY_TO_ISSUE)
            .move("evidence-complete", UNDER_REVIEW, EVIDENCE_NEEDED)
            .move("clear", READY_TO_ISSUE, UNDER_REVIEW, EVIDENCE_NEEDED, OFFERED, POSTPONED)
            .move("offer", OFFERED, UNDER_REVIEW, EVIDENCE_NEEDED, READY_TO_ISSUE, POSTPONED)
            .move("postpone", POSTPONED, UNDER_REVIEW, EVIDENCE_NEEDED, READY_TO_ISSUE, OFFERED)
            .move("decline", DECLINED, UNDER_REVIEW, EVIDENCE_NEEDED, READY_TO_ISSUE, OFFERED, POSTPONED)
            .move("reopen", UNDER_REVIEW, READY_TO_ISSUE, OFFERED, POSTPONED, DECLINED)
            .move("withdraw", WITHDRAWN, DRAFT, UNDER_REVIEW, EVIDENCE_NEEDED, OFFERED, POSTPONED, READY_TO_ISSUE)
            .move("issue", ISSUED, READY_TO_ISSUE, UNDER_REVIEW)
            .system("expire", EXPIRED, DRAFT, UNDER_REVIEW, EVIDENCE_NEEDED, OFFERED, POSTPONED, READY_TO_ISSUE)
            .build();

    private final EntityManager em;
    private final WorkflowHistory history;
    private final int validityDays;

    public ApplicationWorkflow(EntityManager em, WorkflowHistory history,
            @Value("${nsurely.new-business.application-validity-days:90}") int validityDays) {
        this.em = em;
        this.history = history;
        this.validityDays = validityDays;
    }

    public int validityDays() {
        return validityDays;
    }

    /** Refuses a withdrawal without a reason a reviewer can act on (§09: Withdrawn is a reasoned outcome). */
    public static String requireWithdrawalReason(String reason) {
        if (reason == null || reason.trim().length() < 5) {
            throw new IllegalArgumentException("Say why the application is withdrawn (at least 5 characters).");
        }
        String trimmed = reason.trim();
        return trimmed.length() <= 500 ? trimmed : trimmed.substring(0, 500);
    }

    /**
     * §09-APPLICATION: an application left unissued for longer than its validity (no status change for
     * {@code application-validity-days}) expires; the history keeps why. Returns the expired references.
     */
    @Transactional
    public List<String> expireIdle() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(validityDays);
        List<InsuranceApplication> idle = em.createQuery("select a from InsuranceApplication a"
                        + " where a.status in :open and a.statusChangedAt < :cutoff", InsuranceApplication.class)
                .setParameter("open", OPEN)
                .setParameter("cutoff", cutoff)
                .getResultList();
        List<String> expired = new ArrayList<>();
        for (InsuranceApplication app : idle) {
            String before = app.getStatus();
            app.setStatus(EXPIRED);
            history.record(ApplicationCapture.HISTORY, app.getRef(), app.getCustomerName(), "Expired", before,
                    EXPIRED, "No progress for " + validityDays + " days; a new application is needed",
                    WorkflowHistory.SYSTEM);
            expired.add(app.getRef());
        }
        return expired;
    }
}
