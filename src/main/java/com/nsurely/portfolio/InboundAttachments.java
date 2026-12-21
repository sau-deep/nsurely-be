package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * NS-SH09B-006: attachments on inbound e-mail and WhatsApp messages. Each one is checked for type and size, scanned
 * by the configured malware scanner (the mock engine until a vendor is connected), and only a CLEAN file is stored
 * (encrypted at rest like every document). An infected file is rejected and a file that could not be scanned is held
 * for a person; neither is ever served to staff from the message.
 */
@Component
public class InboundAttachments {

    static final Set<String> TYPES = Set.of("application/pdf", "image/jpeg", "image/png", "text/plain");
    static final int MAX_BYTES = 10 * 1024 * 1024;

    private final JdbcTemplate jdbc;
    private final DocumentFiles files;
    private final ObjectProvider<UploadScanner> scanners;

    public InboundAttachments(JdbcTemplate jdbc, DocumentFiles files, ObjectProvider<UploadScanner> scanners) {
        this.jdbc = jdbc;
        this.files = files;
        this.scanners = scanners;
    }

    /** [{fileName, contentType, contentBase64}]: scans and stores each attachment of inbound message {@code id}. */
    public List<Map<String, Object>> store(long inboundId, JsonNode attachments) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (attachments == null || !attachments.isArray()) {
            return out;
        }
        UploadScanner scanner = scanners.getIfUnique();
        for (JsonNode a : attachments) {
            String name = a.path("fileName").asText("attachment");
            String type = a.path("contentType").asText("application/octet-stream").toLowerCase(Locale.ROOT);
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(a.path("contentBase64").asText(""));
            } catch (IllegalArgumentException e) {
                bytes = new byte[0];
            }
            String status;
            String result;
            String detail;
            String path = null;
            if (bytes.length == 0 || bytes.length > MAX_BYTES || !TYPES.contains(type)) {
                status = "REJECTED";
                result = "NOT_SCANNED";
                detail = bytes.length == 0 ? "Empty or unreadable attachment"
                        : bytes.length > MAX_BYTES ? "Larger than 10 MB" : "Type " + type + " is not accepted";
            } else {
                UploadScanner.Verdict verdict = scanner == null ? UploadScanner.NO_SCANNER : scanner.scan(name, bytes);
                result = verdict.result();
                detail = (scanner == null ? "" : scanner.name() + ": ") + verdict.detail();
                if (UploadScanner.CLEAN.equals(result)) {
                    status = "STORED";
                    path = files.write("inbound-" + inboundId, extension(type), bytes);
                } else if (UploadScanner.INFECTED.equals(result)) {
                    status = "REJECTED";
                } else {
                    status = "HELD";
                }
            }
            jdbc.update("insert into com_inbound_attachment (inbound_id, file_name, content_type, size_bytes, sha256,"
                            + " scan_result, scan_detail, status, storage_path, received_at) values (?, ?, ?, ?, ?, ?, ?, ?,"
                            + " ?, ?)", inboundId, clip(name, 200), clip(type, 100), bytes.length, sha256(bytes), result,
                    clip(detail, 300), status, path, LocalDateTime.now());
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("fileName", name);
            v.put("status", status);
            v.put("scanResult", result);
            v.put("scanDetail", detail);
            out.add(v);
        }
        return out;
    }

    /** The attachments of an inbound message, without their content. */
    public List<Map<String, Object>> of(long inboundId) {
        return jdbc.queryForList("select id, file_name, content_type, size_bytes, sha256, scan_result, scan_detail,"
                + " status, received_at from com_inbound_attachment where inbound_id = ? order by id", inboundId).stream()
                .map(ProductControls::camel).toList();
    }

    private static String extension(String type) {
        return switch (type) {
            case "application/pdf" -> "pdf";
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            default -> "txt";
        };
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
