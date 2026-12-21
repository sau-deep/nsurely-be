package com.nsurely.integration;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH12-002/006 and the mock providers: file encryption, mock partner webhooks, mock messages, mapping versions. */
@RestController
public class IntegrationExtrasController {

    private final IntegrationExtras extras;

    public IntegrationExtrasController(IntegrationExtras extras) {
        this.extras = extras;
    }

    @PostMapping("/integration/batch-files/encrypt")
    public Map<String, Object> encrypt(@RequestBody JsonNode body) {
        return extras.encryptForPartner(body);
    }

    /** The mock partner endpoint the outbound webhook feed POSTs to (signature-checked). */
    @PostMapping("/public/mock-partner/webhooks")
    public Map<String, Object> receive(@RequestHeader(value = "X-Nsure-Signature", required = false) String signature,
            @RequestBody String body) {
        return extras.receiveWebhook(signature, body);
    }

    @GetMapping("/integration/mock-partner/webhooks")
    public List<Map<String, Object>> receipts() {
        return extras.webhookReceipts();
    }

    @GetMapping("/integration/mock-messages")
    public List<Map<String, Object>> mockMessages() {
        return extras.mockMessages();
    }

    @GetMapping("/integration/mappings")
    public List<Map<String, Object>> mappings(@RequestParam(required = false) String interfaceCode) {
        return extras.mappings(interfaceCode);
    }

    /** {interfaceCode, fields: {name: type}, major?} */
    @PostMapping("/integration/mappings")
    public Map<String, Object> propose(@RequestBody JsonNode body) {
        return extras.proposeMapping(body);
    }

    @PostMapping("/integration/mappings/{id}/activate")
    public Map<String, Object> activate(@PathVariable long id) {
        return extras.activateMapping(id);
    }

    /** {payload}: contract test of a sample payload against the mapping version. */
    @PostMapping("/integration/mappings/{id}/contract-test")
    public Map<String, Object> contractTest(@PathVariable long id, @RequestBody JsonNode body) {
        return extras.contractTest(id, body);
    }
}
