package com.nsurely.distribution;

import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.BusinessTime;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.portfolio.ClaimDocumentService.StoredFile;
import com.nsurely.portfolio.DocumentCustody;
import com.nsurely.portfolio.DocumentFiles;
import com.nsurely.portfolio.DocumentIntake;
import com.nsurely.portfolio.DocumentQuarantine;
import com.nsurely.portfolio.QuarantinedUpload;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * Onboarding documents of an agent or broker (SCRUM-79), kept apart from customer, claim and application evidence.
 *
 * <ul>
 *   <li>Every upload enters the {@link DocumentQuarantine}. Until it is released it cannot be opened from here and
 *       {@link #requireUsableForApproval} refuses it.</li>
 *   <li>A replacement is a new version in the same series. The earlier version stays current until the new one is
 *       released, then is superseded; its file, hash, uploader and times are kept.</li>
 *   <li>Staff need READ_DISTRIBUTION to list and MANAGE_DISTRIBUTION to upload. A partner login reaches only the
 *       intermediary it is linked to; another one's document is not found.</li>
 *   <li>References are masked in every list. Long numbers in a file name are masked before it is stored.</li>
 * </ul>
 */
@Service
public class OnboardingDocuments {

    static final int MAX_WAITING = 30;
    private static final String MANAGE = "MANAGE_DISTRIBUTION";
    private static final String RELEASE = "RELEASE_DOCUMENT";
    private static final Pattern LONG_NUMBER = Pattern.compile("\\d{6,}");
    private static final String SELECT = "select d.*, i.record_ref as intermediary_ref from dist_onboarding_document d"
            + " join dist_intermediary i on i.id = d.intermediary_id";

    /** What is entered with a file. Dates are ISO (2027-12-31). */
    public record Details(String issuer, String reference, String issueDate, String expiryDate) {
    }

    /** One version. {@code uploadId} is set only for staff, while the upload waits for a decision. */
    public record VersionView(Long id, int version, String issuer, String referenceMasked, LocalDate issueDate,
            LocalDate expiryDate, String fileName, String contentType, long size, String sha256, String uploadedBy,
            String uploadedAt, String source, String status, String scanStatus, String scanLabel, String changeReason,
            String decidedBy, String decidedAt, String decisionNote, String supersededAt, boolean canOpen,
            boolean usableForApproval, String blockedReason, Long uploadId) {
    }

    /** One document with all its versions, newest first. */
    public record DocumentView(String seriesId, String documentType, String classification, boolean usableForApproval,
            String blockedReason, boolean replaceable, List<VersionView> versions) {
    }

    public record DocumentsView(String intermediaryRef, String intermediaryName, String intermediaryType,
            List<OnboardingDocumentTypes.DocumentType> documentTypes, List<DocumentView> documents) {
    }

    private record Owner(Long id, String ref, String name, String type) {
    }

    private record Row(Long id, String ownerRef, String seriesId, int version, String type, String issuer,
            String reference, LocalDate issueDate, LocalDate expiryDate, String fileName, String contentType, long size,
            String sha256, String storagePath, Long uploadId, String uploadedBy, LocalDateTime uploadedAt,
            String channel, String changeReason, String status, String scanStatus, String decidedBy,
            LocalDateTime decidedAt, String decisionNote, LocalDateTime supersededAt) {

        boolean released() {
            return DocumentCustody.CURRENT.equals(status) || DocumentCustody.SUPERSEDED.equals(status);
        }

        boolean sensitive() {
            return DocumentIntake.classification(type).startsWith("Sensitive");
        }
    }

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final DocumentQuarantine quarantine;
    private final DocumentCustody custody;
    private final DocumentFiles files;
    private final EvidenceChain audit;

    public OnboardingDocuments(JdbcTemplate jdbc, PlatformSecurityContext security, DocumentQuarantine quarantine,
            DocumentCustody custody, DocumentFiles files, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.quarantine = quarantine;
        this.custody = custody;
        this.files = files;
        this.audit = audit;
    }

    // ── staff ────────────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public DocumentsView list(String ref) {
        AppUser user = staff("READ_DISTRIBUTION");
        return view(owner(ref, false), user, DocumentCustody.STAFF);
    }

    @Transactional
    public DocumentsView upload(String ref, String documentType, Details details, MultipartFile file) {
        AppUser user = staff(MANAGE);
        return add(owner(ref, true), documentType, details, file, user, DocumentCustody.STAFF);
    }

    @Transactional
    public DocumentsView replace(String ref, Long id, Details details, String reason, MultipartFile file) {
        AppUser user = staff(MANAGE);
        return addVersion(owner(ref, true), id, details, reason, file, user, DocumentCustody.STAFF);
    }

    /** Opens a released version. Identity and financial documents also need the right to manage or review them. */
    @Transactional
    public StoredFile open(String ref, Long id) {
        AppUser user = staff("READ_DISTRIBUTION");
        return open(owner(ref, false), id, user, DocumentCustody.STAFF);
    }

    /** The full reference of one version, for someone checking it against the document. Each reveal is audited. */
    @Transactional
    public Map<String, String> reveal(String ref, Long id) {
        AppUser user = staff(MANAGE);
        Owner owner = owner(ref, false);
        Row row = row(owner, id);
        audit.record(user.getUsername(), "Onboarding document reference viewed", "Intermediary", owner.ref(),
                row.type() + " version " + row.version() + " (document " + id + ")");
        return Map.of("reference", row.reference() == null ? "" : row.reference());
    }

    // ── the agent or broker's own documents ──────────────────────────────────────────────────────────
    // scopeRef is the intermediary the login is linked to, resolved by the caller from the login, never the request.

    @Transactional(readOnly = true)
    public DocumentsView listOwn(String scopeRef) {
        return view(owner(scopeRef, false), partner(), DocumentCustody.PORTAL);
    }

    @Transactional
    public DocumentsView uploadOwn(String scopeRef, String documentType, Details details, MultipartFile file) {
        return add(owner(scopeRef, true), documentType, details, file, partner(), DocumentCustody.PORTAL);
    }

    @Transactional
    public DocumentsView replaceOwn(String scopeRef, Long id, Details details, String reason, MultipartFile file) {
        return addVersion(owner(scopeRef, true), id, details, reason, file, partner(), DocumentCustody.PORTAL);
    }

    @Transactional
    public StoredFile openOwn(String scopeRef, Long id) {
        return open(owner(scopeRef, false), id, partner(), DocumentCustody.PORTAL);
    }

    // ── approval ─────────────────────────────────────────────────────────────────────────────────────

    /**
     * The gate an onboarding approval calls with the document versions it rests on: each must be a released, current,
     * unexpired version of this intermediary whose stored file still matches its hash.
     */
    @Transactional(readOnly = true)
    public void requireUsableForApproval(String intermediaryRef, Collection<Long> documentIds) {
        Owner owner = owner(intermediaryRef, false);
        for (Long id : documentIds) {
            Row row = row(owner, id);
            String blocked = blockedReason(row);
            if (blocked != null) {
                throw new ConflictException(row.type() + " (version " + row.version()
                        + ") cannot be used for approval: " + blocked);
            }
            custody.verify(row.sha256(), row.storagePath(), "onboarding document " + id);
        }
    }

    private static String blockedReason(Row row) {
        return switch (row.status()) {
            case DocumentIntake.QUARANTINED -> "It is in quarantine until someone other than the uploader releases it.";
            case DocumentIntake.REJECTED -> "It was not accepted.";
            case DocumentCustody.SUPERSEDED -> "A newer version replaced it.";
            default -> row.expiryDate() != null && row.expiryDate().isBefore(BusinessTime.today())
                    ? "It expired on " + row.expiryDate() + "." : null;
        };
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────────

    private DocumentsView add(Owner owner, String documentType, Details details, MultipartFile file, AppUser user,
            String channel) {
        var type = OnboardingDocumentTypes.require(owner.type(), documentType);
        if (!type.multiple() && count("document_type = ?", owner, type.type()) > 0) {
            throw new ConflictException("A " + type.type() + " is already on file for " + owner.ref()
                    + ". Replace it, so the earlier version is kept with it.");
        }
        store(owner, UUID.randomUUID().toString(), 1, type, details, null, file, user, channel);
        return view(owner, user, channel);
    }

    private DocumentsView addVersion(Owner owner, Long id, Details details, String reason, MultipartFile file,
            AppUser user, String channel) {
        Row replaced = row(owner, id);
        String why = text(reason, "a reason for the replacement", 500);
        if (why == null || why.length() < 5) {
            throw new IllegalArgumentException("Say why the document is replaced (5 to 500 characters).");
        }
        if (count("series_id = ? and d.status = 'QUARANTINED'", owner, replaced.seriesId()) > 0) {
            throw new ConflictException("A new version of this " + replaced.type()
                    + " is already waiting to be checked.");
        }
        Integer latest = jdbc.queryForObject("select max(version_no) from dist_onboarding_document where series_id = ?",
                Integer.class, replaced.seriesId());
        if (!DocumentCustody.CURRENT.equals(replaced.status()) && replaced.version() != latest) {
            throw new ConflictException("Version " + replaced.version() + " of this " + replaced.type()
                    + " is no longer the latest. Refresh and replace the latest version.");
        }
        store(owner, replaced.seriesId(), latest + 1, OnboardingDocumentTypes.require(owner.type(), replaced.type()),
                details, why, file, user, channel);
        return view(owner, user, channel);
    }

    /** Records the version as quarantined, then hands the file to the quarantine, whose scanner may decide at once. */
    private void store(Owner owner, String seriesId, int version, OnboardingDocumentTypes.DocumentType type,
            Details details, String reason, MultipartFile file, AppUser user, String channel) {
        String issuer = text(details.issuer(), "the issuer", 150);
        if (issuer == null) {
            throw new IllegalArgumentException("Enter who issued the document.");
        }
        String reference = text(details.reference(), "the reference", 60);
        if (reference == null && type.referenceRequired()) {
            throw new IllegalArgumentException("Enter the reference number of the " + type.type() + ".");
        }
        LocalDate today = BusinessTime.today();
        LocalDate issued = date(details.issueDate(), "issue date");
        if (issued == null) {
            throw new IllegalArgumentException("Enter the issue date.");
        }
        if (issued.isAfter(today)) {
            throw new IllegalArgumentException("The issue date is in the future.");
        }
        LocalDate expires = date(details.expiryDate(), "expiry date");
        if (expires == null && type.expiryRequired()) {
            throw new IllegalArgumentException("Enter the expiry date of the " + type.type() + ".");
        }
        if (expires != null && !expires.isAfter(issued)) {
            throw new IllegalArgumentException("The expiry date must be after the issue date.");
        }
        if (expires != null && expires.isBefore(today)) {
            throw new IllegalArgumentException("The document expired on " + expires + ". Upload a valid one.");
        }
        if (count("status = ?", owner, DocumentIntake.QUARANTINED) >= MAX_WAITING) {
            throw new ConflictException(MAX_WAITING + " documents of " + owner.ref()
                    + " are already waiting to be checked.");
        }
        DocumentIntake.Upload read = DocumentIntake.read(file);
        DocumentIntake.Upload upload = new DocumentIntake.Upload(read.bytes(), maskNumbers(read.fileName()),
                read.extension(), read.contentType());
        String actor = user.getUsername();
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement insert = connection.prepareStatement("insert into dist_onboarding_document"
                    + " (intermediary_id, series_id, version_no, document_type, issuer, reference_no, issue_date,"
                    + " expiry_date, file_name, content_type, size_bytes, sha256, uploaded_by, uploaded_at, channel,"
                    + " change_reason, status, scan_status) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new String[] {"id"});
            Object[] values = {owner.id(), seriesId, version, type.type(), issuer, reference, issued, expires,
                    upload.fileName(), upload.contentType(), upload.bytes().length,
                    DocumentCustody.sha256(upload.bytes()), actor, LocalDateTime.now(), channel, reason,
                    DocumentIntake.QUARANTINED, DocumentIntake.QUARANTINED};
            for (int i = 0; i < values.length; i++) {
                insert.setObject(i + 1, values[i]);
            }
            return insert;
        }, key);
        long id = key.getKey().longValue();
        QuarantinedUpload held = quarantine.receiveEvidence(DocumentQuarantine.INTERMEDIARY, id, owner.ref(),
                owner.name(), upload, type.type(), actor, channel);
        jdbc.update("update dist_onboarding_document set upload_id = ?, storage_path = ? where id = ?", held.getId(),
                held.getStoragePath(), id);
        audit.record(actor, version == 1 ? "Onboarding document uploaded" : "Onboarding document replacement uploaded",
                "Intermediary", owner.ref(), type.type() + " version " + version + " (document " + id + ")"
                        + (reason == null ? "" : ": " + reason));
    }

    private StoredFile open(Owner owner, Long id, AppUser user, String channel) {
        Row row = row(owner, id);
        if (!row.released()) {
            throw new ConflictException("This " + row.type() + " cannot be opened. " + blockedReason(row));
        }
        if (!mayOpen(row, user, channel)) {
            throw new NoAuthorizationException("This " + row.type() + " holds sensitive data; opening it needs the"
                    + " right to manage distribution, or to review uploads or reinstatements.");
        }
        String what = "onboarding document " + id;
        custody.verify(row.sha256(), row.storagePath(), what);
        custody.logAccess(DocumentQuarantine.INTERMEDIARY, id, owner.ref(), row.fileName(), user.getUsername(), channel);
        return new StoredFile(row.fileName(), row.contentType(), row.size(), files.read(row.storagePath(), what));
    }

    private static boolean mayOpen(Row row, AppUser user, String channel) {
        return DocumentCustody.PORTAL.equals(channel) || !row.sensitive() || user.hasPermissionTo(MANAGE)
                || user.hasPermissionTo(RELEASE)
                // SCRUM-83: whoever verifies or approves a reinstatement has to see what it rests on.
                || user.hasPermissionTo("VERIFY_INTERMEDIARY") || user.hasPermissionTo("APPROVE_INTERMEDIARY");
    }

    private DocumentsView view(Owner owner, AppUser user, String channel) {
        Map<String, List<Row>> series = new LinkedHashMap<>();
        jdbc.query(SELECT + " where d.intermediary_id = ? order by d.document_type, d.series_id, d.version_no desc",
                (rs, n) -> map(rs), owner.id())
                .forEach(r -> series.computeIfAbsent(r.seriesId(), k -> new ArrayList<>()).add(r));
        List<DocumentView> documents = series.values().stream().map(rows -> {
            Row latest = rows.get(0);
            Row shown = rows.stream().filter(r -> DocumentCustody.CURRENT.equals(r.status())).findFirst().orElse(latest);
            String blocked = blockedReason(shown);
            return new DocumentView(shown.seriesId(), shown.type(), DocumentIntake.classification(shown.type()),
                    blocked == null, blocked, !DocumentIntake.QUARANTINED.equals(latest.status()),
                    rows.stream().map(r -> version(r, user, channel)).toList());
        }).toList();
        return new DocumentsView(owner.ref(), owner.name(), owner.type(),
                OnboardingDocumentTypes.forIntermediary(owner.type()), documents);
    }

    private static VersionView version(Row r, AppUser user, String channel) {
        boolean portal = DocumentCustody.PORTAL.equals(channel);
        String blocked = blockedReason(r);
        // A partner sees that the insurer acted, not which member of staff did.
        String uploadedBy = portal && DocumentCustody.STAFF.equals(r.channel()) ? "Insurer" : r.uploadedBy();
        String decidedBy = portal && r.decidedBy() != null ? "Insurer" : r.decidedBy();
        // A release note is the reviewer's own record; a partner is told only why something was refused.
        String note = portal && !DocumentIntake.REJECTED.equals(r.status()) ? null : r.decisionNote();
        return new VersionView(r.id(), r.version(), r.issuer(), mask(r.reference()), r.issueDate(), r.expiryDate(),
                r.fileName(), r.contentType(), r.size(), r.sha256(), uploadedBy, time(r.uploadedAt()),
                DocumentCustody.PORTAL.equals(r.channel()) ? "Uploaded in the partner portal" : "Uploaded by staff",
                r.status(), r.scanStatus(), DocumentIntake.scanLabel(r.scanStatus()), r.changeReason(), decidedBy,
                time(r.decidedAt()), note, time(r.supersededAt()), r.released() && mayOpen(r, user, channel),
                blocked == null, blocked,
                !portal && DocumentIntake.QUARANTINED.equals(r.status()) ? r.uploadId() : null);
    }

    /** All but the last four characters hidden; a short reference is hidden whole. */
    static String mask(String reference) {
        if (reference == null) {
            return null;
        }
        return reference.length() <= 6 ? "••••" : "••••" + reference.substring(reference.length() - 4);
    }

    /** Hides ID, licence and account numbers people put in file names: "omang-123456789.pdf" → "omang-xxxxx6789.pdf". */
    static String maskNumbers(String fileName) {
        return LONG_NUMBER.matcher(fileName).replaceAll(m -> Matcher.quoteReplacement(
                "x".repeat(m.group().length() - 4) + m.group().substring(m.group().length() - 4)));
    }

    private AppUser staff(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private AppUser partner() {
        return staff("USE_PARTNER_PORTAL");
    }

    /** {@code lock}: writers queue on the intermediary, so two replacements cannot both become the next version. */
    private Owner owner(String ref, boolean lock) {
        return jdbc.query("select id, record_ref, name, intermediary_type from dist_intermediary where record_ref = ?"
                        + (lock ? " for update" : ""),
                (rs, n) -> new Owner(rs.getLong("id"), rs.getString("record_ref"), rs.getString("name"),
                        rs.getString("intermediary_type")), ref == null ? "" : ref.trim().toUpperCase(Locale.ROOT))
                .stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Intermediary " + ref + " not found"));
    }

    private Row row(Owner owner, Long id) {
        return jdbc.query(SELECT + " where d.id = ? and d.intermediary_id = ?", (rs, n) -> map(rs), id, owner.id())
                .stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Document " + id + " not found for " + owner.ref()));
    }

    private long count(String condition, Owner owner, Object value) {
        Long found = jdbc.queryForObject("select count(*) from dist_onboarding_document d where d.intermediary_id = ?"
                + " and d." + condition, Long.class, owner.id(), value);
        return found == null ? 0 : found;
    }

    private static Row map(ResultSet rs) throws SQLException {
        return new Row(rs.getLong("id"), rs.getString("intermediary_ref"), rs.getString("series_id"),
                rs.getInt("version_no"), rs.getString("document_type"), rs.getString("issuer"),
                rs.getString("reference_no"), rs.getObject("issue_date", LocalDate.class),
                rs.getObject("expiry_date", LocalDate.class), rs.getString("file_name"), rs.getString("content_type"),
                rs.getLong("size_bytes"), rs.getString("sha256"), rs.getString("storage_path"),
                rs.getObject("upload_id", Long.class), rs.getString("uploaded_by"),
                rs.getObject("uploaded_at", LocalDateTime.class), rs.getString("channel"),
                rs.getString("change_reason"), rs.getString("status"), rs.getString("scan_status"),
                rs.getString("decided_by"), rs.getObject("decided_at", LocalDateTime.class),
                rs.getString("decision_note"), rs.getObject("superseded_at", LocalDateTime.class));
    }

    private static String text(String value, String what, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.trim().length() > max) {
            throw new IllegalArgumentException("Keep " + what + " to " + max + " characters.");
        }
        return value.trim();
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

    private static String time(LocalDateTime value) {
        return value == null ? null : value.withNano(0).toString();
    }
}
