package com.nsurely.portfolio;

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

/** FR-157 / NS-SH09A-004 / §15: OCR and field extraction with human verification (mock engine until a vendor). */
@RestController
@RequestMapping("/documents/extractions")
public class DocumentExtractionController {

    private final DocumentExtraction extraction;

    public DocumentExtractionController(DocumentExtraction extraction) {
        this.extraction = extraction;
    }

    @GetMapping
    public List<Map<String, Object>> extractions(@RequestParam(required = false) String status) {
        return extraction.extractions(status);
    }

    @GetMapping("/{ref}")
    public Map<String, Object> extraction(@PathVariable String ref) {
        return extraction.extraction(ref);
    }

    /** {documentType, ownerRef?, fileName, contentType?, contentBase64} */
    @PostMapping
    public Map<String, Object> extract(@RequestBody JsonNode body) {
        return extraction.extract(body);
    }

    /** {fields: {name: value}, note?} */
    @PostMapping("/{ref}/verification")
    public Map<String, Object> verify(@PathVariable String ref, @RequestBody JsonNode body) {
        return extraction.verify(ref, body);
    }
}
