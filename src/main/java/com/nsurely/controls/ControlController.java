package com.nsurely.controls;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /admin/controls} (spec 12 §3.3): state, value, who changed it, when and why. Read with READ_CONTROL
 * (controls.read); change with UPDATE_CONTROL (controls.write, granted to no role by default — C-10).
 */
@RestController
@RequestMapping("/admin/controls")
public class ControlController {

    private final ControlService controls;
    private final StpMonitor stp;
    private final PlatformSecurityContext security;

    public ControlController(ControlService controls, StpMonitor stp, PlatformSecurityContext security) {
        this.controls = controls;
        this.stp = stp;
        this.security = security;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<ControlView> list() {
        security.authenticatedUser().validateHasPermissionTo("READ_CONTROL");
        Map<Long, String> names = controls.usernames();
        return controls.all().stream().map(row -> view(row, names)).toList();
    }

    @GetMapping("/stp-dashboard")
    public StpMonitor.Dashboard stpDashboard() {
        security.authenticatedUser().validateHasPermissionTo("READ_CONTROL");
        return stp.dashboard();
    }

    @GetMapping("/stp-policies")
    @Transactional(readOnly = true)
    public List<StpPolicyView> stpPolicies() {
        security.authenticatedUser().validateHasPermissionTo("READ_CONTROL");
        Map<Long, ProductStpPolicy> byProduct = controls.stpPolicies().stream()
                .collect(Collectors.toMap(ProductStpPolicy::getProductId, p -> p));
        return controls.products().stream()
                .map(row -> {
                    ProductStpPolicy policy = byProduct.get((Long) row[0]);
                    return policy == null
                            ? new StpPolicyView((Long) row[0], (String) row[1], false, true, null, true, null)
                            : new StpPolicyView((Long) row[0], (String) row[1], true, policy.isStpEnabled(),
                                    policy.getStpCeiling(), policy.isRequiresVerifiedPayout(),
                                    policy.getMaxClaimsPerPolicyPerYear());
                })
                .toList();
    }

    /** Product-level STP override (C-15): {stpEnabled, stpCeiling (null inherits), requiresVerifiedPayout, maxClaimsPerPolicyPerYear}. */
    @PutMapping("/stp-policies/{productId}")
    @Transactional
    public StpPolicyView setStpPolicy(@PathVariable Long productId, @RequestBody JsonNode body) {
        security.authenticatedUser().validateHasPermissionTo("UPDATE_CONTROL");
        ControlService.StpSave saved = controls.saveStpPolicy(productId, body);
        ProductStpPolicy policy = saved.policy();
        return new StpPolicyView(productId, saved.productName(), true, policy.isStpEnabled(), policy.getStpCeiling(),
                policy.isRequiresVerifiedPayout(), policy.getMaxClaimsPerPolicyPerYear());
    }

    @GetMapping("/{key}/history")
    @Transactional(readOnly = true)
    public List<HistoryView> history(@PathVariable String key) {
        security.authenticatedUser().validateHasPermissionTo("READ_CONTROL");
        Map<Long, String> names = controls.usernames();
        return controls.history(key).stream()
                .map(h -> new HistoryView(h.getChangedAt(), names.getOrDefault(h.getChangedBy(), "#" + h.getChangedBy()),
                        h.getPreviousEnabled(), h.getNewEnabled(), h.getPreviousValue(), h.getNewValue(), h.getReason()))
                .toList();
    }

    /** {enabled?, numericValue?, reason}. */
    @PutMapping("/{key}")
    @Transactional
    public ControlView change(@PathVariable String key, @RequestBody JsonNode body) {
        Boolean enabled = body.hasNonNull("enabled") ? body.get("enabled").asBoolean() : null;
        BigDecimal value = null;
        if (body.hasNonNull("numericValue")) {
            try {
                value = new BigDecimal(body.get("numericValue").asText().trim());
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("numericValue must be a number");
            }
        }
        String reason = body.hasNonNull("reason") ? body.get("reason").asText() : null;
        OperationalControl changed = controls.change(key, enabled, value, reason, security.authenticatedUser());
        return view(changed, controls.usernames());
    }

    private static ControlView view(OperationalControl row, Map<Long, String> names) {
        return new ControlView(row.getControlKey(), row.getName(), row.getDescription(), row.getControlType(),
                row.isEnabled(), row.getNumericValue(), row.getFailMode(), row.getMinValue(), row.getMaxValue(),
                row.isRequiresReason(),
                row.getLastChangedBy() == null ? null : names.getOrDefault(row.getLastChangedBy(), "#" + row.getLastChangedBy()),
                row.getLastChangedAt(), row.getLastChangeReason());
    }

    public record ControlView(
            String key,
            String name,
            String description,
            String type,
            boolean enabled,
            BigDecimal numericValue,
            String failMode,
            BigDecimal minValue,
            BigDecimal maxValue,
            boolean requiresReason,
            String lastChangedBy,
            LocalDateTime lastChangedAt,
            String lastChangeReason) {
    }

    public record HistoryView(LocalDateTime changedAt, String changedBy, Boolean previousEnabled, Boolean newEnabled,
            BigDecimal previousValue, BigDecimal newValue, String reason) {
    }

    public record StpPolicyView(Long productId, String product, boolean overridden, boolean stpEnabled,
            BigDecimal stpCeiling, boolean requiresVerifiedPayout, Integer maxClaimsPerPolicyPerYear) {
    }
}
