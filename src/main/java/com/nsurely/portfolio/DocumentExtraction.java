package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.live.ProviderHttp;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * FR-157, NS-SH09A-004, §15 document extraction: OCR and typed field extraction with source spans, confidence and
 * human verification.
 *
 * <p>The OCR engine is an external service. {@code nsurely.documents.ocr=MOCK} reads a PDF text layer locally and returns
 * sample text for an image. {@code nsurely.documents.ocr=LIVE} posts the file to {@code nsurely.providers.ocr.url} and
 * uses the text, confidence and method that service returns.
 *
 * <p>Fields are extracted per document type (identity number, names, dates, amounts, account numbers), each with the
 * span of text it came from and a confidence. Any field below the threshold ({@code nsurely.documents.ocr-review-below},
 * 0.80) routes the extraction to NEEDS_REVIEW. Nothing extracted is used until a person verifies it, correcting values
 * where needed; the verified values and who verified them are recorded beside the machine's.
 */
@Service
public class DocumentExtraction {

    static final Set<String> TYPES = Set.of("IDENTITY", "DEATH_CERTIFICATE", "MEDICAL_REPORT", "BANK_STATEMENT",
            "PAYSLIP", "OTHER");
    private static final Pattern OMANG = Pattern.compile("\\b\\d{9}\\b");
    private static final Pattern PASSPORT = Pattern.compile("\\b[A-Z]{1,2}\\d{6,8}\\b");
    private static final Pattern DATE = Pattern.compile("\\b(\\d{4}-\\d{2}-\\d{2}|\\d{1,2}[/.-]\\d{1,2}[/.-]\\d{4})\\b");
    private static final Pattern AMOUNT = Pattern.compile("\\b(?:BWP|P|USD|ZAR)\\s?([0-9][0-9,]*(?:\\.[0-9]{2})?)\\b");
    private static final Pattern ACCOUNT = Pattern.compile("(?i)account(?:\\s+(?:no|number))?\\s*[:#]?\\s*(\\d{6,16})");
    private static final Pattern NAME = Pattern.compile("(?i)(?:full\\s+)?name\\s*[:]\\s*([A-Za-z][A-Za-z' -]{2,80})");
    private static final Pattern DECEASED = Pattern.compile("(?i)deceased\\s*[:]\\s*([A-Za-z][A-Za-z' -]{2,80})");
    private static final Pattern CAUSE = Pattern.compile("(?i)cause\\s+of\\s+death\\s*[:]\\s*([^\\n.;]{3,120})");
    private static final Pattern DIAGNOSIS = Pattern.compile("(?i)diagnosis\\s*[:]\\s*([^\\n.;]{3,160})");

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final ObjectMapper mapper;
    private final ProviderHttp providers;
    private final String engine;
    private final String ocrUrl;
    private final String ocrToken;
    private final double reviewBelow;

    public DocumentExtraction(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit,
            ObjectMapper mapper, ProviderHttp providers, @Value("${nsurely.documents.ocr:MOCK}") String engine,
            @Value("${nsurely.providers.ocr.url:}") String ocrUrl,
            @Value("${nsurely.providers.ocr.token:}") String ocrToken,
            @Value("${nsurely.documents.ocr-review-below:0.80}") double reviewBelow) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.mapper = mapper;
        this.providers = providers;
        this.engine = engine;
        this.ocrUrl = ocrUrl;
        this.ocrToken = ocrToken;
        this.reviewBelow = reviewBelow;
    }

    /** What the OCR engine read: the text and how sure it is of it. */
    record Recognised(String text, double confidence, String method) {
    }

    /** {documentType, ownerRef?, fileName, contentType, contentBase64}: reads and extracts a document. */
    @Transactional
    public Map<String, Object> extract(JsonNode body) {
        AppUser user = user();
        String type = required(body, "documentType").toUpperCase(Locale.ROOT);
        if (!TYPES.contains(type)) {
            throw new InvalidFieldException("documentType", "documentType must be one of " + String.join(", ",
                    TYPES.stream().sorted().toList()) + ".");
        }
        String fileName = required(body, "fileName");
        String contentType = text(body, "contentType") == null ? guessType(fileName) : text(body, "contentType");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(required(body, "contentBase64"));
        } catch (IllegalArgumentException e) {
            throw new InvalidFieldException("contentBase64", "contentBase64 is not valid base64.");
        }
        if (bytes.length == 0 || bytes.length > 10 * 1024 * 1024) {
            throw new InvalidFieldException("contentBase64", "The file must be between 1 byte and 10 MB.");
        }
        Recognised read;
        String engineLabel;
        if ("LIVE".equalsIgnoreCase(engine)) {
            if (ocrUrl == null || ocrUrl.isBlank()) {
                throw new ConflictException("OCR is LIVE but nsurely.providers.ocr.url is empty.");
            }
            com.fasterxml.jackson.databind.JsonNode recognised = providers.post(ocrUrl, ocrToken, Map.of(
                    "documentType", type, "fileName", fileName, "contentType", contentType, "contentBase64",
                    Base64.getEncoder().encodeToString(bytes)));
            read = new Recognised(recognised.path("text").asText(""), recognised.path("confidence").asDouble(0),
                    recognised.path("method").asText("Live OCR"));
            engineLabel = "Live OCR";
        } else if (!"MOCK".equalsIgnoreCase(engine)) {
            throw new ConflictException("No OCR engine is connected (nsurely.documents.ocr=" + engine + ").");
        } else {
            read = recognise(bytes, contentType, type);
            engineLabel = "nsurely mock OCR 1.0 (dummy vendor adapter)";
        }
        List<Map<String, Object>> fields = fields(type, read);
        double overall = fields.stream().mapToDouble(f -> ((Number) f.get("confidence")).doubleValue()).min()
                .orElse(read.confidence());
        String status = fields.isEmpty() || overall < reviewBelow ? "NEEDS_REVIEW" : "EXTRACTED";
        Integer count = jdbc.queryForObject("select count(*) from doc_extraction", Integer.class);
        String ref = String.format("EXT-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into doc_extraction (record_ref, document_type, owner_ref, file_name, content_type, engine,"
                        + " method, content_sha256, text_excerpt, overall_confidence, status, fields_json, created_by,"
                        + " created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ref, type, text(body, "ownerRef"), clip(fileName, 200), clip(contentType, 100),
                engineLabel, read.method(), sha256(bytes), clip(read.text(), 2000),
                java.math.BigDecimal.valueOf(overall).setScale(3, java.math.RoundingMode.HALF_UP), status,
                json(fields), user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Document extracted", "Extraction", ref, type + " · " + fields.size()
                + " field(s) · " + status);
        return view(row(ref));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> extractions(String status) {
        user();
        List<Map<String, Object>> rows = status == null || status.isBlank()
                ? jdbc.queryForList("select * from doc_extraction order by id desc")
                : jdbc.queryForList("select * from doc_extraction where status = ? order by id desc",
                        status.toUpperCase(Locale.ROOT));
        return rows.stream().map(this::view).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> extraction(String ref) {
        user();
        return view(row(ref));
    }

    /** {fields: {name: value}, note?}: a person confirms or corrects the extracted values. */
    @Transactional
    public Map<String, Object> verify(String ref, JsonNode body) {
        AppUser user = user();
        Map<String, Object> row = row(ref);
        if ("VERIFIED".equals(col(row, "status"))) {
            throw new ConflictException(ref + " is already verified.");
        }
        JsonNode given = body == null ? null : body.get("fields");
        if (given == null || !given.isObject()) {
            throw new InvalidFieldException("fields", "fields is required: the verified value of each field.");
        }
        ObjectNode verified = mapper.createObjectNode();
        List<String> corrected = new ArrayList<>();
        JsonNode machine = parse(String.valueOf(col(row, "fields_json")));
        for (JsonNode f : machine) {
            String name = f.path("name").asText();
            String value = given.hasNonNull(name) ? given.get(name).asText() : f.path("value").asText();
            verified.put(name, value);
            if (!value.equals(f.path("value").asText())) {
                corrected.add(name);
            }
        }
        given.fieldNames().forEachRemaining(n -> {
            if (!verified.has(n)) {
                verified.put(n, given.get(n).asText());
                corrected.add(n);
            }
        });
        jdbc.update("update doc_extraction set status = 'VERIFIED', verified_fields_json = ?, corrected_fields = ?,"
                        + " verified_by = ?, verified_at = ?, verification_note = ? where record_ref = ?",
                verified.toString(), clip(String.join(",", corrected), 500), user.getUsername(), LocalDateTime.now(),
                clip(text(body, "note"), 500), ref);
        audit.record(user.getUsername(), "Extraction verified", "Extraction", ref, corrected.isEmpty()
                ? "All values confirmed" : "Corrected: " + String.join(", ", corrected));
        return view(row(ref));
    }

    // ── the mock engine ───────────────────────────────────────────────────────────────────────────

    Recognised recognise(byte[] bytes, String contentType, String type) {
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("pdf")) {
            String text = DocumentText.extract(bytes, "application/pdf");
            if (text != null && !text.isBlank()) {
                return new Recognised(text, 0.97, "PDF text layer");
            }
            return new Recognised(sample(type), 0.55, "Mock OCR of a scanned PDF (sample text)");
        }
        if (ct.startsWith("text/")) {
            return new Recognised(new String(bytes, StandardCharsets.UTF_8), 0.99, "Plain text");
        }
        // An image: the dummy engine cannot read pixels, so it returns its sample for the type at low confidence.
        return new Recognised(sample(type), 0.55, "Mock OCR of an image (sample text)");
    }

    private static String sample(String type) {
        return switch (type) {
            case "IDENTITY" -> "REPUBLIC OF BOTSWANA NATIONAL IDENTITY CARD Name: Sample Person Omang 123456789"
                    + " Date of birth: 1985-04-12";
            case "DEATH_CERTIFICATE" -> "DEATH CERTIFICATE Deceased: Sample Person Date of death: 2026-10-01"
                    + " Cause of death: natural causes";
            case "MEDICAL_REPORT" -> "MEDICAL REPORT Name: Sample Person Date: 2026-10-05 Diagnosis: hypertension";
            case "BANK_STATEMENT" -> "BANK STATEMENT Name: Sample Person Account number: 62012345678 Balance BWP 1,250.00";
            case "PAYSLIP" -> "PAYSLIP Name: Sample Person Period: 2026-10-31 Gross pay BWP 18,500.00";
            default -> "DOCUMENT Name: Sample Person Date: 2026-10-01";
        };
    }

    /** Typed fields with their source span and confidence. */
    List<Map<String, Object>> fields(String type, Recognised read) {
        List<Map<String, Object>> out = new ArrayList<>();
        String t = read.text() == null ? "" : read.text();
        double base = read.confidence();
        switch (type) {
            case "IDENTITY" -> {
                add(out, "fullName", NAME, t, 1, base * 0.95);
                if (!add(out, "omangNumber", OMANG, t, 0, base)) {
                    add(out, "passportNumber", PASSPORT, t, 0, base * 0.9);
                }
                add(out, "dateOfBirth", DATE, t, 1, base * 0.9);
            }
            case "DEATH_CERTIFICATE" -> {
                add(out, "deceasedName", DECEASED, t, 1, base * 0.95);
                add(out, "dateOfDeath", DATE, t, 1, base * 0.9);
                add(out, "causeOfDeath", CAUSE, t, 1, base * 0.8);
            }
            case "MEDICAL_REPORT" -> {
                add(out, "patientName", NAME, t, 1, base * 0.9);
                add(out, "reportDate", DATE, t, 1, base * 0.9);
                add(out, "diagnosis", DIAGNOSIS, t, 1, base * 0.75);
            }
            case "BANK_STATEMENT" -> {
                add(out, "accountHolder", NAME, t, 1, base * 0.9);
                add(out, "accountNumber", ACCOUNT, t, 1, base * 0.95);
                add(out, "amount", AMOUNT, t, 1, base * 0.9);
            }
            case "PAYSLIP" -> {
                add(out, "employeeName", NAME, t, 1, base * 0.9);
                add(out, "periodEnd", DATE, t, 1, base * 0.9);
                add(out, "grossPay", AMOUNT, t, 1, base * 0.9);
            }
            default -> {
                add(out, "name", NAME, t, 1, base * 0.85);
                add(out, "date", DATE, t, 1, base * 0.85);
            }
        }
        return out;
    }

    private static boolean add(List<Map<String, Object>> out, String name, Pattern p, String text, int group,
            double confidence) {
        Matcher m = p.matcher(text);
        if (!m.find()) {
            return false;
        }
        int g = Math.min(group, m.groupCount());
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", name);
        f.put("value", m.group(g).trim());
        f.put("sourceStart", m.start(g));
        f.put("sourceEnd", m.end(g));
        f.put("sourceText", text.substring(Math.max(0, m.start() - 10), Math.min(text.length(), m.end() + 10)));
        f.put("confidence", Math.round(confidence * 1000) / 1000.0);
        out.add(f);
        return true;
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(r, "record_ref"));
        v.put("documentType", col(r, "document_type"));
        v.put("ownerRef", col(r, "owner_ref"));
        v.put("fileName", col(r, "file_name"));
        v.put("engine", col(r, "engine"));
        v.put("method", col(r, "method"));
        v.put("sha256", col(r, "content_sha256"));
        v.put("textExcerpt", col(r, "text_excerpt"));
        v.put("overallConfidence", col(r, "overall_confidence"));
        v.put("status", col(r, "status"));
        v.put("fields", parse(String.valueOf(col(r, "fields_json"))));
        Object verified = col(r, "verified_fields_json");
        v.put("verifiedFields", verified == null ? null : parse(verified.toString()));
        v.put("correctedFields", col(r, "corrected_fields"));
        v.put("createdBy", col(r, "created_by"));
        v.put("createdAt", col(r, "created_at"));
        v.put("verifiedBy", col(r, "verified_by"));
        v.put("verifiedAt", col(r, "verified_at"));
        return v;
    }

    private Map<String, Object> row(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from doc_extraction where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Extraction " + ref + " not found");
        }
        return rows.get(0);
    }

    private JsonNode parse(String json) {
        try {
            return json == null || "null".equals(json) ? mapper.createArrayNode() : mapper.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return mapper.createArrayNode();
        }
    }

    private String json(List<Map<String, Object>> fields) {
        ArrayNode a = mapper.valueToTree(fields);
        return a.toString();
    }

    private AppUser user() {
        AppUser user = security.authenticatedUser();
        user.validateHasAnyPermission("RELEASE_DOCUMENT", "ASSESS_CLAIM", "UPDATE_CUSTOMER", "UNDERWRITE_APPLICATION");
        return user;
    }

    private static String guessType(String fileName) {
        String f = fileName.toLowerCase(Locale.ROOT);
        return f.endsWith(".pdf") ? "application/pdf" : f.endsWith(".png") ? "image/png"
                : f.endsWith(".jpg") || f.endsWith(".jpeg") ? "image/jpeg" : f.endsWith(".txt") ? "text/plain"
                : "application/octet-stream";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String required(JsonNode body, String field) {
        String v = text(body, field);
        if (v == null) {
            throw new InvalidFieldException(field, field + " is required.");
        }
        return v;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
