package com.nsurely.portfolio;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * §10-DOCUMENT-ACCESS: one access endpoint for every stored document. It checks the owning record's permission, the
 * document's classification and availability, and answers with a short-lived single-use link (GET the returned
 * {@code path}); a document id alone gives nothing.
 */
@RestController
@RequestMapping("/portfolio/documents")
public class DocumentAccessController {

    private final DocumentLinks links;

    public DocumentAccessController(DocumentLinks links) {
        this.links = links;
    }

    /** {@code kind}: policy, claim, identity or case. */
    @GetMapping("/{kind}/{id}/access")
    public Map<String, Object> access(@PathVariable String kind, @PathVariable long id) {
        return links.access(kind, id);
    }
}
