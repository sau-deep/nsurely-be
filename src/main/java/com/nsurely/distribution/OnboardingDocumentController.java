package com.nsurely.distribution;

import com.nsurely.portfolio.ClaimDocumentService.StoredFile;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Onboarding documents on an agent or broker's record, for staff (SCRUM-79). The partner's own are in /ops/portal. */
@RestController
@RequestMapping("/distribution/intermediaries/{ref}/documents")
public class OnboardingDocumentController {

    private final OnboardingDocuments documents;

    public OnboardingDocumentController(OnboardingDocuments documents) {
        this.documents = documents;
    }

    @GetMapping
    public OnboardingDocuments.DocumentsView list(@PathVariable String ref) {
        return documents.list(ref);
    }

    /** Form fields: file, documentType, issuer, reference, issueDate, expiryDate. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OnboardingDocuments.DocumentsView upload(@PathVariable String ref, @RequestPart("file") MultipartFile file,
            @RequestParam(required = false) String documentType, @ModelAttribute OnboardingDocuments.Details details) {
        return documents.upload(ref, documentType, details, file);
    }

    /** Form fields: file, reason, issuer, reference, issueDate, expiryDate. The document keeps its type. */
    @PostMapping(path = "/{id}/replace", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OnboardingDocuments.DocumentsView replace(@PathVariable String ref, @PathVariable Long id,
            @RequestPart("file") MultipartFile file, @RequestParam(required = false) String reason,
            @ModelAttribute OnboardingDocuments.Details details) {
        return documents.replace(ref, id, details, reason, file);
    }

    @GetMapping("/{id}/file")
    public ResponseEntity<Resource> file(@PathVariable String ref, @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean download) {
        return file(documents.open(ref, id), download);
    }

    @GetMapping("/{id}/reference")
    public Map<String, String> reference(@PathVariable String ref, @PathVariable Long id) {
        return documents.reveal(ref, id);
    }

    /** The file for a preview (inline) or a download, never kept by a cache or read as another content type. */
    public static ResponseEntity<Resource> file(StoredFile stored, boolean download) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(stored.contentType()))
                .contentLength(stored.size())
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        (download ? ContentDisposition.attachment() : ContentDisposition.inline())
                                .filename(stored.fileName(), StandardCharsets.UTF_8).build().toString())
                .body(stored.resource());
    }
}
