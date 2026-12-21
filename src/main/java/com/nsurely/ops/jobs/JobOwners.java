package com.nsurely.ops.jobs;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NS-OPS-001: who owns each scheduled job, from {@code nsurely.jobs.owners} ({@code Job.method=Owner, …}, by class
 * prefix too, e.g. {@code CollectionsController=Finance Operations}). A job named nowhere is owned by
 * {@code nsurely.jobs.default-owner} (Operations), so every run has an accountable owner.
 */
@Component
public class JobOwners {

    private final Map<String, String> owners = new LinkedHashMap<>();
    private final String fallback;

    public JobOwners(@Value("${nsurely.jobs.owners:CollectionsController=Finance Operations,PaymentSweep=Finance Operations,"
            + "PayoutService=Finance Operations,PaymentCallbacks=Finance Operations,MemberUnderwriting=Group Underwriting,"
            + "UnderwritingJobs=Underwriting,ProductRelease=Product Office,RateVersionService=Actuarial,"
            + "SecurityEventService=Security Office,StpMonitor=Operations Control,ScreeningService=Compliance}") String configured,
            @Value("${nsurely.jobs.default-owner:Operations}") String fallback) {
        this.fallback = fallback;
        if (configured != null) {
            for (String entry : configured.split(",")) {
                String[] kv = entry.split("=", 2);
                if (kv.length == 2 && !kv[0].isBlank() && !kv[1].isBlank()) {
                    owners.put(kv[0].trim(), kv[1].trim());
                }
            }
        }
    }

    public String ownerOf(String job) {
        String exact = owners.get(job);
        if (exact != null) {
            return exact;
        }
        int dot = job.indexOf('.');
        String byClass = owners.get(dot < 0 ? job : job.substring(0, dot));
        return byClass != null ? byClass : fallback;
    }

    Map<String, String> all() {
        return Map.copyOf(owners);
    }
}
