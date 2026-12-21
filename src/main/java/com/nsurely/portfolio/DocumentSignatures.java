package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.live.ProviderHttp;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Section 11 signing: a signature request is bound to a document already on file (its stored hash).
 * {@code nsurely.documents.sign=MOCK} records the request for the built-in callback.
 * {@code nsurely.documents.sign=LIVE} sends it to {@code nsurely.providers.sign.url} and keeps the provider reference
 * that service returns. Completion is still the provider callback; the issued bytes are not replaced.
 */
@Service
public class DocumentSignatures {

    static final String REQUESTED = "REQUESTED";
    static final String COMPLETED = "COMPLETED";
    static final String DECLINED = "DECLINED";

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ProviderHttp providers;
    private final String mode;
    private final String signUrl;
    private final String signToken;

    public DocumentSignatures(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            ProviderHttp providers, @Value("${nsurely.documents.sign:MOCK}") String mode,
            @Value("${nsurely.providers.sign.url:}") String signUrl,
            @Value("${nsurely.providers.sign.token:}") String signToken) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.providers = providers;
        this.mode = mode;
        this.signUrl = signUrl;
        this.signToken = signToken;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        user("READ_POLICY");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("select * from doc_signature_request order by id desc")) {
            out.add(view(row));
        }
        return out;
    }

    /** {documentRef, signerName, signerEmail, purpose}. documentRef is an extraction (EXT-…) already stored. */
    @Transactional
    public Map<String, Object> request(JsonNode body) {
        AppUser user = user("UPDATE_POLICY");
        String documentRef = required(body, "documentRef");
        String hash = jdbc.query("select content_sha256 from doc_extraction where record_ref = ?",
                rs -> rs.next() ? rs.getString(1) : null, documentRef);
        if (hash == null) {
            throw new NotFoundException("Document " + documentRef + " is not on file. Extract or file it before asking"
                    + " for a signature.");
        }
        String name = required(body, "signerName");
        String email = required(body, "signerEmail");
        if (!email.contains("@") || email.length() > 200) {
            throw new InvalidFieldException("signerEmail", "Give the signer's email address.");
        }
        String purpose = required(body, "purpose");
        Integer count = jdbc.queryForObject("select count(*) from doc_signature_request", Integer.class);
        String ref = String.format("SIG-%05d", (count == null ? 0 : count) + 1);
        String provider = "MOCK_SIGN";
        String providerRef = null;
        if ("LIVE".equalsIgnoreCase(mode)) {
            if (signUrl == null || signUrl.isBlank()) {
                throw new ConflictException("Signing is LIVE but nsurely.providers.sign.url is empty.");
            }
            com.fasterxml.jackson.databind.JsonNode issued = providers.post(signUrl, signToken, Map.of("requestRef",
                    ref, "documentRef", documentRef, "documentSha256", hash, "signerName", name, "signerEmail", email,
                    "purpose", purpose));
            providerRef = issued.path("providerRef").asText("");
            if (providerRef.isBlank()) {
                throw new ConflictException("The signing provider did not return a reference.");
            }
            provider = "LIVE_SIGN";
        }
        jdbc.update("insert into doc_signature_request (record_ref, document_ref, document_sha256, signer_name,"
                        + " signer_email, purpose, status, provider, provider_ref, requested_by, requested_at)"
                        + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ref, documentRef, hash, clip(name, 150), email.trim().toLowerCase(Locale.ROOT), clip(purpose, 200),
                REQUESTED, provider, providerRef, user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Signature requested", "Signature", ref, documentRef + " · " + purpose
                + " · hash " + hash.substring(0, 12));
        return view(find(ref));
    }

    /**
     * Mock provider callback {outcome COMPLETED|DECLINED}. A completed signature names the provider reference and
     * keeps the document hash that was presented.
     */
    @Transactional
    public Map<String, Object> complete(String ref, JsonNode body) {
        AppUser user = user("UPDATE_POLICY");
        Map<String, Object> row = find(ref);
        if (!REQUESTED.equals(col(row, "status"))) {
            throw new ConflictException(ref + " is already " + col(row, "status") + ".");
        }
        String outcome = required(body, "outcome").toUpperCase(Locale.ROOT);
        if (!COMPLETED.equals(outcome) && !DECLINED.equals(outcome)) {
            throw new InvalidFieldException("outcome", "outcome must be COMPLETED or DECLINED.");
        }
        Object existing = col(row, "provider_ref");
        String providerRef = existing == null || String.valueOf(existing).isBlank() ? "MOCK-" + ref
                : String.valueOf(existing);
        if ("LIVE".equalsIgnoreCase(mode) && signUrl != null && !signUrl.isBlank()) {
            providers.post(signUrl + "/complete", signToken, Map.of("requestRef", ref, "outcome", outcome,
                    "providerRef", providerRef));
        }
        jdbc.update("update doc_signature_request set status = ?, provider_ref = ?, completed_at = ? where record_ref = ?",
                outcome, providerRef, LocalDateTime.now(), ref);
        audit.record(user.getUsername(), "Signature " + outcome.toLowerCase(Locale.ROOT), "Signature", ref,
                providerRef + " · document hash " + col(row, "document_sha256"));
        return view(find(ref));
    }

    private Map<String, Object> find(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from doc_signature_request where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Signature request " + ref + " not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(row, "record_ref"));
        v.put("documentRef", col(row, "document_ref"));
        v.put("documentSha256", col(row, "document_sha256"));
        v.put("signerName", col(row, "signer_name"));
        v.put("signerEmail", col(row, "signer_email"));
        v.put("purpose", col(row, "purpose"));
        v.put("status", col(row, "status"));
        v.put("provider", col(row, "provider"));
        v.put("providerRef", col(row, "provider_ref"));
        v.put("requestedBy", col(row, "requested_by"));
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object value = row.get(name);
        return value != null ? value : row.get(name.toUpperCase(Locale.ROOT));
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String required(JsonNode body, String field) {
        String value = body == null ? "" : body.path(field).asText("").trim();
        if (value.isEmpty()) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return value;
    }

    private static String clip(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
