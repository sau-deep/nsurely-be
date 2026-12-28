package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH11-002: which customers, policies, products, intermediaries or schemes a staff user may see. */
@RestController
@RequestMapping("/portfolio-scopes")
public class PortfolioScopeController {

    private final PortfolioScope scope;

    public PortfolioScopeController(PortfolioScope scope) {
        this.scope = scope;
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String username) {
        return scope.list(username);
    }

    @PostMapping
    public Map<String, Object> grant(@RequestBody JsonNode body) {
        return scope.grant(body);
    }

    @DeleteMapping("/{id}")
    public void revoke(@PathVariable long id) {
        scope.revoke(id);
    }
}
