package com.nsurely.ops.jobs;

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

/** NS-OPS-001: the job dashboard, run history and manual restart. */
@RestController
@RequestMapping("/ops/jobs")
public class JobController {

    private final JobService jobs;

    public JobController(JobService jobs) {
        this.jobs = jobs;
    }

    @GetMapping
    public Map<String, Object> dashboard() {
        return jobs.dashboard();
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> runs(@RequestParam(required = false) String job,
            @RequestParam(defaultValue = "100") int limit) {
        return jobs.runs(job, limit);
    }

    @PostMapping("/{name}/run")
    public Map<String, Object> runNow(@PathVariable String name, @RequestBody JsonNode body) {
        return jobs.runNow(name, body);
    }
}
