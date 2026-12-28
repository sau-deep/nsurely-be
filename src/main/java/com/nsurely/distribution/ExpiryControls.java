package com.nsurely.distribution;

import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.BusinessTime;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.portfolio.DocumentCustody;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SCRUM-83: what expires on an agent or broker (licence, appointment, active agreement, onboarding documents), who is
 * told and what happens then.
 *
 * <ul>
 *   <li>An item is valid through its expiry date and expired from the day after.</li>
 *   <li>{@link #problem} reads the dates themselves, so new business stops at expiry whether or not the sweep ran.</li>
 *   <li>The sweep records the suspension and sends reminders. Anything that would replace an expired item calls
 *       {@link #suspendIfExpired} first, so a late sweep never lets an expiry pass without a suspension.</li>
 *   <li>Only {@link Reinstatements} lifts a suspension.</li>
 * </ul>
 */
@Service
public class ExpiryControls {

    private static final Logger LOG = LoggerFactory.getLogger(ExpiryControls.class);
    private static final String SYSTEM = "system";
    private static final int MAX_DAYS = 365;

    static final String LICENCE = "LICENCE";
    static final String APPOINTMENT = "APPOINTMENT";
    static final String AGREEMENT = "AGREEMENT";
    static final String DOCUMENT = "DOCUMENT";
    /** The onboarding document type that proves the licence. */
    static final String LICENCE_DOCUMENT = "Licence";

    /** One thing that expires. {@code suspends} is false for a document type configured only to be reminded about. */
    record Item(long intermediaryId, String kind, String key, String label, LocalDate expiresOn, boolean suspends) {

        boolean expiredOn(LocalDate day) {
            return expiresOn.isBefore(day);
        }
    }

    /** A row of the queue. {@code state}: EXPIRED, DUE_SOON or NOT_RECORDED (a licence with no expiry date on file). */
    public record ExpiryView(String intermediaryRef, String intermediaryName, String intermediaryType, String status,
            String kind, String item, LocalDate expiresOn, Long daysLeft, String state, String lastReminderAt) {
    }

    public record SettingsView(List<Integer> reminderDays, String updatedBy, String updatedAt) {
    }

    public record SweepView(int suspended, int reminders) {
    }

    private record Party(long id, String ref, String name, String type, String status, LocalDate licenceExpiry) {
    }

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final Outbox outbox;
    private final TransactionTemplate tx;
    private final Set<String> remindOnly;

    public ExpiryControls(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security, EvidenceChain audit, Outbox outbox,
            PlatformTransactionManager transactions,
            @Value("${nsurely.distribution.expiry-remind-only-documents:}") String remindOnly) {
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.audit = audit;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.remindOnly = Arrays.stream(remindOnly.split(",")).map(String::trim).filter(t -> !t.isEmpty())
                .collect(Collectors.toSet());
    }

    // ── the live check ───────────────────────────────────────────────────────────────────────────────

    /** Why expiry stops the intermediary taking new business on {@code day} (never judged before today), or null. */
    public String problem(String intermediaryRef, LocalDate day) {
        List<Long> id = jdbc.queryForList("select id from dist_intermediary where record_ref = ?", Long.class,
                intermediaryRef);
        return id.isEmpty() ? null : describe(expired(items(id.get(0)), day));
    }

    /** {@link #problem} for every intermediary with one, today. */
    Map<Long, String> problems() {
        return items(null).stream().collect(Collectors.groupingBy(Item::intermediaryId)).entrySet().stream()
                .filter(e -> !expired(e.getValue(), BusinessTime.today()).isEmpty())
                .collect(Collectors.toMap(Map.Entry::getKey, e -> describe(expired(e.getValue(), BusinessTime.today()))));
    }

    static List<Item> expired(List<Item> items, LocalDate day) {
        LocalDate today = BusinessTime.today();
        LocalDate on = day == null || day.isBefore(today) ? today : day;
        return items.stream().filter(i -> i.suspends() && i.expiredOn(on)).toList();
    }

    static String describe(List<Item> expired) {
        return expired.isEmpty() ? null : expired.stream().map(i -> i.label() + " expired on " + i.expiresOn())
                .collect(Collectors.joining("; "));
    }

    /** What is tracked now, for one intermediary or (null) all. A replaced document or agreement is not. */
    List<Item> items(Long intermediaryId) {
        List<Item> items = new ArrayList<>();
        Object[] args = intermediaryId == null ? new Object[0] : new Object[] {intermediaryId};
        jdbc.query("select id, licence_expiry, appointment_expiry from dist_intermediary"
                + (intermediaryId == null ? "" : " where id = ?"), rs -> {
                    long id = rs.getLong(1);
                    LocalDate licence = rs.getObject(2, LocalDate.class);
                    if (licence != null) {
                        items.add(new Item(id, LICENCE, LICENCE, "licence", licence, true));
                    }
                    items.add(new Item(id, APPOINTMENT, APPOINTMENT, "appointment", rs.getObject(3, LocalDate.class),
                            true));
                }, args);
        // As CommissionEventHandler.activeAgreement: the latest active version that has started.
        List<Object> agreementArgs = new ArrayList<>(List.of(Agreement.ACTIVE, BusinessTime.today()));
        agreementArgs.addAll(Arrays.asList(args));
        Set<Long> seen = new java.util.HashSet<>();
        jdbc.query("select intermediary_id, record_ref, expires_on from dist_agreement where status = ?"
                + " and effective_from <= ?" + (intermediaryId == null ? "" : " and intermediary_id = ?")
                + " order by version desc", rs -> {
                    LocalDate expires = rs.getObject(3, LocalDate.class);
                    if (seen.add(rs.getLong(1)) && expires != null) {
                        items.add(new Item(rs.getLong(1), AGREEMENT, AGREEMENT + ":" + rs.getString(2),
                                "agreement " + rs.getString(2), expires, true));
                    }
                }, agreementArgs.toArray());
        List<Object> documentArgs = new ArrayList<>(List.of(DocumentCustody.CURRENT));
        documentArgs.addAll(Arrays.asList(args));
        jdbc.query("select intermediary_id, series_id, document_type, expiry_date from dist_onboarding_document"
                + " where status = ? and expiry_date is not null"
                + (intermediaryId == null ? "" : " and intermediary_id = ?") + " order by id", rs -> {
                    long owner = rs.getLong(1);
                    String type = rs.getString(3);
                    LocalDate expires = rs.getObject(4, LocalDate.class);
                    // The licence document and the licence it proves are one expiry when their dates agree.
                    if (LICENCE_DOCUMENT.equals(type) && items.stream().anyMatch(i -> LICENCE.equals(i.kind())
                            && i.intermediaryId() == owner && i.expiresOn().equals(expires))) {
                        return;
                    }
                    items.add(new Item(owner, DOCUMENT, DOCUMENT + ":" + rs.getString(2),
                            "document \"" + type + "\"", expires, !remindOnly.contains(type)));
                }, documentArgs.toArray());
        return items;
    }

    // ── suspension ───────────────────────────────────────────────────────────────────────────────────

    /**
     * Suspends an active intermediary with an expired item, recording why. Joins the caller's transaction and takes
     * the intermediary's row lock. Call it before loading the intermediary as an entity.
     */
    @Transactional
    public boolean suspendIfExpired(String intermediaryRef) {
        Party party = lock(intermediaryRef);
        if (!Intermediary.ACTIVE.equals(party.status())) {
            return false;
        }
        LocalDate today = BusinessTime.today();
        String why = describe(expired(items(party.id()), today));
        if (why == null) {
            return false;
        }
        String reason = cut("Suspended automatically: " + why, 500);
        em.createQuery("update Intermediary i set i.status = :status, i.statusReason = :reason,"
                        + " i.suspensionCause = :cause, i.updatedBy = :by, i.updatedAt = :now where i.id = :id")
                .setParameter("status", Intermediary.SUSPENDED).setParameter("reason", reason)
                .setParameter("cause", Intermediary.EXPIRY).setParameter("by", SYSTEM)
                .setParameter("now", LocalDateTime.now()).setParameter("id", party.id()).executeUpdate();
        LocalDateTime now = stopped(party.id());
        audit.record(SYSTEM, "Intermediary suspended", "Intermediary", party.ref(), reason,
                new EvidenceChain.Detail("status=ACTIVE", "status=SUSPENDED", null));
        Map<String, Object> data = message(party);
        data.put("expiringItem", why);
        data.put("suspendedOn", today.toString());
        outbox.publish(Events.INTERMEDIARY_SUSPENDED, party.ref() + "@" + now, data, SYSTEM);
        return true;
    }

    /**
     * Records when the appointment was stopped. Always written and read with JDBC, as the document decision times it
     * is compared with are: Hibernate stores its times in UTC, these are on the server clock.
     */
    LocalDateTime stopped(Long intermediaryId) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("update dist_intermediary set suspended_at = ? where id = ?", now, intermediaryId);
        return now;
    }

    // ── the sweep ────────────────────────────────────────────────────────────────────────────────────

    /** Hourly, so the insurer's midnight is caught in any server zone and a missed run is made good by the next. */
    @Scheduled(cron = "${nsurely.distribution.expiry-cron:0 5 * * * *}")
    public void scheduled() {
        SweepView done = sweep();
        if (done.suspended() + done.reminders() > 0) {
            LOG.info("Intermediary expiries: {} suspended, {} reminders", done.suspended(), done.reminders());
        }
    }

    /** Runs the sweep now. */
    public SweepView runNow() {
        AppUser user = user("MANAGE_DISTRIBUTION");
        audit.record(user.getUsername(), "Expiry check run", "Intermediary", "ALL", "Run by hand");
        return sweep();
    }

    /** Each intermediary in its own transaction: one that fails is reported at the end and holds up no other. */
    private SweepView sweep() {
        int suspended = 0;
        int reminders = 0;
        List<String> failed = new ArrayList<>();
        for (String ref : jdbc.queryForList("select record_ref from dist_intermediary where status = ? order by id",
                String.class, Intermediary.ACTIVE)) {
            try {
                Integer sent = tx.execute(status -> suspendIfExpired(ref) ? -1 : remind(ref));
                if (sent != null && sent < 0) {
                    suspended++;
                } else {
                    reminders += sent == null ? 0 : sent;
                }
            } catch (RuntimeException e) {
                LOG.error("Expiry check of {} failed", ref, e);
                failed.add(ref);
            }
        }
        if (!failed.isEmpty()) {
            throw new IllegalStateException("The expiry check failed for " + String.join(", ", failed) + ".");
        }
        return new SweepView(suspended, reminders);
    }

    /**
     * One reminder per item, expiry date and interval. Only the interval now reached is sent: a sweep that was down
     * for weeks sends one reminder, not one for every interval it missed.
     */
    private int remind(String ref) {
        Party party = lock(ref);
        if (!Intermediary.ACTIVE.equals(party.status())) {
            return 0;
        }
        LocalDate today = BusinessTime.today();
        List<Integer> intervals = reminderDays();
        int sent = 0;
        for (Item item : items(party.id())) {
            long left = ChronoUnit.DAYS.between(today, item.expiresOn());
            Integer reached = left < 0 ? null
                    : intervals.stream().filter(d -> d >= left).min(Comparator.naturalOrder()).orElse(null);
            if (reached == null) {
                continue;
            }
            Long earlier = jdbc.queryForObject("select count(*) from dist_expiry_notice where intermediary_id = ?"
                    + " and item_key = ? and expires_on = ? and days_before <= ?", Long.class, party.id(), item.key(),
                    item.expiresOn(), reached);
            if (earlier != null && earlier > 0) {
                continue;
            }
            jdbc.update("insert into dist_expiry_notice (intermediary_id, item_key, expires_on, days_before, sent_at)"
                    + " values (?, ?, ?, ?, ?)", party.id(), item.key(), item.expiresOn(), reached,
                    LocalDateTime.now());
            Map<String, Object> data = message(party);
            data.put("expiringItem", item.label());
            data.put("expiresOn", item.expiresOn().toString());
            outbox.publish(Events.INTERMEDIARY_EXPIRY_REMINDER, party.ref() + "@" + item.expiresOn() + "-" + reached,
                    data, SYSTEM);
            audit.record(SYSTEM, "Expiry reminder sent", "Intermediary", party.ref(), "The " + item.label()
                    + " expires on " + item.expiresOn() + " (" + reached + "-day reminder)");
            sent++;
        }
        return sent;
    }

    // ── the queue and its settings ───────────────────────────────────────────────────────────────────

    /** Expired and soon to expire (within {@code days}, by default the longest reminder interval), soonest first. */
    @Transactional(readOnly = true)
    public List<ExpiryView> queue(Integer days) {
        user("READ_DISTRIBUTION");
        if (days != null && (days < 0 || days > MAX_DAYS)) {
            throw new IllegalArgumentException("days is a number from 0 to " + MAX_DAYS + ".");
        }
        int window = days != null ? days : reminderDays().get(0);
        LocalDate today = BusinessTime.today();
        Map<Long, Party> parties = jdbc.query("select * from dist_intermediary order by name", (rs, n) -> party(rs))
                .stream().collect(Collectors.toMap(Party::id, p -> p, (a, b) -> a, LinkedHashMap::new));
        Map<String, LocalDateTime> reminded = new LinkedHashMap<>();
        jdbc.query("select intermediary_id, item_key, expires_on, max(sent_at) from dist_expiry_notice"
                + " group by intermediary_id, item_key, expires_on", rs -> {
                    reminded.put(rs.getLong(1) + "|" + rs.getString(2) + "|" + rs.getObject(3, LocalDate.class),
                            rs.getObject(4, LocalDateTime.class));
                });
        List<ExpiryView> rows = new ArrayList<>();
        for (Item item : items(null)) {
            Party p = parties.get(item.intermediaryId());
            long left = ChronoUnit.DAYS.between(today, item.expiresOn());
            if (p == null || left > window) {
                continue;
            }
            LocalDateTime last = reminded.get(p.id() + "|" + item.key() + "|" + item.expiresOn());
            rows.add(new ExpiryView(p.ref(), p.name(), p.type(), p.status(), item.kind(), item.label(),
                    item.expiresOn(), left, left < 0 ? "EXPIRED" : "DUE_SOON",
                    last == null ? null : last.withNano(0).toString()));
        }
        rows.sort(Comparator.comparing(ExpiryView::expiresOn).thenComparing(ExpiryView::intermediaryName));
        // A licence with no date cannot be tracked, so it is shown as work rather than passed over.
        parties.values().stream().filter(p -> p.licenceExpiry() == null).forEach(p -> rows.add(new ExpiryView(p.ref(),
                p.name(), p.type(), p.status(), LICENCE, "licence", null, null, "NOT_RECORDED", null)));
        return rows;
    }

    @Transactional(readOnly = true)
    public SettingsView settings() {
        user("READ_DISTRIBUTION");
        return readSettings();
    }

    /** Sets how many days before an expiry reminders go out. */
    @Transactional
    public SettingsView changeSettings(List<Integer> reminderDays) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        if (reminderDays == null || reminderDays.isEmpty() || reminderDays.size() > 10
                || reminderDays.stream().anyMatch(d -> d == null || d < 1 || d > MAX_DAYS)) {
            throw new IllegalArgumentException("Give 1 to 10 reminder intervals, each from 1 to " + MAX_DAYS + " days.");
        }
        String before = csv(reminderDays());
        String after = csv(reminderDays);
        jdbc.update("update dist_expiry_setting set reminder_days = ?, updated_by = ?, updated_at = ? where id = 1",
                after, user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Expiry reminder intervals changed", "Expiry settings", "1",
                "Days before expiry", new EvidenceChain.Detail(before, after, null));
        return readSettings();
    }

    private SettingsView readSettings() {
        return jdbc.queryForObject("select reminder_days, updated_by, updated_at from dist_expiry_setting where id = 1",
                (rs, n) -> new SettingsView(days(rs.getString(1)), rs.getString(2),
                        rs.getObject(3, LocalDateTime.class).withNano(0).toString()));
    }

    /** Longest first. */
    private List<Integer> reminderDays() {
        return readSettings().reminderDays();
    }

    private static List<Integer> days(String csv) {
        return Arrays.stream(csv.split(",")).map(String::trim).map(Integer::valueOf).toList();
    }

    private static String csv(List<Integer> days) {
        return new TreeSet<>(days).descendingSet().stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────────

    private Party lock(String ref) {
        return jdbc.query("select * from dist_intermediary where record_ref = ? for update", (rs, n) -> party(rs), ref)
                .stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Intermediary " + ref + " not found"));
    }

    private static Party party(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Party(rs.getLong("id"), rs.getString("record_ref"), rs.getString("name"),
                rs.getString("intermediary_type"), rs.getString("status"),
                rs.getObject("licence_expiry", LocalDate.class));
    }

    private static Map<String, Object> message(Party party) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("intermediaryRef", party.ref());
        data.put("intermediaryName", party.name());
        return data;
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    static String cut(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }
}
