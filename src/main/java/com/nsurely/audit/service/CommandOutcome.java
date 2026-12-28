package com.nsurely.audit.service;

public record CommandOutcome(
        Long commandId,
        Long resourceId,
        String status,
        String resultJson,
        boolean replayed) {
}
