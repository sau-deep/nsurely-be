package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Section 11: signature requests completed by the mock signing provider. */
@RestController
@RequestMapping("/documents/signatures")
public class DocumentSignatureController {

    private final DocumentSignatures signatures;

    public DocumentSignatureController(DocumentSignatures signatures) {
        this.signatures = signatures;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return signatures.list();
    }

    @PostMapping
    public Map<String, Object> request(@RequestBody JsonNode body) {
        return signatures.request(body);
    }

    /** Mock provider callback. */
    @PostMapping("/{ref}/complete")
    public Map<String, Object> complete(@PathVariable String ref, @RequestBody JsonNode body) {
        return signatures.complete(ref, body);
    }
}
