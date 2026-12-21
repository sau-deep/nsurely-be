package com.nsurely.compliance;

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

/** NS-SH11-006: privacy (data-subject) requests and fraud referrals. */
@RestController
@RequestMapping("/compliance")
public class ComplianceController {

    private final ComplianceService compliance;

    public ComplianceController(ComplianceService compliance) {
        this.compliance = compliance;
    }

    @GetMapping("/privacy-requests")
    public List<Map<String, Object>> privacyRequests(@RequestParam(required = false) String status) {
        return compliance.privacyRequests(status);
    }

    @PostMapping("/privacy-requests")
    public Map<String, Object> logPrivacyRequest(@RequestBody JsonNode body) {
        return compliance.logPrivacyRequest(body);
    }

    @PostMapping("/privacy-requests/{ref}/verify-identity")
    public Map<String, Object> verifyIdentity(@PathVariable String ref, @RequestBody JsonNode body) {
        return compliance.verifyIdentity(ref, body);
    }

    @GetMapping("/privacy-requests/{ref}/data-package")
    public Map<String, Object> dataPackage(@PathVariable String ref) {
        return compliance.dataPackage(ref);
    }

    @PostMapping("/privacy-requests/{ref}/decision")
    public Map<String, Object> decide(@PathVariable String ref, @RequestBody JsonNode body) {
        return compliance.decidePrivacyRequest(ref, body);
    }

    @GetMapping("/fraud-referrals")
    public List<Map<String, Object>> fraudReferrals(@RequestParam(required = false) String subjectRef) {
        return compliance.fraudReferrals(subjectRef);
    }

    @PostMapping("/fraud-referrals")
    public Map<String, Object> refer(@RequestBody JsonNode body) {
        return compliance.refer(body);
    }

    @PostMapping("/fraud-referrals/{ref}/investigate")
    public Map<String, Object> investigate(@PathVariable String ref, @RequestBody(required = false) JsonNode body) {
        return compliance.investigate(ref, body);
    }

    @PostMapping("/fraud-referrals/{ref}/conclusion")
    public Map<String, Object> conclude(@PathVariable String ref, @RequestBody JsonNode body) {
        return compliance.conclude(ref, body);
    }
}
