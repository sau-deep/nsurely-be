package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH06-002/006 and FR-099: commission bands, levels, persistency, reconciliation and downline. */
@RestController
@RequestMapping("/distribution")
public class DistributionExtrasController {

    private final DistributionExtras extras;

    public DistributionExtrasController(DistributionExtras extras) {
        this.extras = extras;
    }

    @GetMapping("/commission-bands")
    public List<Map<String, Object>> bands() {
        return extras.bands();
    }

    @PostMapping("/commission-bands")
    public Map<String, Object> addBand(@RequestBody JsonNode body) {
        return extras.addBand(body);
    }

    @PutMapping("/intermediaries/{ref}/level")
    public Map<String, Object> setLevel(@PathVariable String ref, @RequestBody JsonNode body) {
        return extras.setLevel(ref, body);
    }

    @GetMapping("/intermediaries/{ref}/downline")
    public List<Map<String, Object>> downline(@PathVariable String ref) {
        return extras.downline(ref);
    }

    @GetMapping("/persistency-rules")
    public List<Map<String, Object>> persistencyRules() {
        return extras.persistencyRules();
    }

    @PutMapping("/persistency-rules")
    public Map<String, Object> savePersistencyRule(@RequestBody JsonNode body) {
        return extras.savePersistencyRule(body);
    }

    @PostMapping("/persistency-run")
    public Map<String, Object> runPersistency(@RequestBody(required = false) JsonNode body) {
        return extras.runPersistency(body);
    }

    @PostMapping("/historical-reviews/{policy}/request")
    public Map<String, Object> requestReview(@PathVariable String policy, @RequestBody JsonNode body) {
        return extras.historicalReview(policy, body, false);
    }

    @PostMapping("/historical-reviews/{policy}/approve")
    public Map<String, Object> approveReview(@PathVariable String policy, @RequestBody JsonNode body) {
        return extras.historicalReview(policy, body, true);
    }

    @GetMapping("/reconciliation")
    public Map<String, Object> reconciliation(@RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return extras.reconciliation(from, to);
    }

    /** {batchRef, bankReference, amount, valueDate} */
    @PostMapping("/bank-confirmations")
    public Map<String, Object> bankConfirmation(@RequestBody JsonNode body) {
        return extras.bankConfirmation(body);
    }
}
