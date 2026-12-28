package com.nsurely.investment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.MoneyRounding;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * FR-226 to FR-235: investment (unit-linked) administration.
 *
 * <ul>
 *   <li>Funds with their risk class and charges; daily unit prices (bid and offer) published by one person and
 *       approved by another before they are used. Market prices come from the asset manager (an external feed); the
 *       MOCK feed generates a plausible price series until it is connected.</li>
 *   <li>A policy's allocation: the percentage of each premium invested in each fund (adding up to 100), changed by an
 *       instruction that records who gave it.</li>
 *   <li>Premium allocation: a premium received for an invested policy buys units at the offer price of the day (after
 *       the fund's allocation charge); a redemption sells at the bid price; a switch sells one fund and buys another the
 *       same day. Every unit movement is a transaction with its price, and units are held to 4 decimal places.</li>
 *   <li>Valuation and statement: units held × the latest approved bid price, with the transactions in a period.</li>
 * </ul>
 */
@Service
public class InvestmentService {

    static final int UNIT_SCALE = 4;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final Outbox outbox;

    public InvestmentService(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit, Outbox outbox) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.outbox = outbox;
    }

    // ── funds and prices ──────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> funds() {
        user("READ_POLICY");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> f : jdbc.queryForList("select * from inv_fund order by code")) {
            Map<String, Object> v = camel(f);
            v.put("latestPrice", latestPrice(String.valueOf(col(f, "code"))));
            out.add(v);
        }
        return out;
    }

    /** {code, name, riskClass, allocationChargePercent, managementFeePercent} */
    @Transactional
    public Map<String, Object> saveFund(JsonNode body) {
        AppUser user = user("UPDATE_PRODUCT");
        String code = required(body, "code").toUpperCase(Locale.ROOT);
        jdbc.update("delete from inv_fund where code = ?", code);
        jdbc.update("insert into inv_fund (code, name, risk_class, allocation_charge_percent, management_fee_percent,"
                        + " status, updated_by, updated_at) values (?, ?, ?, ?, ?, 'OPEN', ?, ?)", code,
                required(body, "name"), required(body, "riskClass"), decimal(body, "allocationChargePercent"),
                decimal(body, "managementFeePercent"), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Fund saved", "Fund", code, null);
        return Map.of("funds", funds());
    }

    /** {fundCode, priceDate, bid, offer}: proposes a price; another person approves it before use. */
    @Transactional
    public Map<String, Object> proposePrice(JsonNode body) {
        AppUser user = user("UPDATE_PRODUCT");
        String fund = fund(required(body, "fundCode"));
        LocalDate date = LocalDate.parse(required(body, "priceDate"));
        BigDecimal bid = new BigDecimal(required(body, "bid"));
        BigDecimal offer = new BigDecimal(required(body, "offer"));
        if (bid.signum() <= 0 || offer.compareTo(bid) < 0) {
            throw new InvalidFieldException("offer", "Prices are above zero and the offer is not below the bid.");
        }
        insertPrice(fund, date, bid, offer, "MANUAL", user.getUsername());
        return Map.of("prices", prices(fund));
    }

    /** {fundCode, from, days}: the MOCK asset-manager feed: a price series for the days (proposed, not approved). */
    @Transactional
    public Map<String, Object> mockPriceFeed(JsonNode body) {
        AppUser user = user("UPDATE_PRODUCT");
        String fund = fund(required(body, "fundCode"));
        LocalDate from = LocalDate.parse(required(body, "from"));
        int days = Math.min(366, Math.max(1, body.path("days").asInt(5)));
        Map<String, Object> last = latestPrice(fund);
        BigDecimal bid = last == null ? BigDecimal.ONE : new BigDecimal(String.valueOf(last.get("bid")));
        Random r = new Random(fund.hashCode() + from.toEpochDay());
        for (int i = 0; i < days; i++) {
            bid = bid.multiply(BigDecimal.ONE.add(BigDecimal.valueOf((r.nextGaussian() * 0.6 + 0.03) / 100)))
                    .setScale(6, RoundingMode.HALF_UP);
            insertPrice(fund, from.plusDays(i), bid, bid.multiply(new BigDecimal("1.05")).setScale(6,
                    RoundingMode.HALF_UP), "MOCK_FEED", user.getUsername());
        }
        return Map.of("prices", prices(fund));
    }

    @Transactional
    public Map<String, Object> approvePrice(long id) {
        AppUser user = user("ACTIVATE_PRODUCT");
        List<Map<String, Object>> rows = jdbc.queryForList("select * from inv_unit_price where id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Price " + id + " not found");
        }
        Map<String, Object> p = rows.get(0);
        if (!"PROPOSED".equals(col(p, "status"))) {
            throw new ConflictException("Price " + id + " is already " + col(p, "status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(col(p, "proposed_by")))) {
            throw new NoAuthorizationException("You proposed this price, so someone else approves it.");
        }
        jdbc.update("update inv_unit_price set status = 'APPROVED', approved_by = ?, approved_at = ? where id = ?",
                user.getUsername(), LocalDateTime.now(), id);
        audit.record(user.getUsername(), "Unit price approved", "Fund", String.valueOf(col(p, "fund_code")),
                col(p, "price_date") + " bid " + col(p, "bid"));
        return Map.of("prices", prices(String.valueOf(col(p, "fund_code"))));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> prices(String fund) {
        return jdbc.queryForList("select * from inv_unit_price where fund_code = ? order by price_date desc, id desc",
                fund).stream().map(InvestmentService::camel).toList();
    }

    // ── allocation, premiums, switches, redemptions ──────────────────────────────────────────────

    /** {allocations: [{fundCode, percent}], instructedBy}: the policy's investment allocation (adds up to 100). */
    @Transactional
    public Map<String, Object> setAllocation(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        policy(policyRef);
        JsonNode list = body == null ? null : body.get("allocations");
        if (list == null || !list.isArray() || list.isEmpty()) {
            throw new InvalidFieldException("allocations", "Give the funds and their percentages.");
        }
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode a : list) {
            fund(a.path("fundCode").asText());
            total = total.add(new BigDecimal(a.path("percent").asText("0")));
        }
        if (total.compareTo(HUNDRED) != 0) {
            throw new InvalidFieldException("allocations", "The percentages must add up to 100; they add up to "
                    + total.stripTrailingZeros().toPlainString() + ".");
        }
        jdbc.update("delete from inv_allocation where policy_ref = ?", policyRef);
        for (JsonNode a : list) {
            jdbc.update("insert into inv_allocation (policy_ref, fund_code, percent, instructed_by, updated_by, updated_at)"
                            + " values (?, ?, ?, ?, ?, ?)", policyRef, a.path("fundCode").asText().toUpperCase(Locale.ROOT),
                    new BigDecimal(a.path("percent").asText()), text(body, "instructedBy"), user.getUsername(),
                    LocalDateTime.now());
        }
        audit.record(user.getUsername(), "Investment allocation set", "Policy", policyRef, list.toString());
        return statement(policyRef, null, null);
    }

    /**
     * Invests a premium for a policy that has an allocation: the amount after each fund's allocation charge buys units
     * at the latest approved offer price on or before the date. Idempotent on the receipt reference.
     */
    @Transactional
    public List<Map<String, Object>> allocatePremium(String policyRef, BigDecimal amount, LocalDate on, String receiptRef,
            String actor) {
        List<Map<String, Object>> allocations = jdbc.queryForList("select * from inv_allocation where policy_ref = ?",
                policyRef);
        if (allocations.isEmpty() || amount == null || amount.signum() <= 0) {
            return List.of();
        }
        Integer done = jdbc.queryForObject("select count(*) from inv_transaction where source_ref = ?", Integer.class,
                receiptRef);
        if (done != null && done > 0) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : allocations) {
            String fund = String.valueOf(col(a, "fund_code"));
            BigDecimal share = amount.multiply(new BigDecimal(String.valueOf(col(a, "percent")))).divide(HUNDRED, 10,
                    RoundingMode.HALF_UP);
            BigDecimal charge = fundCharge(fund);
            BigDecimal invested = share.multiply(HUNDRED.subtract(charge)).divide(HUNDRED, 10, RoundingMode.HALF_UP);
            Map<String, Object> price = priceOn(fund, on);
            BigDecimal offer = new BigDecimal(String.valueOf(price.get("offer")));
            BigDecimal units = invested.divide(offer, UNIT_SCALE, RoundingMode.DOWN);
            out.add(transaction(policyRef, fund, "ALLOCATION", units, offer, MoneyRounding.round(share), on, receiptRef,
                    actor));
        }
        return out;
    }

    /** {fromFund, toFund, units?, percent?}: sells units of one fund at bid and buys another at offer, same day. */
    @Transactional
    public Map<String, Object> switchFunds(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        String from = fund(required(body, "fromFund"));
        String to = fund(required(body, "toFund"));
        if (from.equals(to)) {
            throw new InvalidFieldException("toFund", "Switch to a different fund.");
        }
        LocalDate today = com.nsurely.common.BusinessTime.today();
        BigDecimal held = units(policyRef, from);
        BigDecimal units = text(body, "units") != null ? new BigDecimal(text(body, "units"))
                : held.multiply(new BigDecimal(text(body, "percent") == null ? "100" : text(body, "percent")))
                        .divide(HUNDRED, UNIT_SCALE, RoundingMode.DOWN);
        if (units.signum() <= 0 || units.compareTo(held) > 0) {
            throw new InvalidFieldException("units", "The policy holds " + held.toPlainString() + " units of " + from
                    + ".");
        }
        BigDecimal bid = new BigDecimal(String.valueOf(priceOn(from, today).get("bid")));
        BigDecimal proceeds = units.multiply(bid);
        String ref = "SW-" + policyRef + "-" + System.nanoTime();
        transaction(policyRef, from, "SWITCH_OUT", units.negate(), bid, MoneyRounding.round(proceeds), today, ref,
                user.getUsername());
        BigDecimal offer = new BigDecimal(String.valueOf(priceOn(to, today).get("offer")));
        transaction(policyRef, to, "SWITCH_IN", proceeds.divide(offer, UNIT_SCALE, RoundingMode.DOWN), offer,
                MoneyRounding.round(proceeds), today, ref, user.getUsername());
        audit.record(user.getUsername(), "Fund switch", "Policy", policyRef, units + " " + from + " → " + to);
        return statement(policyRef, null, null);
    }

    /** {fundCode, units, reason}: sells units at bid; the proceeds are published for payment. */
    @Transactional
    public Map<String, Object> redeem(String policyRef, JsonNode body) {
        AppUser user = user("APPROVE_BENEFIT");
        String fund = fund(required(body, "fundCode"));
        BigDecimal units = new BigDecimal(required(body, "units"));
        BigDecimal held = units(policyRef, fund);
        if (units.signum() <= 0 || units.compareTo(held) > 0) {
            throw new InvalidFieldException("units", "The policy holds " + held.toPlainString() + " units of " + fund
                    + ".");
        }
        LocalDate today = com.nsurely.common.BusinessTime.today();
        BigDecimal bid = new BigDecimal(String.valueOf(priceOn(fund, today).get("bid")));
        BigDecimal proceeds = MoneyRounding.round(units.multiply(bid));
        String ref = "RD-" + policyRef + "-" + System.nanoTime();
        transaction(policyRef, fund, "REDEMPTION", units.negate(), bid, proceeds, today, ref, user.getUsername());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", policyRef);
        data.put("benefitRef", ref);
        data.put("benefitType", "UNIT_REDEMPTION");
        data.put("amount", proceeds.toPlainString());
        data.put("paymentReference", ref);
        outbox.publish(Events.BENEFIT_PAID, ref, data, user.getUsername());
        audit.record(user.getUsername(), "Units redeemed", "Policy", policyRef, units + " " + fund + " = " + proceeds
                + ": " + required(body, "reason"));
        return statement(policyRef, null, null);
    }

    /** The valuation now and the transactions in the period (all when no dates). */
    @Transactional(readOnly = true)
    public Map<String, Object> statement(String policyRef, String from, String to) {
        user("READ_POLICY");
        policy(policyRef);
        List<Map<String, Object>> holdings = new ArrayList<>();
        BigDecimal value = BigDecimal.ZERO;
        for (Map<String, Object> h : jdbc.queryForList("select fund_code, sum(units) units from inv_transaction where"
                + " policy_ref = ? group by fund_code order by fund_code", policyRef)) {
            String fund = String.valueOf(col(h, "fund_code"));
            BigDecimal units = new BigDecimal(String.valueOf(col(h, "units")));
            Map<String, Object> price = latestPrice(fund);
            BigDecimal bid = price == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(price.get("bid")));
            BigDecimal v = MoneyRounding.round(units.multiply(bid));
            value = value.add(v);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("fundCode", fund);
            row.put("units", units.setScale(UNIT_SCALE, RoundingMode.DOWN));
            row.put("bid", bid);
            row.put("priceDate", price == null ? null : price.get("priceDate"));
            row.put("value", v);
            holdings.add(row);
        }
        LocalDate start = from == null ? LocalDate.of(1900, 1, 1) : LocalDate.parse(from);
        LocalDate end = to == null ? LocalDate.of(9999, 12, 31) : LocalDate.parse(to);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policyRef", policyRef);
        out.put("allocations", jdbc.queryForList("select fund_code, percent, instructed_by from inv_allocation where"
                + " policy_ref = ?", policyRef).stream().map(InvestmentService::camel).toList());
        out.put("holdings", holdings);
        out.put("totalValue", value);
        out.put("transactions", jdbc.queryForList("select * from inv_transaction where policy_ref = ? and trade_date"
                + " between ? and ? order by trade_date, id", policyRef, start, end).stream()
                .map(InvestmentService::camel).toList());
        return out;
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> transaction(String policyRef, String fund, String type, BigDecimal units,
            BigDecimal price, BigDecimal amount, LocalDate on, String sourceRef, String actor) {
        jdbc.update("insert into inv_transaction (policy_ref, fund_code, txn_type, units, unit_price, amount, trade_date,"
                        + " source_ref, created_by, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", policyRef, fund, type,
                units, price, amount, on, sourceRef, actor, LocalDateTime.now());
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("fundCode", fund);
        v.put("type", type);
        v.put("units", units);
        v.put("price", price);
        v.put("amount", amount);
        return v;
    }

    private BigDecimal units(String policyRef, String fund) {
        BigDecimal u = jdbc.queryForObject("select coalesce(sum(units), 0) from inv_transaction where policy_ref = ? and"
                + " fund_code = ?", BigDecimal.class, policyRef, fund);
        return u == null ? BigDecimal.ZERO : u;
    }

    private BigDecimal fundCharge(String fund) {
        BigDecimal c = jdbc.queryForObject("select allocation_charge_percent from inv_fund where code = ?",
                BigDecimal.class, fund);
        return c == null ? BigDecimal.ZERO : c;
    }

    private Map<String, Object> priceOn(String fund, LocalDate on) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from inv_unit_price where fund_code = ? and status ="
                + " 'APPROVED' and price_date <= ? order by price_date desc, id desc", fund, on);
        if (rows.isEmpty()) {
            throw new ConflictException("Fund " + fund + " has no approved price on or before " + on + ".");
        }
        return camel(rows.get(0));
    }

    private Map<String, Object> latestPrice(String fund) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from inv_unit_price where fund_code = ? and status ="
                + " 'APPROVED' order by price_date desc, id desc", fund);
        return rows.isEmpty() ? null : camel(rows.get(0));
    }

    private void insertPrice(String fund, LocalDate date, BigDecimal bid, BigDecimal offer, String source,
            String actor) {
        jdbc.update("insert into inv_unit_price (fund_code, price_date, bid, offer, source, status, proposed_by,"
                + " proposed_at) values (?, ?, ?, ?, ?, 'PROPOSED', ?, ?)", fund, date, bid, offer, source, actor,
                LocalDateTime.now());
    }

    private String fund(String code) {
        String c = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        Integer n = jdbc.queryForObject("select count(*) from inv_fund where code = ?", Integer.class, c);
        if (n == null || n == 0) {
            throw new NotFoundException("Fund " + code + " not found");
        }
        return c;
    }

    private void policy(String ref) {
        Integer n = jdbc.queryForObject("select count(*) from ins_policy where record_ref = ?", Integer.class, ref);
        if (n == null || n == 0) {
            throw new NotFoundException("Policy " + ref + " not found");
        }
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    static Map<String, Object> camel(Map<String, Object> row) {
        return com.nsurely.portfolio.ProductControlsSupport.camel(row);
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static BigDecimal decimal(JsonNode body, String field) {
        String v = text(body, field);
        return v == null ? BigDecimal.ZERO : new BigDecimal(v);
    }

    private static String required(JsonNode body, String field) {
        String v = text(body, field);
        if (v == null) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }
}
