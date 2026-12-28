package com.nsurely.security.exception;

public class UnAuthenticatedUserException extends RuntimeException {

    public UnAuthenticatedUserException() {
        super("Unauthenticated");
    }
}
