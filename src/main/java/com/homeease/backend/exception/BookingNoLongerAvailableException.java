package com.homeease.backend.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/**
 * The booking can no longer be accepted (cancelled, expired, completed, or otherwise past the point where a partner
 * can take it) and is not already held by the caller. Reported as HTTP 409 so a client can tell it apart from a
 * malformed request (400), unlike the generic runtime fallback it used to fall into.
 */
@ResponseStatus(HttpStatus.CONFLICT)
public class BookingNoLongerAvailableException extends RuntimeException {
    public BookingNoLongerAvailableException(String message) {
        super(message);
    }
}
