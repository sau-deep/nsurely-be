package com.nsurely.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH08-007: controlled import of approved actuarial and valuation results. */
@RestController
@RequestMapping("/platform/actuarial-results")
public class ActuarialResultController {

    private final ActuarialResults results;

    public ActuarialResultController(ActuarialResults results) {
        this.results = results;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return results.list();
    }

    @GetMapping("/{ref}")
    public Map<String, Object> get(@PathVariable String ref) {
        return results.get(ref);
    }

    @PostMapping
    public Map<String, Object> submit(@RequestBody JsonNode body) {
        return results.submit(body);
    }

    @PostMapping("/{ref}/decision")
    public Map<String, Object> decide(@PathVariable String ref, @RequestBody JsonNode body) {
        return results.decide(ref, body);
    }
}
