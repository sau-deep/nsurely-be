package com.nsurely.rating;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The approved rating basis per product (age basis and factor multipliers), the occupation list, and each customer's
 * rating details (gender, tobacco use, occupation) that quotes are priced from (NS-SH03-001).
 */
@RestController
@RequestMapping("/rating")
public class RatingBasisController {

    private final RatingBasisService rating;

    public RatingBasisController(RatingBasisService rating) {
        this.rating = rating;
    }

    @GetMapping("/bases")
    public List<Map<String, Object>> bases() {
        return rating.bases();
    }

    @GetMapping("/occupations")
    public List<RatingBasisService.Occupation> occupations() {
        return rating.occupations();
    }

    @GetMapping("/profiles/{customerRef}")
    public Map<String, Object> profile(@PathVariable String customerRef) {
        return rating.profileView(customerRef);
    }

    @PutMapping("/profiles/{customerRef}")
    public Map<String, Object> saveProfile(@PathVariable String customerRef, @RequestBody JsonNode body) {
        return rating.saveProfile(customerRef, body);
    }
}
