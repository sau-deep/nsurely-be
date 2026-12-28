package com.nsurely.platform;

import com.nsurely.common.BusinessTime;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Local stand-ins for the stores and models an insurer would host: a secret box with key rotation, an object store,
 * a labelled lapse and fraud score, and a backup copy of the loaded book that is restored and checked.
 */
@Service
public class LocalStandIns {

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final SecureRandom random = new SecureRandom();

    public LocalStandIns(JdbcTemplate jdbc, PlatformSecurityContext security) {
        this.jdbc = jdbc;
        this.security = security;
    }

    @Transactional
    public Map<String, Object> putSecret(String name, String value) {
        require("MANAGE_CONFIG");
        String cipher = encrypt(value, key());
        jdbc.update("delete from ops_secret where secret_name = ?", name);
        jdbc.update("insert into ops_secret (secret_name, cipher_text, rotation_count, rotated_on) values (?, ?, 0, ?)",
                name, cipher, BusinessTime.today());
        return Map.of("name", name, "stored", true, "rotations", 0);
    }

    @Transactional
    public Map<String, Object> rotateSecret(String name, String value) {
        require("MANAGE_CONFIG");
        Integer found = jdbc.queryForObject("select count(*) from ops_secret where secret_name = ?", Integer.class, name);
        if (found == null || found == 0) {
            throw new NotFoundException("Secret " + name + " is not stored");
        }
        byte[] next = new byte[32];
        random.nextBytes(next);
        List<Map<String, Object>> rows = jdbc.queryForList("select secret_name, cipher_text from ops_secret");
        byte[] current = key();
        jdbc.update("update ops_data_key set secret_key = ?, rotated_on = ? where id = 1",
                Base64.getEncoder().encodeToString(next), BusinessTime.today());
        for (Map<String, Object> row : rows) {
            String secretName = String.valueOf(row.get("secret_name"));
            String plain = secretName.equals(name) ? value : decrypt(String.valueOf(row.get("cipher_text")), current);
            jdbc.update("update ops_secret set cipher_text = ?, rotation_count = rotation_count + 1, rotated_on = ?"
                    + " where secret_name = ?", encrypt(plain, next), BusinessTime.today(), secretName);
        }
        Integer count = jdbc.queryForObject("select rotation_count from ops_secret where secret_name = ?", Integer.class,
                name);
        return Map.of("name", name, "stored", true, "rotations", count == null ? 1 : count, "keyRotated", true);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> secret(String name) {
        require("MANAGE_CONFIG");
        List<String> rows = jdbc.query("select cipher_text from ops_secret where secret_name = ?",
                (rs, n) -> rs.getString(1), name);
        if (rows.isEmpty()) {
            throw new NotFoundException("Secret " + name + " is not stored");
        }
        return Map.of("name", name, "value", decrypt(rows.get(0), key()));
    }

    @Transactional
    public Map<String, Object> putObject(String key, String body) {
        require("MANAGE_CONFIG");
        jdbc.update("delete from ops_object where object_key = ?", key);
        jdbc.update("insert into ops_object (object_key, body, stored_on) values (?, ?, ?)", key, body,
                BusinessTime.today());
        return Map.of("key", key, "bytes", body.length(), "stored", true);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> object(String key) {
        require("READ_AUDIT");
        List<String> rows = jdbc.query("select body from ops_object where object_key = ?", (rs, n) -> rs.getString(1),
                key);
        if (rows.isEmpty()) {
            throw new NotFoundException("Object " + key + " is not stored");
        }
        return Map.of("key", key, "body", rows.get(0));
    }

    /** A labelled score. LAPSE uses months since last premium. FRAUD uses claim count. Coefficients are the demo set. */
    @Transactional
    public Map<String, Object> score(String model, String subjectRef, int signal) {
        require("MANAGE_METRIC");
        String code = model.toUpperCase(Locale.ROOT);
        double raw = switch (code) {
            case "LAPSE" -> Math.min(1d, Math.max(0, signal) / 24d);
            case "FRAUD" -> Math.min(1d, Math.max(0, signal) / 5d);
            default -> throw new IllegalArgumentException("model is LAPSE or FRAUD");
        };
        String band = raw >= 0.6d ? "HIGH" : "LOW";
        jdbc.update("insert into ops_risk_score (model_code, subject_ref, score, band, demo_model, scored_on)"
                + " values (?, ?, ?, ?, ?, ?)", code, subjectRef, raw, band, true, BusinessTime.today());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("model", code);
        out.put("subjectRef", subjectRef);
        out.put("score", raw);
        out.put("band", band);
        out.put("demoModel", true);
        return out;
    }

    /**
     * Copies the loaded policy, claim and customer references, clears the copy, writes it back, and checks the
     * counts. The live book stays where it is.
     */
    @Transactional
    public Map<String, Object> rehearse() {
        require("MANAGE_INTEGRATION");
        List<String> policies = nonBlank(jdbc.queryForList("select record_ref from ins_policy", String.class));
        List<String> claims = nonBlank(jdbc.queryForList("select record_ref from ins_claim", String.class));
        List<String> customers = nonBlank(jdbc.queryForList("select record_ref from ins_customer", String.class));
        jdbc.update("delete from ops_migration_copy");
        copy("POLICY", policies);
        copy("CLAIM", claims);
        copy("CUSTOMER", customers);
        int copied = countCopy();
        jdbc.update("delete from ops_migration_copy");
        copy("POLICY", policies);
        copy("CLAIM", claims);
        copy("CUSTOMER", customers);
        int restored = countCopy();
        int expected = policies.size() + claims.size() + customers.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policies", policies.size());
        out.put("claims", claims.size());
        out.put("customers", customers.size());
        out.put("copied", copied);
        out.put("restored", restored);
        out.put("balanced", copied == expected && restored == expected);
        return out;
    }

    private static List<String> nonBlank(List<String> refs) {
        return refs.stream().filter(ref -> ref != null && !ref.isBlank()).toList();
    }

    private void copy(String kind, List<String> refs) {
        for (String ref : refs) {
            if (ref != null && !ref.isBlank()) {
                jdbc.update("insert into ops_migration_copy (kind, record_ref) values (?, ?)", kind, ref);
            }
        }
    }

    private int countCopy() {
        Integer n = jdbc.queryForObject("select count(*) from ops_migration_copy", Integer.class);
        return n == null ? 0 : n;
    }

    private byte[] key() {
        List<String> rows = jdbc.query("select secret_key from ops_data_key where id = 1", (rs, n) -> rs.getString(1));
        if (!rows.isEmpty()) {
            return Base64.getDecoder().decode(rows.get(0));
        }
        byte[] created = new byte[32];
        random.nextBytes(created);
        jdbc.update("insert into ops_data_key (id, secret_key, rotated_on) values (1, ?, ?)",
                Base64.getEncoder().encodeToString(created), BusinessTime.today());
        return created;
    }

    private static String encrypt(String plain, byte[] key) {
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + body.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(body, 0, out, iv.length, body.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception ex) {
            throw new IllegalStateException("The local secret box could not seal the value", ex);
        }
    }

    private static String decrypt(String cipherText, byte[] key) {
        try {
            byte[] all = Base64.getDecoder().decode(cipherText);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, all, 0, 12));
            return new String(cipher.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("The local secret box could not open the value", ex);
        }
    }

    private AppUser require(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }
}
