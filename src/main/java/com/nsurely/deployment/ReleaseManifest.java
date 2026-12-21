package com.nsurely.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.nsurely.configuration.ConfigurationService;
import com.nsurely.security.service.PlatformSecurityContext;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * NS-REL-001 / NS-NFR-008: the release manifest of this installation — code (build version and time, source
 * commit), database (Liquibase changesets applied and the last one), configuration (active config releases, product
 * versions in force, operational controls and their settings) and the declared rollback target — in one document,
 * HMAC-signed so a copy taken at go-live or in UAT can be compared with production and checked for tampering. The
 * release checklist (ops/RELEASE_CHECKLIST.md) uses it as the go-live and rollback evidence.
 */
@Service
public class ReleaseManifest {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final ConfigurationService configuration;
    private final InsurerDeploymentProperties insurer;
    private final ObjectProvider<BuildProperties> build;
    private final String commit;
    private final String rollbackTo;
    private final String signingKey;
    private final ObjectMapper canonical;

    public ReleaseManifest(JdbcTemplate jdbc, PlatformSecurityContext security, ConfigurationService configuration,
            InsurerDeploymentProperties insurer, ObjectProvider<BuildProperties> build,
            @Value("${nsurely.release.commit:${NSURELY_RELEASE_COMMIT:unknown}}") String commit,
            @Value("${nsurely.release.rollback-to:}") String rollbackTo,
            @Value("${nsurely.release.signing-key:${nsurely.product-packages.signing-key:demo-release-signing-key}}") String signingKey) {
        this.jdbc = jdbc;
        this.security = security;
        this.configuration = configuration;
        this.insurer = insurer;
        this.build = build;
        this.commit = commit;
        this.rollbackTo = rollbackTo;
        this.signingKey = signingKey;
        this.canonical = new ObjectMapper().findAndRegisterModules()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
    }

    public Map<String, Object> manifest() {
        security.authenticatedUser().validateHasPermissionTo("READ_CONFIG");
        Map<String, Object> body = new TreeMap<>();
        Map<String, Object> code = new LinkedHashMap<>();
        BuildProperties props = build.getIfAvailable();
        code.put("artifact", props == null ? "nsurely-be" : props.getArtifact());
        code.put("version", props == null ? "development build" : props.getVersion());
        code.put("builtAt", props == null || props.getTime() == null ? null : props.getTime().toString());
        code.put("commit", commit);
        body.put("code", code);
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("changesetsApplied", jdbc.queryForObject("select count(*) from DATABASECHANGELOG", Long.class));
        List<String> last = jdbc.queryForList("select ID from DATABASECHANGELOG order by ORDEREXECUTED desc",
                String.class);
        database.put("lastChangeset", last.isEmpty() ? null : last.get(0));
        body.put("database", database);
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("insurer", insurer.code());
        config.put("environment", insurer.environment());
        config.put("activeConfigReleases", configuration.activeReleaseCodes());
        config.put("productVersions", jdbc.queryForList("select product_name, version_no, effective_from,"
                + " approval_status from ins_product_version where approval_status = 'APPROVED' order by product_name,"
                + " version_no").stream().map(ReleaseManifest::lower).toList());
        config.put("operationalControls", jdbc.queryForList("select control_key, enabled, numeric_value from"
                + " operational_control order by control_key").stream().map(ReleaseManifest::lower).toList());
        body.put("configuration", config);
        body.put("rollbackTo", rollbackTo == null || rollbackTo.isBlank() ? "not declared" : rollbackTo);
        String payload;
        try {
            payload = canonical.writeValueAsString(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        Map<String, Object> out = new LinkedHashMap<>(body);
        out.put("generatedAt", LocalDateTime.now());
        out.put("signature", "HMAC-SHA256:" + hmac(payload));
        out.put("signedWithDemoKey", "demo-release-signing-key".equals(signingKey));
        return out;
    }

    private String hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> lower(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        row.forEach((k, v) -> m.put(k.toLowerCase(java.util.Locale.ROOT), v == null ? null : v.toString()));
        return m;
    }
}
