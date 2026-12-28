package com.nsurely.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.distribution.OnboardingDocumentController;
import com.nsurely.distribution.OnboardingDocuments;
import com.nsurely.portfolio.PortfolioService;
import com.nsurely.portfolio.PortfolioViews;
import com.nsurely.security.service.PlatformSecurityContext;
import java.util.Map;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Partner workspaces (spec 04): structured submissions and the agent's quote, and staff processing of a submission
 * through its owning module.
 */
@RestController
public class PartnerPortalController {

    private final PartnerSubmissions submissions;
    private final OpsService ops;
    private final PortfolioService portfolio;
    private final PlatformSecurityContext security;

    private final com.nsurely.group.CensusService census;
    private final OnboardingDocuments documents;

    public PartnerPortalController(PartnerSubmissions submissions, OpsService ops, PortfolioService portfolio,
            PlatformSecurityContext security, com.nsurely.group.CensusService census,
            OnboardingDocuments documents) {
        this.documents = documents;
        this.census = census;
        this.submissions = submissions;
        this.ops = ops;
        this.portfolio = portfolio;
        this.security = security;
    }

    @PostMapping("/ops/portal/submissions")
    public Map<String, Object> submit(@RequestBody JsonNode body) {
        return submissions.submit(body);
    }

    /** An agent prices cover for a client in its book with the real rating service (no record is created). */
    @PostMapping("/ops/portal/quote")
    public PortfolioViews.QuoteView quote(@RequestBody JsonNode body) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"AGENT".equals(account.get("portalType"))) {
            throw new com.nsurely.security.exception.NoAuthorizationException("Quotes are for agent and broker logins.");
        }
        submissions.requireClientOf((String) account.get("scopeRef"), body == null || !body.hasNonNull("customerRef")
                ? null : body.get("customerRef").asText());
        // NS-IL01-001 / NS-SH06-001: an agent's quote is held to its own sales authority (status, appointment, the
        // agreement's products and any channel it states), whatever code the request names.
        com.fasterxml.jackson.databind.node.ObjectNode scoped = body != null && body.isObject()
                ? ((com.fasterxml.jackson.databind.node.ObjectNode) body).deepCopy()
                : com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        scoped.put("intermediaryCode", (String) account.get("scopeRef"));
        return portfolio.quote(scoped);
    }

    /** §04-AGENT-BROKER: an agent uploads a file for an evidence request on an application in their book. */
    @PostMapping("/ops/portal/applications/{ref}/evidence")
    public Map<String, Object> uploadEvidence(@PathVariable String ref, @RequestParam long evidenceId,
            @RequestParam MultipartFile file) {
        return ops.uploadApplicationEvidence(ref, evidenceId, file);
    }

    // SCRUM-79: an agent or broker's own onboarding documents. The intermediary always comes from the login's link.

    @GetMapping("/ops/portal/documents")
    public OnboardingDocuments.DocumentsView documents() {
        return documents.listOwn(ownIntermediary());
    }

    /** Form fields: file, documentType, issuer, reference, issueDate, expiryDate. */
    @PostMapping("/ops/portal/documents")
    public OnboardingDocuments.DocumentsView uploadDocument(@RequestParam MultipartFile file,
            @RequestParam(required = false) String documentType, @ModelAttribute OnboardingDocuments.Details details) {
        return documents.uploadOwn(ownIntermediary(), documentType, details, file);
    }

    /** Form fields: file, reason, issuer, reference, issueDate, expiryDate. */
    @PostMapping("/ops/portal/documents/{id}/replace")
    public OnboardingDocuments.DocumentsView replaceDocument(@PathVariable Long id, @RequestParam MultipartFile file,
            @RequestParam(required = false) String reason, @ModelAttribute OnboardingDocuments.Details details) {
        return documents.replaceOwn(ownIntermediary(), id, details, reason, file);
    }

    @GetMapping("/ops/portal/documents/{id}/file")
    public ResponseEntity<Resource> documentFile(@PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean download) {
        return OnboardingDocumentController.file(documents.openOwn(ownIntermediary(), id), download);
    }

    private String ownIntermediary() {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"AGENT".equals(account.get("portalType"))) {
            throw new com.nsurely.security.exception.NoAuthorizationException(
                    "Onboarding documents are for agent and broker logins.");
        }
        return (String) account.get("scopeRef");
    }

    /** NS-UX-002: an employer downloads the results file of a census batch of its own scheme. */
    @org.springframework.web.bind.annotation.GetMapping("/ops/portal/census-batches/{ref}/results.csv")
    public org.springframework.http.ResponseEntity<byte[]> censusResults(@PathVariable String ref) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        Map<String, Object> account = ops.partnerAccount(user);
        if (!"EMPLOYER".equals(account.get("portalType"))) {
            throw new com.nsurely.common.exception.NotFoundException("Census batch " + ref + " not found");
        }
        byte[] file = census.resultsFileForScheme(ref, (String) account.get("scopeRef"))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment()
                                .filename("census-" + ref + "-results.csv").build().toString())
                .contentType(new org.springframework.http.MediaType("text", "csv",
                        java.nio.charset.StandardCharsets.UTF_8))
                .body(file);
    }

    @PostMapping("/ops/portal-requests/{ref}/process")
    public Map<String, Object> process(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return submissions.process(ref, body);
    }
}
