package com.nsurely.migration;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-DAT-001 / NS-MIG-001: external identifier cross-reference and staged legacy loads. */
@RestController
@RequestMapping("/migration")
public class MigrationController {

    private final MigrationService migration;

    public MigrationController(MigrationService migration) {
        this.migration = migration;
    }

    @GetMapping("/external-ids")
    public List<Map<String, Object>> externalIds(@RequestParam(required = false) String system,
            @RequestParam(required = false) String externalId, @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String entityRef) {
        return migration.externalIds(system, externalId, entityType, entityRef);
    }

    @PostMapping("/external-ids")
    public Map<String, Object> mapExternalId(@RequestBody JsonNode body) {
        return migration.mapExternalId(body);
    }

    @GetMapping("/batches")
    public List<Map<String, Object>> batches() {
        return migration.batches();
    }

    @GetMapping("/batches/{ref}")
    public Map<String, Object> batch(@PathVariable String ref) {
        return migration.batch(ref);
    }

    @PostMapping("/batches")
    public Map<String, Object> stage(@RequestBody JsonNode body) {
        return migration.stage(body);
    }

    @PostMapping("/batches/{ref}/commit")
    public Map<String, Object> commit(@PathVariable String ref) {
        return migration.commit(ref);
    }

    @GetMapping("/opening-balances")
    public List<Map<String, Object>> openingBalances() {
        return migration.openingBalances();
    }

    /** {system, expectedPremium, expectedSumAssured, expectedClaims}: loaded totals against the source opening book. */
    @PostMapping("/opening-balances")
    public Map<String, Object> reconcileOpening(@RequestBody JsonNode body) {
        return migration.reconcileOpening(body);
    }
}
