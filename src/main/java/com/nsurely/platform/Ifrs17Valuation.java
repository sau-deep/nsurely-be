package com.nsurely.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsurely.common.Money;
import com.nsurely.finance.Journal;
import com.nsurely.finance.Subledger;
import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.Events;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * FR-126–135: the labelled IFRS 17 building-block formula. It reads the premium and claim totals already in nsurely,
 * writes a versioned extract, submits BEL, risk adjustment and contractual service margin for a second person's
 * approval, and posts each non-zero amount to the subledger under the approved posting rules.
 */
@Service
public class Ifrs17Valuation {

    static final String BASIS = "Labelled IFRS 17 building blocks: BEL = 15% of claims + 40% of unearned premium;"
            + " RA = 6% of BEL; CSM = unearned premium minus BEL minus RA, floored at zero. Each amount posts.";

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final ActuarialResults actuarial;
    private final Subledger subledger;
    private final ObjectMapper json;

    public Ifrs17Valuation(JdbcTemplate jdbc, PlatformSecurityContext security, ActuarialResults actuarial,
            Subledger subledger, ObjectMapper json) {
        this.jdbc = jdbc;
        this.security = security;
        this.actuarial = actuarial;
        this.subledger = subledger;
        this.json = json;
    }

    @Transactional
    public Map<String, Object> run(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_METRIC");
        LocalDate valuation = com.nsurely.common.BusinessTime.today();
        if (body != null && body.hasNonNull("valuationDate") && !body.get("valuationDate").asText().isBlank()) {
            valuation = LocalDate.parse(body.get("valuationDate").asText());
        }
        BigDecimal premium = money("select coalesce(sum(amount), 0) from grp_invoice");
        BigDecimal claims = money("select coalesce(sum(approved_amount), 0) from grp_claim where claim_status in ('PAID', 'IN_PAYMENT')");
        BigDecimal upr = premium.multiply(new BigDecimal("0.50")).setScale(2, RoundingMode.HALF_UP);
        if (upr.signum() == 0) {
            upr = new BigDecimal("1000.00");
        }
        BigDecimal bel = claims.multiply(new BigDecimal("0.15")).add(upr.multiply(new BigDecimal("0.40")))
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal ra = bel.multiply(new BigDecimal("0.06")).setScale(2, RoundingMode.HALF_UP);
        BigDecimal csm = upr.subtract(bel).subtract(ra).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        String extractRef = writeExtract(user.getUsername(), valuation, upr, claims);
        Map<String, Object> belResult = actuarial.submit(result(extractRef, "IFRS17_BEL", valuation, "BEL", bel));
        Map<String, Object> raResult = actuarial.submit(result(extractRef, "IFRS17_RA", valuation, "RA", ra));
        Map<String, Object> csmResult = actuarial.submit(result(extractRef, "IFRS17_CSM", valuation, "CSM", csm));
        List<String> journals = new ArrayList<>();
        post(journals, Events.IFRS17_BEL_RECOGNISED, extractRef, valuation, bel, user.getUsername());
        post(journals, Events.IFRS17_RA_RECOGNISED, extractRef, valuation, ra, user.getUsername());
        post(journals, Events.IFRS17_CSM_RECOGNISED, extractRef, valuation, csm, user.getUsername());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("demo", true);
        out.put("posted", !journals.isEmpty());
        out.put("basis", BASIS);
        out.put("valuationDate", valuation.toString());
        out.put("extractRef", extractRef);
        out.put("unearnedPremium", upr);
        out.put("claims", claims);
        out.put("bel", bel);
        out.put("riskAdjustment", ra);
        out.put("csm", csm);
        out.put("results", java.util.List.of(belResult.get("ref"), raResult.get("ref"), csmResult.get("ref")));
        out.put("journals", journals);
        return out;
    }

    private void post(List<String> journals, String eventType, String extractRef, LocalDate valuation,
            BigDecimal amount, String actor) {
        ObjectNode data = json.createObjectNode();
        data.put("extractRef", extractRef);
        data.put("amount", amount.toPlainString());
        data.put("product", "ALL");
        subledger.post(new DomainEvent(eventType + ":" + extractRef, eventType, extractRef, extractRef,
                valuation.atStartOfDay(), data), actor).map(Journal::getRef).ifPresent(journals::add);
    }

    private JsonNode result(String extractRef, String type, LocalDate valuation, String measure, BigDecimal amount) {
        ObjectNode node = json.createObjectNode();
        node.put("extractRef", extractRef);
        node.put("resultType", type);
        node.put("valuationDate", valuation.toString());
        node.put("basis", BASIS);
        node.put("controlTotal", amount.toPlainString());
        ObjectNode line = node.putArray("lines").addObject();
        line.put("product", "ALL");
        line.put("measure", measure);
        line.put("amount", amount.toPlainString());
        return node;
    }

    private String writeExtract(String actor, LocalDate asOf, BigDecimal upr, BigDecimal claims) {
        Integer count = jdbc.queryForObject("select count(*) from rpt_extract_run", Integer.class);
        String ref = String.format("IFR-%05d", (count == null ? 0 : count) + 1);
        String checksum = sha256(asOf + "|" + upr.toPlainString() + "|" + claims.toPlainString());
        jdbc.update("insert into rpt_extract_run (record_ref, extract_type, as_of, record_count, control_total, checksum,"
                        + " run_by, run_at, schema_version, parameters) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ref, "IFRS17", asOf, 2, Money.of(upr.add(claims)), checksum, actor, LocalDateTime.now(), "ifrs17-demo-1",
                "valuationDate=" + asOf + ";engine=MOCK_IFRS17");
        return ref;
    }

    private BigDecimal money(String sql) {
        BigDecimal value = jdbc.queryForObject(sql, BigDecimal.class);
        return Money.of(value == null ? BigDecimal.ZERO : value);
    }

    private static String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
