package com.nsurely.integration.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Pushes an operations snapshot to the insurer's monitoring service when {@code nsurely.providers.monitoring.url} is
 * set. With no URL the same snapshot is recorded locally and nothing is sent.
 */
@Service
public class MonitoringPublisher {

    private final JdbcTemplate jdbc;
    private final ProviderHttp http;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final String url;
    private final String token;
    private final String ocr;
    private final String ocrUrl;
    private final String signing;
    private final String signUrl;
    private final String identity;
    private final String payments;
    private final String paymentsUrl;

    public MonitoringPublisher(JdbcTemplate jdbc, ProviderHttp http, PlatformSecurityContext security,
            EvidenceChain audit, @Value("${nsurely.providers.monitoring.url:}") String url,
            @Value("${nsurely.providers.monitoring.token:}") String token,
            @Value("${nsurely.documents.ocr:MOCK}") String ocr, @Value("${nsurely.providers.ocr.url:}") String ocrUrl,
            @Value("${nsurely.documents.sign:MOCK}") String signing,
            @Value("${nsurely.providers.sign.url:}") String signUrl, @Value("${nsurely.idp.mode:MOCK}") String identity,
            @Value("${nsurely.payments.card-gateway:SIMULATOR}") String payments,
            @Value("${nsurely.providers.payments.url:}") String paymentsUrl) {
        this.jdbc = jdbc;
        this.http = http;
        this.security = security;
        this.audit = audit;
        this.url = url;
        this.token = token;
        this.ocr = ocr;
        this.ocrUrl = ocrUrl;
        this.signing = signing;
        this.signUrl = signUrl;
        this.identity = identity;
        this.payments = payments;
        this.paymentsUrl = paymentsUrl;
    }

    public Map<String, Object> providers() {
        user("READ_INTEGRATION");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ocr", live(ocr, ocrUrl));
        out.put("signing", live(signing, signUrl));
        out.put("identity", "LIVE".equalsIgnoreCase(identity) ? "LIVE" : "MOCK");
        out.put("payments", "LIVE".equalsIgnoreCase(payments) && present(paymentsUrl) ? "LIVE" : payments);
        out.put("monitoring", present(url) ? "LIVE" : "MOCK");
        return out;
    }

    /** Sends the current health snapshot. Returns the provider's reference when a service is contracted. */
    public Map<String, Object> publish() {
        AppUser user = user("MANAGE_INTEGRATION");
        Integer pending = jdbc.queryForObject(
                "select count(*) from int_event_delivery where status = 'PENDING'", Integer.class);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("status", "UP");
        snapshot.put("at", Instant.now().toString());
        snapshot.put("pendingDeliveries", pending == null ? 0 : pending);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", snapshot);
        if (!present(url)) {
            out.put("mode", "MOCK");
            out.put("accepted", true);
            audit.record(user.getUsername(), "Monitoring snapshot", "Monitoring", "local",
                    "No monitoring URL is configured, so the snapshot stayed in nsurely.");
            return out;
        }
        JsonNode response = http.post(url, token, snapshot);
        out.put("mode", "LIVE");
        out.put("accepted", response.path("accepted").asBoolean(false));
        out.put("providerRef", response.path("providerRef").asText(""));
        audit.record(user.getUsername(), "Monitoring published", "Monitoring",
                response.path("providerRef").asText("live"), "Snapshot accepted by the monitoring provider.");
        return out;
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String live(String mode, String endpoint) {
        return "LIVE".equalsIgnoreCase(mode) && present(endpoint) ? "LIVE" : "MOCK";
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
