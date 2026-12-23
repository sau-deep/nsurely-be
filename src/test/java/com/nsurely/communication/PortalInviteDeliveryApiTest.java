package com.nsurely.communication;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.nsurely.integration.live.ProviderHttp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.persistence.EntityManager;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * SCRUM-41: a portal invitation reaches the configured messaging provider as a usable message. A fake provider stands in
 * for the contracted Email/SMS service (simulated delivery: nothing leaves the test). It checks the bearer token and
 * keeps every request it is given, and the customer activates with the link from the message the provider received,
 * never from a link shown to staff.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-scrum41;DB_CLOSE_DELAY=-1",
        "nsurely.portal.staff-set-passwords=false",
        "nsurely.communications.simulated-delivery-reports=false",
        "nsurely.communications.dispatch-delay-ms=3600000",
        "nsurely.communications.retry-base-seconds=0",
        "nsurely.communications.max-attempts=2"})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PortalInviteDeliveryApiTest {

    private static final String TOKEN = "fake-messaging-token";
    private static final Pattern ACTIVATION = Pattern.compile("https?://\\S+/#/activate\\?token=([A-Za-z0-9_-]+)");
    private static final AtomicInteger SEQ = new AtomicInteger(700);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Every request the fake provider accepted, as received. */
    private static final List<JsonNode> RECEIVED = new CopyOnWriteArrayList<>();
    /** How many coming requests for a message the fake provider answers with HTTP 503, by message reference. */
    private static final Map<String, AtomicInteger> OUTAGES = new ConcurrentHashMap<>();
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final HttpServer PROVIDER = start();

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("nsurely.providers.messaging.url",
                () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort() + "/messages");
        registry.add("nsurely.providers.messaging.token", () -> TOKEN);
    }

    @AfterAll
    static void stop() {
        PROVIDER.stop(0);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CommunicationDispatcher dispatcher;

    @Autowired
    private EntityManager em;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private MessageTrail trail;

    @Autowired
    private DeliveryRules rules;

    @Autowired
    private ProviderHttp providers;

    @Test
    void theProviderReceivesTheInvitationAndTheCustomerActivatesFromIt(CapturedOutput output) throws Exception {
        int n = SEQ.incrementAndGet();
        String created = addCustomer(n, "qa.deliver" + n);
        String messageRef = JsonPath.read(created, "$.portalInvite.messageRef");

        dispatcher.dispatch();

        List<JsonNode> sent = receivedFor(messageRef);
        assertThat(sent).hasSize(1);
        JsonNode request = sent.get(0);
        assertThat(request.path("channel").asText()).isEqualTo("EMAIL");
        assertThat(request.path("destination").asText()).isEqualTo("qa" + n + "@example.com");
        assertThat(request.path("attempt").asInt()).isEqualTo(1);
        assertThat(request.path("subject").asText()).isEqualTo("Set up your customer portal account");
        assertThat(request.path("body").asText()).contains("qa.deliver" + n).contains("expires on");
        String token = activationToken(request);

        assertThat(messageStatus(messageRef)).isEqualTo(CommunicationMessage.ACCEPTED);
        assertThat(jdbc.queryForObject("select provider_message_id from com_message where record_ref = ?",
                String.class, messageRef)).startsWith("FAKE-");

        accept(token, "chosen-by-customer-9").andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("qa.deliver" + n));
        accept(token, "another-secret-9").andExpect(status().isUnprocessableEntity());

        // The link is never in a staff view, the message trail, or the log.
        String messages = mockMvc.perform(get("/communications/messages").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(messages).contains(messageRef).doesNotContain(token);
        assertThat(jdbc.queryForList("select coalesce(detail, '') || coalesce(raw_payload, '') from com_message_event",
                String.class)).noneMatch(row -> row.contains(token));
        assertThat(output.getAll()).doesNotContain(token);
    }

    @Test
    void aResendWithdrawsTheEarlierQueuedInvitationSoOnlyTheNewLinkIsSent() throws Exception {
        int n = SEQ.incrementAndGet();
        String created = addCustomer(n, "qa.resend" + n);
        String ref = JsonPath.read(created, "$.id");
        String firstRef = JsonPath.read(created, "$.portalInvite.messageRef");

        String resent = resend(ref);
        String secondRef = JsonPath.read(resent, "$.messageRef");
        assertThat(messageStatus(firstRef)).isEqualTo(CommunicationMessage.SUPPRESSED);
        assertThat(lastError(firstRef)).contains("replaced");

        dispatcher.dispatch();

        assertThat(receivedFor(firstRef)).isEmpty();
        List<JsonNode> sent = receivedFor(secondRef);
        assertThat(sent).hasSize(1);
        assertThat(messageStatus(secondRef)).isEqualTo(CommunicationMessage.ACCEPTED);
        accept(activationToken(sent.get(0)), "chosen-by-customer-9").andExpect(status().isOk());
    }

    @Test
    void aProviderOutageIsRetriedWithTheSameMessageReference() throws Exception {
        int n = SEQ.incrementAndGet();
        String created = addCustomer(n, "qa.retry" + n);
        String messageRef = JsonPath.read(created, "$.portalInvite.messageRef");

        OUTAGES.put(messageRef, new AtomicInteger(1));
        dispatcher.dispatch();
        assertThat(messageStatus(messageRef)).isEqualTo(CommunicationMessage.QUEUED);
        assertThat(lastError(messageRef)).startsWith("Transient:").contains("HTTP 503");
        assertThat(receivedFor(messageRef)).isEmpty();

        dispatcher.dispatch();
        List<JsonNode> sent = receivedFor(messageRef);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).path("attempt").asInt()).isEqualTo(2);
        assertThat(messageStatus(messageRef)).isEqualTo(CommunicationMessage.ACCEPTED);
        accept(activationToken(sent.get(0)), "chosen-by-customer-9").andExpect(status().isOk());
    }

    @Test
    void aSupersededInvitationInTheFailedQueueIsNeverSentAgain() throws Exception {
        int n = SEQ.incrementAndGet();
        String created = addCustomer(n, "qa.failed" + n);
        String ref = JsonPath.read(created, "$.id");
        String firstRef = JsonPath.read(created, "$.portalInvite.messageRef");

        OUTAGES.put(firstRef, new AtomicInteger(2));
        dispatcher.dispatch();
        dispatcher.dispatch();
        assertThat(messageStatus(firstRef)).isEqualTo(CommunicationMessage.FAILED);

        String secondRef = JsonPath.read(resend(ref), "$.messageRef");
        // The failed invitation, and any fallback copy of it on another channel, is withdrawn.
        assertThat(jdbc.queryForList("select record_ref from com_message where customer_ref = ? and event_type ="
                        + " 'PortalInvite' and status in ('QUEUED', 'FAILED')", String.class, ref))
                .containsExactly(secondRef);
        Long firstId = jdbc.queryForObject("select id from com_message where record_ref = ?", Long.class, firstRef);
        mockMvc.perform(post("/communications/messages/" + firstId + "/retry").with(signedIn("admin", "password")))
                .andExpect(status().isUnprocessableEntity());

        dispatcher.dispatch();
        assertThat(receivedFor(firstRef)).isEmpty();
        List<JsonNode> sent = receivedFor(secondRef);
        assertThat(sent).hasSize(1);
        accept(activationToken(sent.get(0)), "chosen-by-customer-9").andExpect(status().isOk());
    }

    @Test
    void withoutATokenTheInvitationFailsAtOnceAndStaffCanRetryItOnceConfigured() throws Exception {
        int n = SEQ.incrementAndGet();
        String messageRef = JsonPath.read(addCustomer(n, "qa.notoken" + n), "$.portalInvite.messageRef");
        CommunicationDispatcher withoutToken = new CommunicationDispatcher(em, transactions, trail, rules, providers,
                false, 2, 0, 0, "http://127.0.0.1:" + PROVIDER.getAddress().getPort() + "/messages", " ");

        withoutToken.dispatch();

        assertThat(messageStatus(messageRef)).isEqualTo(CommunicationMessage.FAILED);
        assertThat(lastError(messageRef)).startsWith("Permanent:").contains("nsurely.providers.messaging.token")
                .contains("attempt 1; not retried");
        assertThat(receivedFor(messageRef)).isEmpty();

        Long id = jdbc.queryForObject("select id from com_message where record_ref = ?", Long.class, messageRef);
        mockMvc.perform(post("/communications/messages/" + id + "/retry").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        dispatcher.dispatch();
        List<JsonNode> sent = receivedFor(messageRef);
        assertThat(sent).hasSize(1);
        accept(activationToken(sent.get(0)), "chosen-by-customer-9").andExpect(status().isOk());
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────

    private String addCustomer(int n, String username) throws Exception {
        return mockMvc.perform(post("/portfolio/customers").with(signedIn("onboarding", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Qa Invite " + letters(n) + "\",\"email\":\"qa" + n + "@example.com\","
                                + "\"phone\":\"+267 71 " + (100000 + n) + "\",\"poiType\":\"Omang\",\"poiNumber\":\""
                                + String.format("%09d", 741000000 + n) + "\",\"dateOfBirth\":\"1988-03-0"
                                + (1 + n % 9) + "\",\"username\":\"" + username + "\",\"pep\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portalInvite.messageStatus").value("QUEUED"))
                .andReturn().getResponse().getContentAsString();
    }

    private String resend(String customerRef) throws Exception {
        return mockMvc.perform(post("/portfolio/customers/" + customerRef + "/portal-invite")
                        .with(signedIn("onboarding", "password")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private ResultActions accept(String token, String password) throws Exception {
        return mockMvc.perform(post("/public/portal-invite/accept").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + token + "\",\"password\":\"" + password + "\"}"));
    }

    private String messageStatus(String messageRef) {
        return jdbc.queryForObject("select status from com_message where record_ref = ?", String.class, messageRef);
    }

    private String lastError(String messageRef) {
        return jdbc.queryForObject("select last_error from com_message where record_ref = ?", String.class,
                messageRef);
    }

    private static List<JsonNode> receivedFor(String messageRef) {
        return RECEIVED.stream().filter(r -> messageRef.equals(r.path("messageRef").asText())).toList();
    }

    /** The token in the activation link of the message the provider received. */
    private static String activationToken(JsonNode request) {
        Matcher link = ACTIVATION.matcher(request.path("body").asText());
        assertThat(link.find()).as("the provider's message carries the activation link").isTrue();
        return link.group(1);
    }

    /** A name per customer that no simulated watchlist entry resembles. */
    private static String letters(int n) {
        StringBuilder out = new StringBuilder();
        for (char c : String.valueOf(n).toCharArray()) {
            out.append((char) ('A' + (c - '0')));
        }
        return out.toString();
    }

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/messages", PortalInviteDeliveryApiTest::receive);
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void receive(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            answer(exchange, 401, "{\"error\":\"unauthorised\"}");
            return;
        }
        JsonNode request = JSON.readTree(body);
        AtomicInteger outage = OUTAGES.get(request.path("messageRef").asText());
        if (outage != null && outage.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
            answer(exchange, 503, "{\"error\":\"busy\"}");
            return;
        }
        RECEIVED.add(request);
        answer(exchange, 200, "{\"providerMessageId\":\"FAKE-" + IDS.incrementAndGet() + "\"}");
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
