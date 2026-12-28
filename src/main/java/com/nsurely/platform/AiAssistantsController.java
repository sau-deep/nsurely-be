package com.nsurely.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Section 15: the customer chatbot, the executive copilot and their governance (NS-AIG-002..006). */
@RestController
public class AiAssistantsController {

    private final AiAssistants assistants;

    public AiAssistantsController(AiAssistants assistants) {
        this.assistants = assistants;
    }

    /** {message}: the signed-in customer's chatbot. */
    @PostMapping("/portal/assistant/chat")
    public Map<String, Object> chat(@RequestBody JsonNode body) {
        return assistants.chat(body);
    }

    /** {message}: the executive copilot (aggregate figures only). */
    @PostMapping("/platform/assistant/copilot")
    public Map<String, Object> copilot(@RequestBody JsonNode body) {
        return assistants.copilot(body);
    }

    @PostMapping("/platform/assistant/validation-run")
    public Map<String, Object> validationRun() {
        return assistants.validationRun();
    }

    @GetMapping("/platform/assistant/validation-runs")
    public List<Map<String, Object>> validationRuns() {
        return assistants.validationRuns();
    }

    @GetMapping("/platform/assistant/handoffs")
    public List<Map<String, Object>> handoffs() {
        return assistants.handoffs();
    }

    /** {available}: simulate a model outage or its recovery (fallback test). */
    @PostMapping("/platform/assistant/model-availability")
    public Map<String, Object> availability(@RequestBody JsonNode body) {
        return assistants.setModelAvailable(body);
    }
}
