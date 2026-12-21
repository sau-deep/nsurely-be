package com.nsurely.testsupport;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.springframework.test.web.servlet.MockMvc;

/**
 * nsurely 07 (NS-20, NS-32): a premium is collected only by a confirmed command with an Idempotency-Key. Tests that need
 * a policy paid read the quote the screen would show and confirm exactly that, as a person would: the amount due, the
 * period it pays, a method, and (staff) a unique reference.
 */
public final class Payments {

    public static final String KEY = "Idempotency-Key";
    private static final ObjectMapper JSON = new ObjectMapper();

    private Payments() {
    }

    /** A fresh key: one per intentional payment. */
    public static String key() {
        return "test-" + UUID.randomUUID();
    }

    /** The staff confirmation body for the policy's next premium, received by {@code method} (Bank EFT if null). */
    public static String staff(MockMvc mockMvc, String policy, String user, String method) throws Exception {
        JsonNode quote = quote(mockMvc, "/portfolio/policies/" + policy + "/payment-quote", user, "password");
        ObjectNode body = body(quote, method == null ? "Bank EFT" : method);
        body.put("reference", "TEST-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase());
        JsonNode mandate = quote.path("mandate");
        if (quote.hasNonNull("collectionInFlight")
                || mandate.hasNonNull("method") && !mandate.get("method").asText().equals(body.get("method").asText())) {
            body.put("offMandateReason", "Received at the branch by " + body.get("method").asText() + " (test)");
        }
        return body.toString();
    }

    public static String staff(MockMvc mockMvc, String policy, String user) throws Exception {
        return staff(mockMvc, policy, user, null);
    }

    /** The portal confirmation body for the customer's next premium. */
    public static String portal(MockMvc mockMvc, String policy, String username, String password, String method)
            throws Exception {
        return body(quote(mockMvc, "/portfolio/shop/policies/" + policy + "/payment-quote", username, password),
                method).toString();
    }

    /** As {@link #portal(MockMvc, String, String, String, String)} for a test customer: the seeded "customer" signs in
     * with "password", customers registered by tests with "password1". */
    public static String portal(MockMvc mockMvc, String policy, String username, String method) throws Exception {
        return portal(mockMvc, policy, username, "customer".equals(username) ? "password" : "password1", method);
    }

    public static JsonNode quote(MockMvc mockMvc, String path, String user, String password) throws Exception {
        String body = mockMvc.perform(get(path).with(signedIn(user, password))).andReturn().getResponse()
                .getContentAsString();
        return body == null || body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
    }

    private static ObjectNode body(JsonNode quote, String method) {
        ObjectNode body = JSON.createObjectNode();
        body.put("amount", quote.hasNonNull("amountDue") ? quote.get("amountDue").decimalValue().toPlainString() : "1.00");
        body.put("method", method);
        if (quote.hasNonNull("periodStart")) {
            body.put("periodStart", quote.get("periodStart").asText());
        }
        return body;
    }
}
