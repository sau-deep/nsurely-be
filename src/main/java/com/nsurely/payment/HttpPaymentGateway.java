package com.nsurely.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.integration.live.ProviderHttp;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Card rail that charges and verifies through the insurer's contracted payment service.
 * {@code nsurely.payments.card-gateway=LIVE} and {@code nsurely.providers.payments.url} select it.
 */
public final class HttpPaymentGateway implements PaymentGateway {

    public static final String PROVIDER = "LIVE";

    private final String url;
    private final String token;
    private final ProviderHttp http;

    public HttpPaymentGateway(String url, String token, ProviderHttp http) {
        this.url = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.token = token;
        this.http = http;
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public TokenResult createToken(PaymentRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", request.reference());
        body.put("policyRef", request.policyRef());
        body.put("amount", request.amount());
        body.put("currency", request.currency());
        body.put("method", request.method());
        body.put("description", request.description());
        JsonNode issued = http.post(url + "/charges", token, body);
        String providerToken = issued.path("token").asText("");
        if (providerToken.isBlank()) {
            return new TokenResult.Rejected("NO_TOKEN", "The payment provider did not return a token.");
        }
        String status = issued.path("status").asText("PENDING");
        if ("DECLINED".equalsIgnoreCase(status)) {
            return new TokenResult.Rejected(issued.path("code").asText("DECLINED"),
                    issued.path("message").asText("The payment provider declined the charge."));
        }
        if ("PAID".equalsIgnoreCase(status)) {
            return new TokenResult.Immediate(providerToken);
        }
        String redirect = issued.path("redirectUrl").asText(url);
        return new TokenResult.Redirect(providerToken, redirect, LocalDateTime.now().plusMinutes(30));
    }

    @Override
    public Verification verify(String reference, String providerToken) {
        JsonNode body = http.post(url + "/charges/verify", token, Map.of("reference", reference, "token",
                providerToken == null ? "" : providerToken));
        Outcome outcome = switch (body.path("outcome").asText("PENDING")) {
            case "PAID" -> Outcome.PAID;
            case "DECLINED" -> Outcome.DECLINED;
            case "NOT_FOUND" -> Outcome.NOT_FOUND;
            default -> Outcome.PENDING;
        };
        BigDecimal amount = body.hasNonNull("amount") ? body.get("amount").decimalValue() : null;
        String currency = body.path("currency").asText(null);
        return new Verification(outcome, amount, currency, body.path("resultCode").asText(""),
                body.path("resultText").asText(""));
    }
}
