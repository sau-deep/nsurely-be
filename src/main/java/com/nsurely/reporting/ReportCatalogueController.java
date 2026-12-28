package com.nsurely.reporting;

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

/** SH13 workspace: the report catalogue, on-demand and scheduled runs, and their stored snapshots. */
@RestController
@RequestMapping("/reports")
public class ReportCatalogueController {

    private final ReportCatalogue catalogue;

    public ReportCatalogueController(ReportCatalogue catalogue) {
        this.catalogue = catalogue;
    }

    @GetMapping("/catalogue")
    public List<Map<String, Object>> definitions() {
        return catalogue.definitions();
    }

    @PostMapping("/catalogue")
    public Map<String, Object> save(@RequestBody JsonNode body) {
        return catalogue.save(body);
    }

    @PostMapping("/catalogue/{code}/run")
    public Map<String, Object> run(@PathVariable String code) {
        return catalogue.runNow(code);
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> runs(@RequestParam(required = false) String code) {
        return catalogue.runs(code);
    }

    @GetMapping("/runs/{ref}")
    public Map<String, Object> snapshot(@PathVariable String ref) {
        return catalogue.runSnapshot(ref);
    }
}
