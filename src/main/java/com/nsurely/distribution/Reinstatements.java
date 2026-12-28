package com.nsurely.distribution;

import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.BusinessTime;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SCRUM-83: the only way a suspended or lapsed agent or broker takes new business again. One person asks, naming the
 * renewed evidence and dates; a second verifies the evidence; a third approves. None of them may be the same person,
 * whatever codes they hold, and the verifier may not have uploaded the evidence. Evidence and dates are checked again
 * at every step, so what is approved is what is valid then. The new dates apply only on approval.
 */
@Service
public class Reinstatements {

    static final String REQUESTED = "REQUESTED";
    static final String VERIFIED = "VERIFIED";
    static final String APPROVED = "APPROVED";
    static final String REJECTED = "REJECTED";

    private static final String VERIFY = "VERIFY_INTERMEDIARY";
    private static final String APPROVE = "APPROVE_INTERMEDIARY";

    /** Dates are ISO (2027-12-31); each is needed only when that date has passed. */
    public record Request(String reason, String licenceExpiry, String appointmentExpiry, List<Long> documentIds) {
    }

    public record DocumentView(Long id, String documentType, int version, LocalDate expiryDate, String uploadedBy) {
    }

    public record View(String ref, String intermediaryRef, String intermediaryName, String intermediaryType,
            String status, String suspendedStatus, String suspensionReason, String reason, LocalDate licenceExpiry,
            LocalDate appointmentExpiry, List<DocumentView> documents, String requestedBy, String requestedAt,
            String evidenceSource, String verificationNote, String verifiedBy, String verifiedAt, String decisionReason,
            String decidedBy, String decidedAt, boolean canVerify, boolean canApprove, boolean canReject) {
    }

    private record Party(long id, String ref, String status, String statusReason, LocalDateTime suspendedAt,
            LocalDate licenceExpiry, LocalDate appointmentExpiry) {
    }

    private record Row(long id, String ref, long intermediaryId, String intermediaryRef, String intermediaryName,
            String intermediaryType, String status, String suspendedStatus, String suspensionReason,
            LocalDateTime suspendedAt, String reason, LocalDate licenceExpiry, LocalDate appointmentExpiry,
            String requestedBy, LocalDateTime requestedAt, String evidenceSource, String verificationNote,
            String verifiedBy, LocalDateTime verifiedAt, String decisionReason, String decidedBy,
            LocalDateTime decidedAt) {
    }

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final ExpiryControls expiries;
    private final OnboardingDocuments documents;
    private final EvidenceChain audit;

    public Reinstatements(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security, ExpiryControls expiries,
            OnboardingDocuments documents, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.expiries = expiries;
        this.documents = documents;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<View> list(String intermediaryRef) {
        AppUser user = user("READ_DISTRIBUTION");
        boolean all = intermediaryRef == null || intermediaryRef.isBlank();
        return jdbc.query(SELECT + (all ? "" : " where i.record_ref = ?") + " order by r.id desc", (rs, n) -> map(rs),
                all ? new Object[0] : new Object[] {intermediaryRef.trim()}).stream().map(r -> view(r, user)).toList();
    }

    @Transactional
    public View request(String intermediaryRef, Request body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        String ref = intermediaryRef == null ? "" : intermediaryRef.trim();
        expiries.suspendIfExpired(ref);
        Party party = lock(ref);
        if (Intermediary.ACTIVE.equals(party.status())) {
            throw new ConflictException(ref + " is active; there is nothing to reinstate.");
        }
        String reason = text(body.reason(), "the reason for the reinstatement", 500);
        LocalDate licence = date(body.licenceExpiry(), "licence expiry");
        LocalDate appointment = date(body.appointmentExpiry(), "appointment expiry");
        Set<Long> evidence = new LinkedHashSet<>(body.documentIds() == null ? List.of() : body.documentIds());
        if (evidence.isEmpty() || evidence.contains(null)) {
            throw new IllegalArgumentException("Choose the renewed documents the reinstatement rests on.");
        }
        Long open = jdbc.queryForObject("select count(*) from dist_reinstatement where open_key = ?", Long.class,
                party.id());
        if (open != null && open > 0) {
            throw new ConflictException("A reinstatement of " + ref + " is already open.");
        }
        requireReady(party, licence, appointment, evidence);
        String temporary = "TMP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("insert into dist_reinstatement (record_ref, intermediary_id, open_key, status, suspended_status,"
                + " suspension_reason, suspended_at, reason, licence_expiry, appointment_expiry, requested_by,"
                + " requested_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", temporary, party.id(), party.id(),
                REQUESTED, party.status(), party.statusReason(), party.suspendedAt(), reason, licence, appointment,
                user.getUsername(), now);
        Long id = jdbc.queryForObject("select id from dist_reinstatement where record_ref = ?", Long.class, temporary);
        String requestRef = String.format("RIN-%05d", id);
        jdbc.update("update dist_reinstatement set record_ref = ? where id = ?", requestRef, id);
        evidence.forEach(d -> jdbc.update("insert into dist_reinstatement_document (reinstatement_id, document_id)"
                + " values (?, ?)", id, d));
        audit.record(user.getUsername(), "Reinstatement requested", "Intermediary", ref, reason + " (documents "
                + evidence + ")", new EvidenceChain.Detail(null, REQUESTED, requestRef));
        return view(row(requestRef), user);
    }

    /** {@code evidenceSource}: what the evidence was checked against (the regulator's register, a call to the issuer). */
    @Transactional
    public View verify(String requestRef, String evidenceSource, String note) {
        AppUser user = user(VERIFY);
        Row row = open(requestRef, REQUESTED);
        requireOther(user, row.requestedBy(), "You asked for this reinstatement; someone else must verify it.");
        for (DocumentView d : evidence(row.id())) {
            requireOther(user, d.uploadedBy(), "You uploaded the " + d.documentType()
                    + "; someone else must verify it.");
        }
        String source = text(evidenceSource, "what the evidence was checked against", 150);
        String result = text(note, "the result of the check", 500);
        requireReady(unchanged(row), row.licenceExpiry(), row.appointmentExpiry(), ids(row.id()));
        jdbc.update("update dist_reinstatement set status = ?, evidence_source = ?, verification_note = ?,"
                + " verified_by = ?, verified_at = ? where id = ?", VERIFIED, source, result, user.getUsername(),
                LocalDateTime.now(), row.id());
        audit.record(user.getUsername(), "Reinstatement evidence verified", "Intermediary", row.intermediaryRef(),
                ExpiryControls.cut(source + ": " + result, 500),
                new EvidenceChain.Detail(REQUESTED, VERIFIED, row.ref()));
        return view(row(row.ref()), user);
    }

    /** Lifts the suspension and applies the renewed dates. */
    @Transactional
    public View approve(String requestRef, String reason) {
        AppUser user = user(APPROVE);
        Row row = open(requestRef, VERIFIED);
        requireOther(user, row.requestedBy(), "You asked for this reinstatement; someone else must approve it.");
        requireOther(user, row.verifiedBy(), "You verified this reinstatement; someone else must approve it.");
        String why = text(reason, "the reason for the decision", 500);
        Party party = unchanged(row);
        requireReady(party, row.licenceExpiry(), row.appointmentExpiry(), ids(row.id()));
        LocalDate licence = row.licenceExpiry() == null ? party.licenceExpiry() : row.licenceExpiry();
        LocalDate appointment = row.appointmentExpiry() == null ? party.appointmentExpiry() : row.appointmentExpiry();
        LocalDateTime now = LocalDateTime.now();
        em.createQuery("update Intermediary i set i.status = :status, i.statusReason = null, i.suspensionCause = null,"
                        + " i.licenceExpiry = :licence, i.appointmentExpiry = :appointment, i.updatedBy = :by,"
                        + " i.updatedAt = :now where i.id = :id")
                .setParameter("status", Intermediary.ACTIVE).setParameter("licence", licence)
                .setParameter("appointment", appointment).setParameter("by", user.getUsername())
                .setParameter("now", now).setParameter("id", party.id()).executeUpdate();
        jdbc.update("update dist_intermediary set suspended_at = null where id = ?", party.id());
        decide(row, APPROVED, why, user, now);
        audit.record(user.getUsername(), "Intermediary reinstated", "Intermediary", party.ref(), why,
                new EvidenceChain.Detail(state(party.status(), party.licenceExpiry(), party.appointmentExpiry()),
                        state(Intermediary.ACTIVE, licence, appointment), row.ref()));
        return view(row(row.ref()), user);
    }

    /** A verifier or an approver refuses the request; the intermediary stays suspended and a new one can be made. */
    @Transactional
    public View reject(String requestRef, String reason) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo(VERIFY)) {
            user.validateHasPermissionTo(APPROVE);
        }
        Row row = open(requestRef, null);
        requireOther(user, row.requestedBy(), "You asked for this reinstatement; someone else must decide it.");
        String why = text(reason, "the reason for the decision", 500);
        decide(row, REJECTED, why, user, LocalDateTime.now());
        audit.record(user.getUsername(), "Reinstatement rejected", "Intermediary", row.intermediaryRef(), why,
                new EvidenceChain.Detail(row.status(), REJECTED, row.ref()));
        return view(row(row.ref()), user);
    }

    // ── checks ───────────────────────────────────────────────────────────────────────────────────────

    /** Usable, renewed evidence, and nothing left expired once the proposed dates apply. */
    private void requireReady(Party party, LocalDate licence, LocalDate appointment, Set<Long> evidence) {
        LocalDate today = BusinessTime.today();
        if (licence != null && licence.isBefore(today) || appointment != null && appointment.isBefore(today)) {
            throw new IllegalArgumentException("A renewed expiry date cannot be in the past.");
        }
        documents.requireUsableForApproval(party.ref(), evidence);
        String expired = ExpiryControls.describe(ExpiryControls.expired(expiries.items(party.id()).stream()
                .filter(i -> !(licence != null && ExpiryControls.LICENCE.equals(i.kind()))
                        && !(appointment != null && ExpiryControls.APPOINTMENT.equals(i.kind()))).toList(), today));
        if (expired != null) {
            throw new ConflictException("Renew this first: " + expired + ".");
        }
        List<Object[]> filed = evidence.stream().map(id -> jdbc.queryForObject("select document_type, expiry_date,"
                + " decided_at from dist_onboarding_document where id = ?", (rs, n) -> new Object[] {rs.getString(1),
                    rs.getObject(2, LocalDate.class), rs.getObject(3, LocalDateTime.class)}, id)).toList();
        if (party.suspendedAt() != null && filed.stream().allMatch(d -> d[2] == null
                || ((LocalDateTime) d[2]).isBefore(party.suspendedAt()))) {
            throw new ConflictException("None of the documents was accepted after the suspension. Upload renewed"
                    + " evidence first.");
        }
        if (licence != null && filed.stream().noneMatch(d -> ExpiryControls.LICENCE_DOCUMENT.equals(d[0]) && d[1] != null
                && !((LocalDate) d[1]).isBefore(licence))) {
            throw new ConflictException("Choose the renewed licence document, valid to at least " + licence + ".");
        }
    }

    /** The intermediary, locked, still under the suspension the request was made for. */
    private Party unchanged(Row row) {
        Party party = lock(row.intermediaryRef());
        if (!row.suspendedStatus().equals(party.status()) || !Objects.equals(row.suspendedAt(), party.suspendedAt())
                || !Objects.equals(row.suspensionReason(), party.statusReason())) {
            throw new ConflictException("The suspension of " + party.ref() + " changed after this request was made."
                    + " Reject it and ask again.");
        }
        return party;
    }

    private static void requireOther(AppUser user, String earlier, String message) {
        if (user.getUsername().equalsIgnoreCase(earlier)) {
            throw new NoAuthorizationException(message);
        }
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────────

    private static final String SELECT = "select r.*, i.record_ref as intermediary_ref, i.name as intermediary_name,"
            + " i.intermediary_type from dist_reinstatement r join dist_intermediary i on i.id = r.intermediary_id";

    private void decide(Row row, String status, String reason, AppUser user, LocalDateTime now) {
        jdbc.update("update dist_reinstatement set status = ?, open_key = null, decision_reason = ?, decided_by = ?,"
                + " decided_at = ? where id = ?", status, reason, user.getUsername(), now, row.id());
    }

    /** The request, locked, in {@code status} (null: any open one), so two decisions cannot both be taken. */
    private Row open(String ref, String status) {
        String current = jdbc.queryForList("select status from dist_reinstatement where record_ref = ? for update",
                String.class, ref).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Reinstatement " + ref + " not found"));
        if (status == null ? !REQUESTED.equals(current) && !VERIFIED.equals(current) : !status.equals(current)) {
            throw new ConflictException(REQUESTED.equals(current) ? "Reinstatement " + ref
                    + " has not been verified yet." : "Reinstatement " + ref + " is already " + current.toLowerCase()
                    + ".");
        }
        return row(ref);
    }

    private Row row(String ref) {
        return jdbc.queryForObject(SELECT + " where r.record_ref = ?", (rs, n) -> map(rs), ref);
    }

    private Party lock(String ref) {
        return jdbc.query("select * from dist_intermediary where record_ref = ? for update", (rs, n) -> new Party(
                rs.getLong("id"), rs.getString("record_ref"), rs.getString("status"), rs.getString("status_reason"),
                rs.getObject("suspended_at", LocalDateTime.class), rs.getObject("licence_expiry", LocalDate.class),
                rs.getObject("appointment_expiry", LocalDate.class)), ref).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Intermediary " + ref + " not found"));
    }

    private Set<Long> ids(long id) {
        return new LinkedHashSet<>(evidence(id).stream().map(DocumentView::id).toList());
    }

    private List<DocumentView> evidence(long id) {
        return jdbc.query("select d.id, d.document_type, d.version_no, d.expiry_date, d.uploaded_by from"
                + " dist_reinstatement_document x join dist_onboarding_document d on d.id = x.document_id where"
                + " x.reinstatement_id = ? order by d.id", (rs, n) -> new DocumentView(rs.getLong(1), rs.getString(2),
                    rs.getInt(3), rs.getObject(4, LocalDate.class), rs.getString(5)), id);
    }

    private View view(Row r, AppUser user) {
        List<DocumentView> evidence = evidence(r.id());
        String me = user.getUsername();
        boolean asked = me.equalsIgnoreCase(r.requestedBy());
        boolean waiting = REQUESTED.equals(r.status());
        boolean verified = VERIFIED.equals(r.status());
        boolean mayVerify = user.hasPermissionTo(VERIFY);
        boolean mayApprove = user.hasPermissionTo(APPROVE);
        return new View(r.ref(), r.intermediaryRef(), r.intermediaryName(), r.intermediaryType(), r.status(),
                r.suspendedStatus(), r.suspensionReason(), r.reason(), r.licenceExpiry(), r.appointmentExpiry(),
                evidence, r.requestedBy(), time(r.requestedAt()), r.evidenceSource(), r.verificationNote(),
                r.verifiedBy(), time(r.verifiedAt()), r.decisionReason(), r.decidedBy(), time(r.decidedAt()),
                waiting && mayVerify && !asked && evidence.stream().noneMatch(d -> me.equalsIgnoreCase(d.uploadedBy())),
                verified && mayApprove && !asked && !me.equalsIgnoreCase(r.verifiedBy()),
                (waiting || verified) && (mayVerify || mayApprove) && !asked);
    }

    private static Row map(ResultSet rs) throws SQLException {
        return new Row(rs.getLong("id"), rs.getString("record_ref"), rs.getLong("intermediary_id"),
                rs.getString("intermediary_ref"), rs.getString("intermediary_name"), rs.getString("intermediary_type"),
                rs.getString("status"), rs.getString("suspended_status"), rs.getString("suspension_reason"),
                rs.getObject("suspended_at", LocalDateTime.class), rs.getString("reason"),
                rs.getObject("licence_expiry", LocalDate.class), rs.getObject("appointment_expiry", LocalDate.class),
                rs.getString("requested_by"), rs.getObject("requested_at", LocalDateTime.class),
                rs.getString("evidence_source"), rs.getString("verification_note"), rs.getString("verified_by"),
                rs.getObject("verified_at", LocalDateTime.class), rs.getString("decision_reason"),
                rs.getString("decided_by"), rs.getObject("decided_at", LocalDateTime.class));
    }

    private static String state(String status, LocalDate licence, LocalDate appointment) {
        return "status=" + status + ", licenceExpiry=" + licence + ", appointmentExpiry=" + appointment;
    }

    private static String time(LocalDateTime value) {
        return value == null ? null : value.withNano(0).toString();
    }

    private static String text(String value, String what, int max) {
        String text = value == null ? "" : value.trim();
        if (text.length() < 5 || text.length() > max) {
            throw new IllegalArgumentException("Enter " + what + " (5 to " + max + " characters).");
        }
        return text;
    }

    private static LocalDate date(String value, String what) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("The " + what + " is a date like 2027-12-31.");
        }
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }
}
