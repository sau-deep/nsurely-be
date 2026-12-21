package com.nsurely.common.exception;

/**
 * A command that must say which version it acts on, or carry an idempotency key, arrived without it (spec §10,
 * NS-TXN-001): answered 428 with code {@code PRECONDITION_REQUIRED}, naming the missing header.
 */
public class PreconditionRequiredException extends RuntimeException {

    private final String header;

    public PreconditionRequiredException(String header, String message) {
        super(message);
        this.header = header;
    }

    public String getHeader() {
        return header;
    }
}
