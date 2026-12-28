package com.nsurely.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Local secret box, object store, labelled risk scores, and the migration-copy rehearsal. */
@RestController
@RequestMapping("/platform")
public class LocalStandInsController {

    private final LocalStandIns standIns;

    public LocalStandInsController(LocalStandIns standIns) {
        this.standIns = standIns;
    }

    @PostMapping("/secrets")
    public Map<String, Object> putSecret(@RequestBody JsonNode body) {
        return standIns.putSecret(text(body, "name"), text(body, "value"));
    }

    @PostMapping("/secrets/{name}/rotate")
    public Map<String, Object> rotate(@PathVariable String name, @RequestBody JsonNode body) {
        return standIns.rotateSecret(name, text(body, "value"));
    }

    @GetMapping("/secrets/{name}")
    public Map<String, Object> secret(@PathVariable String name) {
        return standIns.secret(name);
    }

    @PostMapping("/objects")
    public Map<String, Object> putObject(@RequestBody JsonNode body) {
        return standIns.putObject(text(body, "key"), text(body, "body"));
    }

    @GetMapping("/objects/{key}")
    public Map<String, Object> object(@PathVariable String key) {
        return standIns.object(key);
    }

    @PostMapping("/risk-models/score")
    public Map<String, Object> score(@RequestBody JsonNode body) {
        return standIns.score(text(body, "model"), text(body, "subjectRef"), body.path("signal").asInt(0));
    }

    @PostMapping("/migration/rehearse")
    public Map<String, Object> rehearse() {
        return standIns.rehearse();
    }

    private static String text(JsonNode body, String field) {
        String value = body == null ? "" : body.path(field).asText("").trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }
}
