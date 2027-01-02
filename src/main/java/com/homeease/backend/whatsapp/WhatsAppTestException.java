package com.homeease.backend.whatsapp;

import org.springframework.http.HttpStatus;

/** Deliberately contains only operator-safe text, never provider bodies or credentials. */
final class WhatsAppTestException extends RuntimeException {
    private final HttpStatus status;
    WhatsAppTestException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }
    HttpStatus status() { return status; }
}
