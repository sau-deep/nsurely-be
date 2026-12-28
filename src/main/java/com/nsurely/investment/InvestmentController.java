package com.nsurely.investment;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** FR-226..235: funds, unit prices, allocations, switches, redemptions and statements. */
@RestController
@RequestMapping("/investments")
public class InvestmentController {

    private final InvestmentService investments;

    public InvestmentController(InvestmentService investments) {
        this.investments = investments;
    }

    @GetMapping("/funds")
    public List<Map<String, Object>> funds() {
        return investments.funds();
    }

    @PutMapping("/funds")
    public Map<String, Object> saveFund(@RequestBody JsonNode body) {
        return investments.saveFund(body);
    }

    @GetMapping("/funds/{code}/prices")
    public List<Map<String, Object>> prices(@PathVariable String code) {
        return investments.prices(code.toUpperCase(java.util.Locale.ROOT));
    }

    @PostMapping("/prices")
    public Map<String, Object> proposePrice(@RequestBody JsonNode body) {
        return investments.proposePrice(body);
    }

    @PostMapping("/prices/mock-feed")
    public Map<String, Object> mockFeed(@RequestBody JsonNode body) {
        return investments.mockPriceFeed(body);
    }

    @PostMapping("/prices/{id}/approve")
    public Map<String, Object> approvePrice(@PathVariable long id) {
        return investments.approvePrice(id);
    }

    @PutMapping("/policies/{ref}/allocation")
    public Map<String, Object> allocation(@PathVariable String ref, @RequestBody JsonNode body) {
        return investments.setAllocation(ref, body);
    }

    @PostMapping("/policies/{ref}/switch")
    public Map<String, Object> switchFunds(@PathVariable String ref, @RequestBody JsonNode body) {
        return investments.switchFunds(ref, body);
    }

    @PostMapping("/policies/{ref}/redemption")
    public Map<String, Object> redeem(@PathVariable String ref, @RequestBody JsonNode body) {
        return investments.redeem(ref, body);
    }

    @GetMapping("/policies/{ref}/statement")
    public Map<String, Object> statement(@PathVariable String ref, @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return investments.statement(ref, from, to);
    }
}
