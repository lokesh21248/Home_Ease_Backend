package com.homeease.backend.guest;

import org.springframework.http.HttpStatus;

/** A guest abuse limit was hit (429), or it could not be checked (503, fail closed). */
public class GuestLimitException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public GuestLimitException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
