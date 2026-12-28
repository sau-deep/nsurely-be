package com.nsurely.collections;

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

/** NS-SH01-005: verified, independently approved payment-detail (mandate) changes. */
@RestController
@RequestMapping("/collections/mandate-changes")
public class PaymentDetailChangeController {

    private final PaymentDetailChanges changes;

    public PaymentDetailChangeController(PaymentDetailChanges changes) {
        this.changes = changes;
    }

    @GetMapping
    public List<Map<String, Object>> changes(@RequestParam(required = false) String status) {
        return changes.changes(status);
    }

    @PostMapping
    public Map<String, Object> request(@RequestBody JsonNode body) {
        return changes.request(body);
    }

    @PostMapping("/{ref}/verification")
    public Map<String, Object> verify(@PathVariable String ref, @RequestBody JsonNode body) {
        return changes.verify(ref, body);
    }

    @PostMapping("/{ref}/decision")
    public Map<String, Object> decide(@PathVariable String ref, @RequestBody JsonNode body) {
        return changes.decide(ref, body);
    }
}
