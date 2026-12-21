package com.nsurely.platform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** FR-126–135: run the labelled IFRS 17 formula. Results need a second person's approval, and the amounts post. */
@RestController
public class Ifrs17Controller {

    private final Ifrs17Valuation valuation;

    public Ifrs17Controller(Ifrs17Valuation valuation) {
        this.valuation = valuation;
    }

    @PostMapping("/platform/ifrs17/valuations")
    public Map<String, Object> run(@RequestBody(required = false) JsonNode body) {
        return valuation.run(body);
    }
}
