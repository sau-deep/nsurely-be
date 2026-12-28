package com.nsurely.distribution;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** SCRUM-83: expiries of agents and brokers, and lifting a suspension. */
@RestController
@RequestMapping("/distribution")
public class ExpiryController {

    public record Settings(List<Integer> reminderDays) {
    }

    public record Verification(String evidenceSource, String note) {
    }

    public record Decision(String reason) {
    }

    private final ExpiryControls expiries;
    private final Reinstatements reinstatements;

    public ExpiryController(ExpiryControls expiries, Reinstatements reinstatements) {
        this.expiries = expiries;
        this.reinstatements = reinstatements;
    }

    @GetMapping("/expiries")
    public List<ExpiryControls.ExpiryView> expiries(@RequestParam(required = false) Integer days) {
        return expiries.queue(days);
    }

    @GetMapping("/expiries/settings")
    public ExpiryControls.SettingsView settings() {
        return expiries.settings();
    }

    @PutMapping("/expiries/settings")
    public ExpiryControls.SettingsView changeSettings(@RequestBody Settings body) {
        return expiries.changeSettings(body.reminderDays());
    }

    @PostMapping("/expiries/run")
    public ExpiryControls.SweepView run() {
        return expiries.runNow();
    }

    @GetMapping("/reinstatements")
    public List<Reinstatements.View> reinstatements(@RequestParam(required = false) String intermediaryRef) {
        return reinstatements.list(intermediaryRef);
    }

    @PostMapping("/intermediaries/{ref}/reinstatements")
    public Reinstatements.View request(@PathVariable String ref, @RequestBody Reinstatements.Request body) {
        return reinstatements.request(ref, body);
    }

    @PostMapping("/reinstatements/{ref}/verify")
    public Reinstatements.View verify(@PathVariable String ref, @RequestBody Verification body) {
        return reinstatements.verify(ref, body.evidenceSource(), body.note());
    }

    @PostMapping("/reinstatements/{ref}/approve")
    public Reinstatements.View approve(@PathVariable String ref, @RequestBody Decision body) {
        return reinstatements.approve(ref, body.reason());
    }

    @PostMapping("/reinstatements/{ref}/reject")
    public Reinstatements.View reject(@PathVariable String ref, @RequestBody Decision body) {
        return reinstatements.reject(ref, body.reason());
    }
}
