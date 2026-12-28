package com.nsurely.testsupport;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * nsurely 09 (NS-23, NS-25): the steps a claim takes towards approval in tests. A recommendation carries a note and an
 * amount; the payee's payout details are verified by someone other than whoever entered them.
 */
public final class Claims {

    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String NOTE = "Certificate and ID match the covered life; event within cover";

    private Claims() {
    }

    /** The most payable on the claim now, from its benefit calculation. */
    public static BigDecimal mostPayable(MockMvc mvc, String claim) throws Exception {
        String body = mvc.perform(get("/portfolio/claims/" + claim + "/financials").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return new BigDecimal(JSON.readTree(body).path("calculation").path("mostPayable").asText());
    }

    /** {@code user} recommends the claim for its most payable, with a note. */
    public static ResultActions assess(MockMvc mvc, String claim, String user) throws Exception {
        return assess(mvc, claim, user, mostPayable(mvc, claim));
    }

    /** {@code user} recommends the claim for {@code amount}, with a note. */
    public static ResultActions assess(MockMvc mvc, String claim, String user, BigDecimal amount) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("note", NOTE);
        body.put("recommendedAmount", amount);
        return mvc.perform(post("/portfolio/claims/" + claim + "/assess").with(signedIn(user, "password"))
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    /** The claim as the claims list shows it to admin. */
    public static JsonNode view(MockMvc mvc, String claim) throws Exception {
        String body = mvc.perform(get("/portfolio/claims").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        for (JsonNode row : JSON.readTree(body)) {
            if (claim.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError(claim + " is not in the claims list");
    }

    /** {@code user} verifies the payee's current payout details against the claim documents. */
    public static ResultActions verifyPayee(MockMvc mvc, String claim, String user) throws Exception {
        JsonNode payee = view(mvc, claim).path("payee");
        ObjectNode body = JSON.createObjectNode();
        for (String field : new String[] {"name", "relationship", "mobile", "payoutMethod", "accountRef"}) {
            body.put(field, payee.path(field).asText());
        }
        body.put("verified", true);
        return mvc.perform(put("/portfolio/claims/" + claim + "/payee").with(signedIn(user, "password"))
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    /** {@code assessor} recommends the claim and {@code verifier} verifies its payee: ready for someone to approve. */
    public static void recommend(MockMvc mvc, String claim, String assessor, String verifier) throws Exception {
        assess(mvc, claim, assessor).andExpect(status().isOk());
        if (!view(mvc, claim).path("payee").path("verified").asBoolean()) {
            verifyPayee(mvc, claim, verifier).andExpect(status().isOk());
        }
    }
}
