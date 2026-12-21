package com.nsurely.payment;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-20: advance exceptions — staff ask to collect a premium beyond the advance limit, Finance decides. */
@RestController
@RequestMapping("/portfolio")
public class PaymentExceptionController {

    private final PremiumCollectionService collection;

    public PaymentExceptionController(PremiumCollectionService collection) {
        this.collection = collection;
    }

    /** {periodStart?, reason}: for the policy's next premium period; collects nothing. */
    @PostMapping("/policies/{ref}/payment-exceptions")
    public PremiumCollectionService.ExceptionView request(@PathVariable String ref, @RequestBody JsonNode body) {
        return collection.requestException(ref, body);
    }

    @GetMapping("/payment-exceptions")
    public List<PremiumCollectionService.ExceptionView> list(@RequestParam(required = false) String status,
            @RequestParam(required = false) String policyRef) {
        return collection.listExceptions(status, policyRef);
    }

    /** {approve, note}: by a finance approver other than the requester. */
    @PostMapping("/payment-exceptions/{ref}/decision")
    public PremiumCollectionService.ExceptionView decide(@PathVariable String ref, @RequestBody JsonNode body) {
        return collection.decideException(ref, body);
    }
}
