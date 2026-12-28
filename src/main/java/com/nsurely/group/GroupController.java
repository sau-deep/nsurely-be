package com.nsurely.group;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Group administration GL01-GL05: schemes, categories, census, member underwriting and scheme billing. */
@RestController
@RequestMapping("/group")
public class GroupController {

    private final GroupSchemeService schemes;
    private final CensusService census;
    private final SchemeBillingService billing;
    private final GroupClaimService claims;
    private final SponsorAccountService account;

    public GroupController(GroupSchemeService schemes, CensusService census, SchemeBillingService billing,
            GroupClaimService claims, SponsorAccountService account) {
        this.schemes = schemes;
        this.census = census;
        this.billing = billing;
        this.claims = claims;
        this.account = account;
    }

    // ── renewal (GL05, NS-GL05-005/006, AT-GL05-03) ───────────────────────────────────────────────

    private GroupRehabilitation rehabilitation;

    @org.springframework.beans.factory.annotation.Autowired
    void rehabilitationService(GroupRehabilitation rehabilitation) {
        this.rehabilitation = rehabilitation;
    }

    private SchemeRenewalService renewals;

    @org.springframework.beans.factory.annotation.Autowired
    void renewalService(SchemeRenewalService renewals) {
        this.renewals = renewals;
    }

    @GetMapping("/schemes/{ref}/renewals")
    public List<java.util.Map<String, Object>> renewals(@PathVariable String ref) {
        return renewals.renewals(ref);
    }

    /** {note?}: prepares the renewal (review of census and claims experience) with quotation version 1. */
    @PostMapping("/schemes/{ref}/renewals")
    public java.util.Map<String, Object> prepareRenewal(@PathVariable String ref,
            @RequestBody(required = false) JsonNode body) {
        return renewals.prepare(ref, body);
    }

    /** {rateChangePercent?, terms?[{category, ratePerMille?, freeCoverLimit?, cessationAge?}], note} */
    @PostMapping("/renewals/{ref}/versions")
    public java.util.Map<String, Object> negotiateRenewal(@PathVariable String ref, @RequestBody JsonNode body) {
        return renewals.negotiate(ref, body);
    }

    /** {version?, sponsorReference, note, nextStartDate?, gapReason?} */
    @PostMapping("/renewals/{ref}/acceptance")
    public java.util.Map<String, Object> acceptRenewal(@PathVariable String ref, @RequestBody JsonNode body) {
        return renewals.accept(ref, body);
    }

    /** {note}: a second person approves and the scheme renews. */
    @PostMapping("/renewals/{ref}/approval")
    public java.util.Map<String, Object> approveRenewal(@PathVariable String ref, @RequestBody JsonNode body) {
        return renewals.approve(ref, body);
    }

    // ── sponsor account (GL05, NS-GL05-003/004, AT-GL05-02) ────────────────────────────────────────

    @GetMapping("/schemes/{ref}/sponsor-account")
    public java.util.Map<String, Object> sponsorAccount(@PathVariable String ref) {
        return account.account(ref);
    }

    /** {reference, amount, receivedDate?, rule OLDEST_FIRST|INVOICES|MEMBERS, invoices?, members?, note?} */
    @PostMapping("/schemes/{ref}/sponsor-payments")
    public java.util.Map<String, Object> sponsorPayment(@PathVariable String ref, @RequestBody JsonNode body) {
        return account.pay(ref, body);
    }

    /** {invoiceRef, amount?}: allocates held (unallocated) sponsor money or credit to an invoice. */
    @PostMapping("/sponsor-payments/{ref}/allocations")
    public java.util.Map<String, Object> allocateHeld(@PathVariable String ref, @RequestBody JsonNode body) {
        return account.allocateHeld(ref, body);
    }

    @GetMapping("/billing-exceptions")
    public List<java.util.Map<String, Object>> billingExceptions(
            @org.springframework.web.bind.annotation.RequestParam(required = false) String status) {
        return account.exceptions(status);
    }

    /** {note} */
    @PostMapping("/billing-exceptions/{id}/resolution")
    public java.util.Map<String, Object> resolveBillingException(@PathVariable Long id, @RequestBody JsonNode body) {
        return account.resolveException(id, body);
    }

    /** {note}: proposes a lapse for non-payment after the grace period (escalates instead if disputes are open). */
    @PostMapping("/schemes/{ref}/lapse")
    public java.util.Map<String, Object> proposeLapse(@PathVariable String ref, @RequestBody JsonNode body) {
        return account.proposeLapse(ref, body);
    }

    /** {approve, note}: decided by someone other than the proposer. */
    @PostMapping("/scheme-lapses/{ref}/decision")
    public java.util.Map<String, Object> decideLapse(@PathVariable String ref, @RequestBody JsonNode body) {
        return account.decideLapse(ref, body);
    }

    @GetMapping("/schemes")
    public List<GroupViews.SchemeView> schemes() {
        return schemes.schemes();
    }

    @GetMapping("/schemes/{ref}")
    public GroupViews.SchemeDetailView scheme(@PathVariable String ref) {
        return schemes.scheme(ref);
    }

    @PostMapping("/schemes")
    public GroupViews.SchemeDetailView createScheme(@RequestBody JsonNode body) {
        return schemes.createScheme(body);
    }

    /** Refused once the scheme has any contractual or financial activity: such a scheme is closed, never deleted. */
    @DeleteMapping("/schemes/{ref}")
    public void deleteScheme(@PathVariable String ref) {
        schemes.deleteScheme(ref);
    }

    @PostMapping("/schemes/{ref}/categories")
    public GroupViews.CategoryView addCategory(@PathVariable String ref, @RequestBody JsonNode body) {
        return schemes.addCategory(ref, body);
    }

    @PutMapping("/schemes/{ref}/categories/{code}")
    public GroupViews.CategoryView updateCategory(@PathVariable String ref, @PathVariable String code,
            @RequestBody JsonNode body) {
        return schemes.updateCategory(ref, code, body);
    }

    /** NS-GL02-002: category amendments waiting for, or given, a second person's approval. */
    @org.springframework.web.bind.annotation.GetMapping("/schemes/{ref}/category-amendments")
    public java.util.List<java.util.Map<String, Object>> categoryAmendments(@PathVariable String ref) {
        return schemes.categoryAmendments(ref);
    }

    @PostMapping("/schemes/{ref}/category-amendments/{id}/{verdict:approve|reject}")
    public java.util.Map<String, Object> decideCategoryAmendment(@PathVariable String ref, @PathVariable long id,
            @PathVariable String verdict, @RequestBody(required = false) JsonNode body) {
        return schemes.decideCategoryAmendment(ref, id, "approve".equals(verdict), body);
    }

    /**
     * NS-NFR-002: with {@code async=true} a large census is validated in the background: 202 at once with the
     * operation whose status (and, when done, the batch) is at {@code Location}.
     */
    @PostMapping("/schemes/{ref}/census-batches")
    public org.springframework.http.ResponseEntity<?> uploadCensus(@PathVariable String ref, @RequestBody JsonNode body,
            @org.springframework.web.bind.annotation.RequestParam(name = "async", defaultValue = "false") boolean async) {
        if (!async) {
            return org.springframework.http.ResponseEntity.ok(census.upload(ref, body));
        }
        com.nsurely.security.domain.AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("PROCESS_CENSUS");
        com.nsurely.integration.Operations.OperationView operation = operations.submit("CENSUS_UPLOAD", "PROCESS_CENSUS",
                user, () -> {
                    GroupViews.CensusBatchView batch = census.uploadAs(ref, body, user);
                    return new com.nsurely.integration.Operations.Outcome(batch.ref(), batch);
                });
        return org.springframework.http.ResponseEntity.accepted()
                .location(java.net.URI.create(operation.statusUrl())).body(operation);
    }

    private com.nsurely.integration.Operations operations;
    private com.nsurely.security.service.PlatformSecurityContext security;

    @org.springframework.beans.factory.annotation.Autowired
    void asyncSupport(com.nsurely.integration.Operations operations,
            com.nsurely.security.service.PlatformSecurityContext security) {
        this.operations = operations;
        this.security = security;
    }

    @GetMapping("/census-batches/{ref}")
    public GroupViews.CensusBatchView censusBatch(@PathVariable String ref) {
        return census.batch(ref);
    }

    /** NS-UX-002: every row's outcome as a downloadable CSV. */
    @GetMapping("/census-batches/{ref}/results.csv")
    public org.springframework.http.ResponseEntity<byte[]> censusResults(@PathVariable String ref) {
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment()
                                .filename("census-" + ref + "-results.csv").build().toString())
                .contentType(new org.springframework.http.MediaType("text", "csv",
                        java.nio.charset.StandardCharsets.UTF_8))
                .body(census.resultsFile(ref).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @GetMapping("/census-batches/{ref}/reconciliation")
    public java.util.Map<String, Object> censusReconciliation(@PathVariable String ref) {
        return census.reconciliation(ref);
    }

    @PostMapping("/census-batches/{ref}/commit")
    public GroupViews.CensusBatchView commitCensus(@PathVariable String ref) {
        return census.commit(ref);
    }

    @GetMapping("/schemes/{ref}/census-terms")
    public java.util.Map<String, Object> censusTerms(@PathVariable String ref) {
        return census.censusTerms(ref);
    }

    /** {atomicRequired, fourEyes} (NS-GL04-002) */
    @PutMapping("/schemes/{ref}/census-terms")
    public java.util.Map<String, Object> saveCensusTerms(@PathVariable String ref, @RequestBody JsonNode body) {
        return census.saveCensusTerms(ref, body);
    }

    /** The published, versioned census template (NS-GL04-001). */
    @GetMapping("/census-template")
    public java.util.Map<String, Object> censusTemplate() {
        return census.template();
    }

    /** {decision APPLY|REJECT, note}: the authorised review of a held census row (AT-GL04-03). */
    @PostMapping("/census-batches/{ref}/rows/{lineNo}/review")
    public GroupViews.CensusBatchView reviewCensusRow(@PathVariable String ref, @PathVariable int lineNo,
            @RequestBody JsonNode body) {
        return census.review(ref, lineNo, body);
    }

    /** A member's effective-dated cover periods (NS-GL04-004). */
    @GetMapping("/members/{id}/cover-history")
    public List<java.util.Map<String, Object>> coverHistory(@PathVariable Long id) {
        return census.coverHistory(id);
    }

    @GetMapping("/underwriting-queue")
    public List<java.util.Map<String, Object>> underwritingQueue() {
        return schemes.underwritingQueue();
    }

    @GetMapping("/arrears")
    public List<java.util.Map<String, Object>> arrears() {
        return billing.arrears();
    }

    /** NS-GL05-004: members who still owe their own invoice line after the period ended. */
    @GetMapping("/member-arrears")
    public List<java.util.Map<String, Object>> memberArrears() {
        return billing.memberArrears();
    }

    @PostMapping("/members/{id}/suspend-for-arrears")
    public java.util.Map<String, Object> suspendForArrears(@PathVariable Long id,
            @RequestBody com.fasterxml.jackson.databind.JsonNode body) {
        return billing.suspendForArrears(id, body);
    }

    /** NS-GL04-006: execution checkpoints for a census batch. */
    @GetMapping("/census-batches/{ref}/checkpoints")
    public List<java.util.Map<String, Object>> censusCheckpoints(@PathVariable String ref) {
        return census.checkpoints(ref);
    }

    @PostMapping("/members/{id}/underwriting")
    public GroupViews.MemberView underwrite(@PathVariable Long id, @RequestBody JsonNode body) {
        return schemes.underwrite(id, body);
    }

    @PostMapping("/schemes/{ref}/invoices")
    public GroupViews.InvoiceView invoice(@PathVariable String ref, @RequestBody JsonNode body) {
        return billing.invoice(ref, body);
    }

    @GetMapping("/schemes/{ref}/claims")
    public List<GroupViews.ClaimView> claims(@PathVariable String ref) {
        return claims.claims(ref);
    }

    /** {memberKey, benefitType, eventDate, amount, note?} */
    @PostMapping("/schemes/{ref}/claims")
    public GroupViews.ClaimView notifyClaim(@PathVariable String ref, @RequestBody JsonNode body) {
        return claims.notify(ref, body);
    }

    /** {action APPROVE|DECLINE|PAY|REVIEW|CEASE, amount?, note, nextReviewDate?, paymentReference?} */
    @PostMapping("/claims/{ref}/decision")
    public GroupViews.ClaimView decideClaim(@PathVariable String ref, @RequestBody JsonNode body) {
        if (body != null && "APPROVE".equalsIgnoreCase(body.path("action").asText())) {
            rehabilitation.requireNoneBlocking(ref);
        }
        return claims.decide(ref, body);
    }

    /** NS-GL02-004: rehabilitation and review requirements on a disability or income-protection claim. */
    @GetMapping("/claims/{ref}/rehabilitation")
    public List<java.util.Map<String, Object>> rehabilitation(@PathVariable String ref) {
        return rehabilitation.requirements(ref);
    }

    /** {requirement, dueDate, blocking?} */
    @PostMapping("/claims/{ref}/rehabilitation")
    public java.util.Map<String, Object> addRehabilitation(@PathVariable String ref, @RequestBody JsonNode body) {
        return rehabilitation.add(ref, body);
    }

    /** NS-SH05-006: the income-protection instalment calendar. */
    @GetMapping("/claims/{ref}/instalments")
    public java.util.List<java.util.Map<String, Object>> instalments(@PathVariable String ref) {
        return claims.listInstalments(ref);
    }

    /** {paymentReference}: pays the next instalment that is already due. */
    @PostMapping("/claims/{ref}/instalments/pay")
    public java.util.Map<String, Object> payInstalment(@PathVariable String ref, @RequestBody JsonNode body) {
        return claims.payInstalment(ref, body);
    }

    /** {status COMPLETED|WAIVED, note} */
    @PostMapping("/claims/{ref}/rehabilitation/{id}/close")
    public java.util.Map<String, Object> closeRehabilitation(@PathVariable String ref, @PathVariable long id,
            @RequestBody JsonNode body) {
        return rehabilitation.close(ref, id, body);
    }

    /** {memberKey, action RAISE|RESOLVE, note} */
    @PostMapping("/invoices/{ref}/disputes")
    public GroupViews.InvoiceView dispute(@PathVariable String ref, @RequestBody JsonNode body) {
        return billing.dispute(ref, body);
    }

    @PostMapping("/invoices/{ref}/receipts")
    public GroupViews.ReceiptAllocationView receipt(@PathVariable String ref, @RequestBody JsonNode body) {
        return billing.receipt(ref, body);
    }
}
