package com.nsurely.distribution;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.portfolio.DocumentCustody;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

/** SCRUM-79: onboarding documents of agents and brokers: upload, quarantine, scoped access, masking and versions. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-onboarding-documents",
        "nsurely.documents.dir=target/test-documents/onboarding"})
@AutoConfigureMockMvc
class OnboardingDocumentApiTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String REFERENCE = "BW-LIC-778812345";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OnboardingDocuments documents;

    // ── quarantine and approval ──────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"AGENT", "BROKER"})
    void anUploadIsHeldUntilSomeoneElseReleasesItAndOnlyThenCountsForApproval(String type) throws Exception {
        String ref = intermediary(type);
        byte[] file = pdf("licence " + ref);
        staffUpload(ref, "Licence", "licence.pdf", file).andExpect(status().isOk())
                .andExpect(jsonPath("$.intermediaryType").value(type))
                .andExpect(jsonPath("$.documents.length()").value(1))
                .andExpect(jsonPath("$.documents[0].usableForApproval").value(false))
                .andExpect(jsonPath("$.documents[0].replaceable").value(false))
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("QUARANTINED"))
                .andExpect(jsonPath("$.documents[0].versions[0].canOpen").value(false))
                .andExpect(jsonPath("$.documents[0].versions[0].uploadedBy").value("admin"))
                .andExpect(jsonPath("$.documents[0].versions[0].uploadedAt").isNotEmpty())
                .andExpect(jsonPath("$.documents[0].versions[0].sha256").value(DocumentCustody.sha256(file)));
        long id = latest(ref, "Licence");

        openAs("admin", ref, id).andExpect(status().isConflict());
        assertThatThrownBy(() -> documents.requireUsableForApproval(ref, List.of(id)))
                .isInstanceOf(ConflictException.class).hasMessageContaining("quarantine");
        decide("admin", id, "release").andExpect(status().isForbidden()); // the uploader

        decide("secadmin", id, "release").andExpect(status().isOk())
                .andExpect(jsonPath("$.ownerKind").value("INTERMEDIARY"));
        list(ref).andExpect(jsonPath("$.documents[0].usableForApproval").value(true))
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("CURRENT"))
                // Nothing scanned it, so it is never called clean.
                .andExpect(jsonPath("$.documents[0].versions[0].scanStatus").value("RELEASED_UNSCANNED"))
                .andExpect(jsonPath("$.documents[0].versions[0].decidedBy").value("secadmin"));
        documents.requireUsableForApproval(ref, List.of(id));

        openAs("admin", ref, id).andExpect(status().isOk())
                .andExpect(content().contentType("application/pdf")).andExpect(content().bytes(file))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Disposition", startsWith("inline")));
        mockMvc.perform(get(path(ref) + "/" + id + "/file?download=true").with(signedIn("admin", "password")))
                .andExpect(header().string("Content-Disposition", startsWith("attachment")));
        assertThat(jdbc.queryForObject("select count(*) from document_access_log where document_kind ="
                + " 'INTERMEDIARY' and document_id = ? and username = 'admin'", Long.class, id)).isEqualTo(2);
        decide("secadmin", id, "reject").andExpect(status().isConflict()); // already decided
    }

    @Test
    void anUnsafeFileIsRejectedAtOnceAndARefusedOneIsKeptWithItsReason() throws Exception {
        String ref = intermediary("AGENT");
        staffUpload(ref, "Licence", "licence.pdf",
                pdf("X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("REJECTED"))
                .andExpect(jsonPath("$.documents[0].versions[0].decisionNote").value(containsString("Malware")))
                .andExpect(jsonPath("$.documents[0].usableForApproval").value(false));
        long infected = latest(ref, "Licence");
        openAs("admin", ref, infected).andExpect(status().isConflict());
        assertThatThrownBy(() -> documents.requireUsableForApproval(ref, List.of(infected)))
                .isInstanceOf(ConflictException.class);

        // The corrected file is the next version; a person refuses that one too, and both stay on record.
        staffReplace(ref, infected, pdf("second")).andExpect(status().isOk());
        long second = latest(ref, "Licence");
        decide("secadmin", second, "reject").andExpect(status().isOk());
        list(ref).andExpect(jsonPath("$.documents.length()").value(1))
                .andExpect(jsonPath("$.documents[0].versions.length()").value(2))
                .andExpect(jsonPath("$.documents[0].versions[0].decisionNote").value("Checked against the register"));
        openAs("admin", ref, second).andExpect(status().isConflict());
    }

    // ── replacements ─────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"AGENT", "BROKER"})
    void aReplacementSupersedesOnlyOnceReleasedAndTheEarlierVersionIsKept(String type) throws Exception {
        String ref = intermediary(type);
        byte[] first = pdf("first " + ref);
        byte[] second = pdf("second " + ref);
        staffUpload(ref, "Licence", "licence.pdf", first).andExpect(status().isOk());
        long one = latest(ref, "Licence");
        // Not while the first is still being checked, and not as a second separate licence.
        staffReplace(ref, one, second).andExpect(status().isConflict());
        decide("secadmin", one, "release").andExpect(status().isOk());
        staffUpload(ref, "Licence", "licence.pdf", second).andExpect(status().isConflict());

        replace("admin", path(ref) + "/" + one + "/replace", second, "").andExpect(status().isUnprocessableEntity());
        staffReplace(ref, one, second).andExpect(status().isOk());
        long two = latest(ref, "Licence");
        // The new version waits; the released one stays current and usable meanwhile.
        list(ref).andExpect(jsonPath("$.documents[0].usableForApproval").value(true))
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("QUARANTINED"))
                .andExpect(jsonPath("$.documents[0].versions[1].status").value("CURRENT"));
        staffReplace(ref, one, pdf("third")).andExpect(status().isConflict());

        decide("secadmin", two, "release").andExpect(status().isOk());
        list(ref).andExpect(jsonPath("$.documents.length()").value(1))
                .andExpect(jsonPath("$.documents[0].versions[0].version").value(2))
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("CURRENT"))
                .andExpect(jsonPath("$.documents[0].versions[0].changeReason").value("Renewed for the new year"))
                .andExpect(jsonPath("$.documents[0].versions[1].version").value(1))
                .andExpect(jsonPath("$.documents[0].versions[1].status").value("SUPERSEDED"))
                .andExpect(jsonPath("$.documents[0].versions[1].supersededAt").isNotEmpty())
                .andExpect(jsonPath("$.documents[0].versions[1].uploadedBy").value("admin"))
                .andExpect(jsonPath("$.documents[0].versions[1].sha256").value(DocumentCustody.sha256(first)));
        openAs("admin", ref, one).andExpect(status().isOk()).andExpect(content().bytes(first));
        openAs("admin", ref, two).andExpect(status().isOk()).andExpect(content().bytes(second));
        assertThatThrownBy(() -> documents.requireUsableForApproval(ref, List.of(two, one)))
                .isInstanceOf(ConflictException.class).hasMessageContaining("newer version");
        staffReplace(ref, one, pdf("from a stale screen")).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select superseded_by from dist_onboarding_document where id = ?", Long.class,
                one)).isEqualTo(two);
    }

    // ── validation ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void invalidFilesAndDetailsAreRefusedAndNothingIsStored() throws Exception {
        String ref = intermediary("AGENT");
        staffUpload(ref, "Licence", "licence.txt", "plain".getBytes(StandardCharsets.US_ASCII))
                .andExpect(status().isUnprocessableEntity());
        staffUpload(ref, "Licence", "licence.pdf", new byte[] {'M', 'Z', 0, 1})
                .andExpect(status().isUnprocessableEntity());
        staffUpload(ref, "Licence", "licence.png", pdf("wrong name")).andExpect(status().isUnprocessableEntity());
        staffUpload(ref, "Licence", "licence.pdf", new byte[0]).andExpect(status().isUnprocessableEntity());
        byte[] large = java.util.Arrays.copyOf(pdf("large"), 10 * 1024 * 1024 + 1);
        staffUpload(ref, "Licence", "licence.pdf", large).andExpect(status().isUnprocessableEntity());
        staffUpload(ref, "Selfie", "selfie.pdf", pdf("x")).andExpect(status().isUnprocessableEntity());
        // A broker's document type is not offered to an agent.
        staffUpload(ref, "Certificate of incorporation", "cert.pdf", pdf("x"))
                .andExpect(status().isUnprocessableEntity());

        LocalDate today = LocalDate.now();
        details(ref, "", REFERENCE, today.minusDays(1).toString(), today.plusYears(1).toString());
        details(ref, "Regulator", "", today.minusDays(1).toString(), today.plusYears(1).toString());
        details(ref, "Regulator", REFERENCE, "", today.plusYears(1).toString());
        details(ref, "Regulator", REFERENCE, today.plusDays(1).toString(), today.plusYears(1).toString());
        details(ref, "Regulator", REFERENCE, today.minusDays(1).toString(), "");
        details(ref, "Regulator", REFERENCE, today.minusYears(2).toString(), today.minusDays(1).toString());
        details(ref, "Regulator", REFERENCE, today.minusDays(1).toString(), today.minusDays(1).toString());
        details(ref, "Regulator", REFERENCE, "31/12/2020", today.plusYears(1).toString());

        list(ref).andExpect(jsonPath("$.documents.length()").value(0));
        assertThat(jdbc.queryForObject("select count(*) from doc_quarantine where owner_ref = ?", Long.class, ref))
                .isZero();
        staffUpload("INT-99999", "Licence", "licence.pdf", pdf("x")).andExpect(status().isNotFound());
    }

    @Test
    void anExpiredOrTamperedDocumentCannotBeUsedForApproval() throws Exception {
        String ref = intermediary("BROKER");
        long id = released(ref, "Licence");
        jdbc.update("update dist_onboarding_document set expiry_date = ? where id = ?", LocalDate.now(), id);
        documents.requireUsableForApproval(ref, List.of(id)); // valid through its expiry date
        jdbc.update("update dist_onboarding_document set expiry_date = ? where id = ?", LocalDate.now().minusDays(1), id);
        list(ref).andExpect(jsonPath("$.documents[0].usableForApproval").value(false))
                .andExpect(jsonPath("$.documents[0].blockedReason").value(containsString("expired")));
        assertThatThrownBy(() -> documents.requireUsableForApproval(ref, List.of(id)))
                .isInstanceOf(ConflictException.class).hasMessageContaining("expired");

        jdbc.update("update dist_onboarding_document set expiry_date = null where id = ?", id);
        String stored = jdbc.queryForObject("select storage_path from dist_onboarding_document where id = ?",
                String.class, id);
        assertThat(stored).startsWith("intermediaries/");
        Files.write(Path.of("target/test-documents/onboarding", stored), pdf("swapped"));
        openAs("admin", ref, id).andExpect(status().isConflict());
        assertThatThrownBy(() -> documents.requireUsableForApproval(ref, List.of(id)))
                .isInstanceOf(ConflictException.class);
    }

    // ── access ───────────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"AGENT", "BROKER"})
    void aPartnerReachesOnlyItsOwnDocuments(String type) throws Exception {
        String mine = intermediary(type);
        String other = intermediary(type);
        String me = login(mine);
        String them = login(other);
        String details = mockMvc.perform(form(multipart("/ops/portal/documents"), "licence.pdf", pdf("mine"))
                        .param("documentType", "Licence")
                        // A request cannot choose whose record it lands on.
                        .param("intermediaryRef", other).param("ref", other).with(signedIn(me, "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intermediaryRef").value(mine))
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("QUARANTINED"))
                .andExpect(jsonPath("$.documents[0].versions[0].uploadId").isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertThat(details).doesNotContain(REFERENCE);
        long id = latest(mine, "Licence");
        portal(me, "/" + id + "/file").andExpect(status().isConflict());
        decide(me, id, "release").andExpect(status().isForbidden());
        decide("secadmin", id, "release").andExpect(status().isOk());

        portal(me, "/" + id + "/file").andExpect(status().isOk()).andExpect(content().bytes(pdf("mine")));
        portal(me, "").andExpect(jsonPath("$.documents[0].versions[0].decidedBy").value("Insurer"))
                .andExpect(jsonPath("$.documents[0].versions[0].decisionNote").isEmpty());
        // The other account sees nothing, and guessing the id answers as if it did not exist.
        portal(them, "").andExpect(status().isOk()).andExpect(jsonPath("$.documents.length()").value(0));
        portal(them, "/" + id + "/file").andExpect(status().isNotFound());
        replace(them, "/ops/portal/documents/" + id + "/replace", pdf("theirs"), "Taking it over")
                .andExpect(status().isNotFound());
        // Nor can a partner use the staff routes, even for its own record.
        mockMvc.perform(get(path(mine)).with(signedIn(me, "password"))).andExpect(status().isForbidden());
        openAs(me, mine, id).andExpect(status().isForbidden());
        // On the staff side a document is found only under its own intermediary.
        openAs("admin", other, id).andExpect(status().isNotFound());
        assertThatThrownBy(() -> documents.requireUsableForApproval(other, List.of(id)))
                .isInstanceOf(NotFoundException.class);

        replace(me, "/ops/portal/documents/" + id + "/replace", pdf("renewed"), "Renewed for the new year")
                .andExpect(status().isOk()).andExpect(jsonPath("$.documents[0].versions.length()").value(2));
        // Suspending the appointment closes the portal, these documents included.
        jdbc.update("update dist_intermediary set status = 'SUSPENDED' where record_ref = ?", mine);
        portal(me, "").andExpect(status().isForbidden());
        portal(me, "/" + id + "/file").andExpect(status().isForbidden());
    }

    @Test
    void otherPartnersCustomersStaffWithoutThePermissionAndAnonymousCallersAreRefused() throws Exception {
        String ref = intermediary("AGENT");
        long id = released(ref, "Licence");
        for (String user : List.of("employer", "lender")) {
            portal(user, "").andExpect(status().isForbidden());
            portal(user, "/" + id + "/file").andExpect(status().isForbidden());
        }
        for (String user : List.of("support", "onboarding", "assessor", "customer")) {
            mockMvc.perform(get(path(ref)).with(signedIn(user, "password"))).andExpect(status().isForbidden());
            openAs(user, ref, id).andExpect(status().isForbidden());
            upload(user, ref, "Proof of address", "proof.pdf", pdf("x")).andExpect(status().isForbidden());
        }
        mockMvc.perform(get(path(ref))).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/ops/portal/documents")).andExpect(status().isUnauthorized());
        // The onboarding team releases customer evidence; without distribution access it neither sees nor decides this.
        upload("admin", ref, "Proof of address", "proof.pdf", pdf("x")).andExpect(status().isOk());
        decide("onboarding", latest(ref, "Proof of address"), "release").andExpect(status().isForbidden());
        mockMvc.perform(get("/portfolio/document-quarantine").with(signedIn("onboarding", "password")))
                .andExpect(jsonPath("$[*].ownerRef").value(not(hasItem(ref))));
    }

    @Test
    void aReaderListsDocumentsButOpensNoSensitiveOneAndNeverSeesAFullReference() throws Exception {
        String ref = intermediary("AGENT");
        long licence = released(ref, "Licence");
        long identity = released(ref, "Identity document");
        String reader = user("reader" + SEQUENCE.incrementAndGet());
        jdbc.update("insert into app_role (name, description, disabled, desk_access) values (?, 'test', false, true)",
                reader);
        jdbc.update("insert into app_role_permission (role_id, permission_id) select r.id, p.id from app_role r join"
                + " app_permission p on p.code = 'READ_DISTRIBUTION' where r.name = ?", reader);
        role(reader, reader);

        String body = mockMvc.perform(get(path(ref)).with(signedIn(reader, "password"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(REFERENCE).contains("••••2345");
        openAs(reader, ref, licence).andExpect(status().isOk());
        openAs(reader, ref, identity).andExpect(status().isForbidden());
        mockMvc.perform(get(path(ref) + "/" + licence + "/reference").with(signedIn(reader, "password")))
                .andExpect(status().isForbidden());
        upload(reader, ref, "Proof of address", "p.pdf", pdf("x")).andExpect(status().isForbidden());

        mockMvc.perform(get(path(ref) + "/" + licence + "/reference").with(signedIn("admin", "password")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.reference").value(REFERENCE));
        assertThat(jdbc.queryForObject("select count(*) from audit_evidence where action ="
                + " 'Onboarding document reference viewed' and entity_ref = ?", Long.class, ref)).isEqualTo(1);
    }

    @Test
    void numbersInFileNamesAreMaskedEverywhereAndReferencesStayOutOfTheAudit() throws Exception {
        String ref = intermediary("AGENT");
        staffUpload(ref, "Identity document", "omang-123456789.pdf", pdf("id")).andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[0].classification").value("Sensitive: identity"))
                .andExpect(jsonPath("$.documents[0].versions[0].fileName").value("omang-xxxxx6789.pdf"));
        assertThat(jdbc.queryForObject("select file_name from doc_quarantine where owner_ref = ?", String.class, ref))
                .isEqualTo("omang-xxxxx6789.pdf");
        for (Map<String, Object> row : jdbc.queryForList("select * from audit_evidence where entity_ref = ?", ref)) {
            assertThat(row.toString()).doesNotContain("123456789").doesNotContain(REFERENCE);
        }
        assertThat(OnboardingDocuments.mask("12345")).isEqualTo("••••");
    }

    @Test
    void theseFilesStayApartFromCustomerAndApplicationEvidence() throws Exception {
        String ref = intermediary("BROKER");
        released(ref, "Licence");
        assertThat(jdbc.queryForObject("select count(*) from pty_identity_document where customer_ref = ?", Long.class,
                ref)).isZero();
        mockMvc.perform(get("/ops/documents").with(signedIn("admin", "password"))).andExpect(status().isOk())
                .andExpect(content().string(not(containsString(ref))));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private String intermediary(String type) throws Exception {
        int n = SEQUENCE.incrementAndGet();
        return JsonPath.read(mockMvc.perform(post("/distribution/intermediaries").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Synthetic " + type + " " + n + "\",\"type\":\"" + type
                                + "\",\"licenceNumber\":\"ONB-" + n + "\",\"appointmentExpiry\":\""
                                + LocalDate.now().plusYears(1) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
    }

    /** A partner login linked to the intermediary (password "password", like the demo logins). */
    private String login(String ref) {
        String name = user("partner" + SEQUENCE.incrementAndGet());
        role(name, "Agent / Broker");
        jdbc.update("insert into portal_account (username, portal_type, scope_ref) values (?, 'AGENT', ?)", name, ref);
        return name;
    }

    private String user(String name) {
        jdbc.update("insert into app_user (username, password, enabled) select ?, password, true from app_user where"
                + " username = 'agent'", name);
        return name;
    }

    private void role(String user, String role) {
        jdbc.update("insert into app_user_role (user_id, role_id) select u.id, r.id from app_user u, app_role r where"
                + " u.username = ? and r.name = ?", user, role);
    }

    private long released(String ref, String type) throws Exception {
        staffUpload(ref, type, "file.pdf", pdf(type)).andExpect(status().isOk());
        long id = latest(ref, type);
        decide("secadmin", id, "release").andExpect(status().isOk());
        return id;
    }

    private long latest(String ref, String type) {
        return jdbc.queryForObject("select max(d.id) from dist_onboarding_document d join dist_intermediary i on"
                + " i.id = d.intermediary_id where i.record_ref = ? and d.document_type = ?", Long.class, ref, type);
    }

    private ResultActions decide(String user, long documentId, String verdict) throws Exception {
        Long upload = jdbc.queryForObject("select upload_id from dist_onboarding_document where id = ?", Long.class,
                documentId);
        return mockMvc.perform(post("/portfolio/document-quarantine/" + upload + "/" + verdict)
                .with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"Checked against the register\",\"reason\":\"Checked against the register\"}"));
    }

    private ResultActions staffUpload(String ref, String type, String name, byte[] bytes) throws Exception {
        return upload("admin", ref, type, name, bytes);
    }

    private ResultActions upload(String user, String ref, String type, String name, byte[] bytes) throws Exception {
        return mockMvc.perform(form(multipart(path(ref)), name, bytes).param("documentType", type)
                .with(signedIn(user, "password")));
    }

    private ResultActions staffReplace(String ref, long id, byte[] bytes) throws Exception {
        return replace("admin", path(ref) + "/" + id + "/replace", bytes, "Renewed for the new year");
    }

    private ResultActions replace(String user, String path, byte[] bytes, String reason) throws Exception {
        return mockMvc.perform(form(multipart(path), "licence-new.pdf", bytes).param("reason", reason)
                .with(signedIn(user, "password")));
    }

    private void details(String ref, String issuer, String reference, String issued, String expires) throws Exception {
        mockMvc.perform(multipart(path(ref)).file(new MockMultipartFile("file", "licence.pdf", null, pdf("x")))
                        .param("documentType", "Licence").param("issuer", issuer).param("reference", reference)
                        .param("issueDate", issued).param("expiryDate", expires).with(signedIn("admin", "password")))
                .andExpect(status().isUnprocessableEntity());
    }

    private static MockMultipartHttpServletRequestBuilder form(MockMultipartHttpServletRequestBuilder request,
            String name, byte[] bytes) {
        request.file(new MockMultipartFile("file", name, "application/octet-stream", bytes));
        request.param("issuer", "Regulator").param("reference", REFERENCE)
                .param("issueDate", LocalDate.now().minusDays(30).toString())
                .param("expiryDate", LocalDate.now().plusYears(1).toString());
        return request;
    }

    private ResultActions list(String ref) throws Exception {
        return mockMvc.perform(get(path(ref)).with(signedIn("admin", "password"))).andExpect(status().isOk());
    }

    private ResultActions openAs(String user, String ref, long id) throws Exception {
        return mockMvc.perform(get(path(ref) + "/" + id + "/file").with(signedIn(user, "password")));
    }

    private ResultActions portal(String user, String path) throws Exception {
        return mockMvc.perform(get("/ops/portal/documents" + path).with(signedIn(user, "password")));
    }

    private static String path(String ref) {
        return "/distribution/intermediaries/" + ref + "/documents";
    }

    private static byte[] pdf(String text) {
        return ("%PDF-1.4\n% " + text + "\n").getBytes(StandardCharsets.US_ASCII);
    }
}
