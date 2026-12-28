package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/distribution")
public class DistributionController {

    private final DistributionService distribution;

    private final DistributionControls controls;
    private final CommissionSplits splits;
    private final CommissionOverrideRules overrides;
    private final CommissionRuleService rules;

    public DistributionController(DistributionService distribution, DistributionControls controls,
            CommissionSplits splits, CommissionOverrideRules overrides, CommissionRuleService rules) {
        this.rules = rules;
        this.distribution = distribution;
        this.controls = controls;
        this.splits = splits;
        this.overrides = overrides;
    }

    @PostMapping("/assignments/{id}/approve")
    public DistributionViews.AssignmentView approveTransfer(@PathVariable Long id) {
        return distribution.decideTransfer(id, true);
    }

    @PostMapping("/assignments/{id}/reject")
    public DistributionViews.AssignmentView rejectTransfer(@PathVariable Long id) {
        return distribution.decideTransfer(id, false);
    }

    @PostMapping("/statements/{ref}/approve")
    public DistributionViews.StatementView approveStatement(@PathVariable String ref) {
        return distribution.approveStatement(ref);
    }

    @GetMapping("/exceptions")
    public List<DistributionViews.ExceptionView> exceptions() {
        return controls.exceptions();
    }

    @PostMapping("/exceptions/{ref}/retry")
    public DistributionViews.ExceptionView retryException(@PathVariable String ref) {
        return controls.retry(ref);
    }

    /** {resolution} */
    @PostMapping("/exceptions/{ref}/resolve")
    public DistributionViews.ExceptionView resolveException(@PathVariable String ref, @RequestBody JsonNode body) {
        return controls.resolve(ref, body);
    }

    /** {reason} */
    @PostMapping("/commissions/{ref}/dispute")
    public DistributionViews.CommissionView dispute(@PathVariable String ref, @RequestBody JsonNode body) {
        return controls.dispute(ref, body);
    }

    /** {note} */
    @PostMapping("/commissions/{ref}/resolve-dispute")
    public DistributionViews.CommissionView resolveDispute(@PathVariable String ref, @RequestBody JsonNode body) {
        return controls.resolveDispute(ref, body);
    }

    @GetMapping("/payment-batches")
    public List<DistributionViews.PaymentBatchView> batches() {
        return controls.batches();
    }

    @PostMapping("/payment-batches")
    public DistributionViews.PaymentBatchView prepareBatch() {
        return controls.prepareBatch();
    }

    /** {paymentReference}: NS-22, the bank file reference the batch was released under. */
    @PostMapping("/payment-batches/{ref}/release")
    public DistributionViews.PaymentBatchView releaseBatch(@PathVariable String ref,
            @RequestBody(required = false) JsonNode body) {
        return controls.releaseBatch(ref, body);
    }

    @GetMapping("/agreements")
    public List<DistributionViews.AgreementView> agreements() {
        return controls.agreements();
    }

    /** {intermediaryRef, products?, channels?, clawbackMonths, bankName?, bankAccount?, bankBranch?, effectiveFrom?, note?} */
    @PostMapping("/agreements")
    public DistributionViews.AgreementView draftAgreement(@RequestBody JsonNode body) {
        return controls.draftAgreement(body);
    }

    @PostMapping("/agreements/{ref}/activate")
    public DistributionViews.AgreementView activateAgreement(@PathVariable String ref) {
        return controls.activateAgreement(ref);
    }

    @GetMapping("/intermediaries")
    public List<DistributionViews.IntermediaryView> intermediaries() {
        return distribution.intermediaries();
    }

    /** {name, type AGENT|BROKER, licenceNumber, appointmentExpiry, parentRef?, email?, mobile?} */
    @PostMapping("/intermediaries")
    public DistributionViews.IntermediaryView appoint(@RequestBody JsonNode body) {
        return distribution.appoint(body);
    }

    /** {status? ACTIVE|SUSPENDED|LAPSED, reason? (required to suspend or lapse), appointmentExpiry?, name?, ...} */
    @PutMapping("/intermediaries/{ref}")
    public DistributionViews.IntermediaryView updateIntermediary(@PathVariable String ref, @RequestBody JsonNode body) {
        return distribution.updateIntermediary(ref, body);
    }

    @GetMapping("/commission-rules")
    public List<DistributionViews.CommissionRuleView> rules() {
        return rules.rules();
    }

    /** NS-01: live products, and (for those who may propose or approve rules) configurations not on sale yet. */
    @GetMapping("/commission-rules/products")
    public List<DistributionViews.RuleProductOption> ruleProducts() {
        return rules.productOptions();
    }

    /** {note?}: NS-12, someone other than the maker approves. */
    @PostMapping("/commission-rules/{id}/approve")
    public DistributionViews.CommissionRuleView approveRule(@PathVariable Long id,
            @RequestBody(required = false) JsonNode body) {
        return rules.approve(id, body);
    }

    /** {note} */
    @PostMapping("/commission-rules/{id}/reject")
    public DistributionViews.CommissionRuleView rejectRule(@PathVariable Long id, @RequestBody JsonNode body) {
        return rules.reject(id, body);
    }

    /** {product | configRef, intermediaryType, initialRatePercent, renewalRatePercent, effectiveFrom?, reason?} */
    @PostMapping("/commission-rules")
    public DistributionViews.CommissionRuleView createRule(@RequestBody JsonNode body) {
        return rules.propose(body);
    }

    @GetMapping("/assignments")
    public List<DistributionViews.AssignmentView> assignments(@RequestParam(required = false) String policyRef,
            @RequestParam(required = false) String intermediaryRef) {
        return distribution.assignments(policyRef, intermediaryRef);
    }

    /** {policyRef, intermediaryRef, effectiveFrom?, reason?, exceptionReason? (NS-21: product not sold through intermediaries)} */
    @PostMapping("/assignments")
    public DistributionViews.AssignmentView assign(@RequestBody JsonNode body) {
        return distribution.assign(body);
    }

    /** NS-SH06-004: override rates earned up the intermediary hierarchy. */
    @GetMapping("/commission-override-rules")
    public List<DistributionViews.CommissionOverrideRuleView> overrideRules() {
        return overrides.rules();
    }

    /** {product, intermediaryType, tier, initialRatePercent, renewalRatePercent, effectiveFrom?} */
    @PostMapping("/commission-override-rules")
    public DistributionViews.CommissionOverrideRuleView createOverrideRule(@RequestBody JsonNode body) {
        return overrides.create(body);
    }

    /** NS-SH06-004: the commission split in force for a policy. */
    @GetMapping("/policies/{ref}/commission-splits")
    public java.util.List<java.util.Map<String, Object>> commissionSplits(@PathVariable String ref) {
        return splits.of(ref);
    }

    @PostMapping("/commission-splits")
    public java.util.List<java.util.Map<String, Object>> replaceCommissionSplits(@RequestBody JsonNode body) {
        return splits.replace(body);
    }

    @GetMapping("/commissions")
    public List<DistributionViews.CommissionView> commissions(@RequestParam(required = false) String intermediaryRef,
            @RequestParam(required = false) String policyRef, @RequestParam(required = false) String status) {
        return distribution.commissions(intermediaryRef, policyRef, status);
    }

    @GetMapping("/statements")
    public List<DistributionViews.StatementView> statements() {
        return distribution.statements();
    }

    /** {intermediaryRef} */
    @PostMapping("/statements")
    public DistributionViews.StatementView issueStatement(@RequestBody JsonNode body) {
        return distribution.issueStatement(body);
    }

    /** {paymentReference}: NS-22, the external reference; repeating it replays, another one is refused. */
    @PostMapping("/statements/{ref}/pay")
    public DistributionViews.StatementView payStatement(@PathVariable String ref,
            @RequestBody(required = false) JsonNode body) {
        return distribution.payStatement(ref, body);
    }
}
