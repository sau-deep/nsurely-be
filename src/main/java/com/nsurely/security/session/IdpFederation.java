package com.nsurely.security.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.integration.live.ProviderHttp;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.UnAuthenticatedUserException;
import com.nsurely.security.repository.AppUserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * NS-SH11-001: staff sign-in federated with the insurer's identity provider (OIDC-style ID token).
 *
 * <p>The insurer's IdP is an external service. {@code nsurely.idp.mode=MOCK} serves {@code POST /public/idp/mock/token}.
 * {@code nsurely.idp.mode=LIVE} turns that endpoint off and exchanges staff credentials at
 * {@code nsurely.idp.token-url}, then checks the ID token with the configured issuer, audience and client secret.
 * A real IdP replaces the token endpoint; the relying-party checks stay.
 */
@RestController
public class IdpFederation {

    static final String ISSUER = "https://idp.mock.nsurely.local";
    static final String AUDIENCE = "nsurely-staff";
    static final String MOCK_SECOND_FACTOR = "123456";

    private final AppUserRepository users;
    private final SessionTokenService sessions;
    private final ObjectMapper mapper;
    private final com.nsurely.audit.evidence.EvidenceChain evidence;
    private final ProviderHttp providers;
    private final String mode;
    private final String issuer;
    private final String audience;
    private final String tokenUrl;
    private final String secretText;
    private final byte[] secret;
    private final org.springframework.core.env.Environment environment;

    public IdpFederation(AppUserRepository users, SessionTokenService sessions, ObjectMapper mapper,
            com.nsurely.audit.evidence.EvidenceChain evidence, ProviderHttp providers,
            @Value("${nsurely.idp.mode:MOCK}") String mode,
            @Value("${nsurely.idp.issuer:https://idp.mock.nsurely.local}") String issuer,
            @Value("${nsurely.idp.audience:nsurely-staff}") String audience,
            @Value("${nsurely.idp.token-url:}") String tokenUrl,
            @Value("${nsurely.idp.client-secret:DEMO-ONLY-mock-idp-client-secret}") String secret,
            org.springframework.core.env.Environment environment) {
        this.environment = environment;
        this.users = users;
        this.sessions = sessions;
        this.mapper = mapper;
        this.evidence = evidence;
        this.providers = providers;
        this.mode = mode;
        this.issuer = issuer;
        this.audience = audience;
        this.tokenUrl = tokenUrl;
        this.secretText = secret;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** The mock IdP: {username, secondFactor} → {idToken}. */
    @PostMapping("/public/idp/mock/token")
    public Map<String, Object> mockToken(@RequestBody JsonNode body) {
        // The mock IdP accepts a fixed second factor, so it never runs in a production profile.
        if (!"MOCK".equalsIgnoreCase(mode) || environment.acceptsProfiles(org.springframework.core.env.Profiles.of("prod"))) {
            throw new ConflictException("The mock identity provider is off (nsurely.idp.mode=" + mode + ").");
        }
        String username = body == null ? null : body.path("username").asText(null);
        String factor = body == null ? null : body.path("secondFactor").asText(null);
        AppUser user = username == null ? null : users.findByUsername(username.trim()).orElse(null);
        if (user == null || !user.isEnabled() || !MOCK_SECOND_FACTOR.equals(factor)) {
            throw new UnAuthenticatedUserException();
        }
        long now = Instant.now().getEpochSecond();
        ObjectNode claims = mapper.createObjectNode().put("iss", issuer).put("aud", audience)
                .put("sub", user.getUsername()).put("iat", now).put("exp", now + 300).put("nonce", UUID.randomUUID()
                        .toString());
        claims.putArray("amr").add("pwd").add("otp");
        return Map.of("idToken", sign(claims), "tokenType", "ID", "expiresIn", 300, "issuer", issuer);
    }

    /**
     * Live IdP: forwards {username, secondFactor} to {@code nsurely.idp.token-url} and opens a session from the ID token
     * that service returns.
     */
    @PostMapping("/auth/sso/exchange")
    public ResponseEntity<SessionController.SessionView> exchange(@RequestBody JsonNode body) {
        if (!"LIVE".equalsIgnoreCase(mode) || tokenUrl == null || tokenUrl.isBlank()) {
            throw new ConflictException("Live identity exchange is off (nsurely.idp.mode=" + mode + ").");
        }
        JsonNode issued = providers.post(tokenUrl, secretText, Map.of("username",
                body == null ? "" : body.path("username").asText(""), "secondFactor",
                body == null ? "" : body.path("secondFactor").asText("")));
        ObjectNode token = mapper.createObjectNode().put("idToken", issued.path("idToken").asText(""));
        return signIn(token);
    }

    /** The relying party: {idToken} → a nsurely session, as a password and code sign-in would open. */
    @PostMapping("/auth/sso")
    public ResponseEntity<SessionController.SessionView> signIn(@RequestBody JsonNode body) {
        String token = body == null ? null : body.path("idToken").asText(null);
        JsonNode claims = verify(token);
        AppUser user = users.findByUsername(claims.path("sub").asText("")).filter(AppUser::isEnabled)
                .orElseThrow(UnAuthenticatedUserException::new);
        SessionTokenService.Issued issued = sessions.issue(user);
        evidence.recordNow(user.getUsername(), "Signed in", "User", user.getUsername(), "Federated sign-in via "
                + claims.path("iss").asText() + " (" + claims.path("amr") + ")");
        return ResponseEntity.ok(new SessionController.SessionView(issued.token(), user.getUsername(),
                issued.expiresAt(), issued.idleMinutes()));
    }

    String sign(ObjectNode claims) {
        String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = b64(claims.toString().getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + b64(hmac(header + "." + payload));
    }

    JsonNode verify(String token) {
        if (token == null) {
            throw new UnAuthenticatedUserException();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !MessageDigest.isEqual(hmac(parts[0] + "." + parts[1]),
                Base64.getUrlDecoder().decode(parts[2]))) {
            throw new UnAuthenticatedUserException();
        }
        JsonNode claims;
        try {
            claims = mapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
        } catch (java.io.IOException e) {
            throw new UnAuthenticatedUserException();
        }
        long now = Instant.now().getEpochSecond();
        boolean secondFactor = false;
        for (JsonNode m : claims.path("amr")) {
            secondFactor |= Map.of("otp", 1, "mfa", 1, "hwk", 1, "sms", 1).containsKey(m.asText());
        }
        if (!issuer.equals(claims.path("iss").asText()) || !audience.equals(claims.path("aud").asText())
                || claims.path("exp").asLong(0) < now || !secondFactor) {
            throw new UnAuthenticatedUserException();
        }
        return claims;
    }

    private byte[] hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
