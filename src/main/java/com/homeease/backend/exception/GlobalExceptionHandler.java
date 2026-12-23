package com.homeease.backend.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * Handles type mismatches such as passing "job-req-003" into a UUID path variable.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleMethodArgumentTypeMismatch(MethodArgumentTypeMismatchException ex) {
        String paramName = ex.getName();
        String invalidValue = ex.getValue() != null ? ex.getValue().toString() : "null";
        Class<?> requiredType = ex.getRequiredType();
        String typeName = requiredType != null ? requiredType.getSimpleName() : "unknown";

        String detailedMessage;
        String errorCode;

        if (requiredType != null && requiredType.equals(java.util.UUID.class)) {
            errorCode = "INVALID_UUID_FORMAT";
            detailedMessage = String.format(
                    "Invalid UUID format for parameter '%s'. Received '%s'. Expected a valid 36-character UUID (e.g., '123e4567-e89b-12d3-a456-426614174000'). Check that your frontend is sending the backend database UUID instead of a local mock ID.",
                    paramName, invalidValue
            );
        } else {
            errorCode = "INVALID_PARAMETER_FORMAT";
            detailedMessage = String.format("Parameter '%s' with value '%s' could not be converted to %s.", paramName, invalidValue, typeName);
        }

        log.warn("Parameter type mismatch: param={}, value={}, error={}", paramName, invalidValue, errorCode);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", errorCode);
        body.put("message", detailedMessage);
        body.put("parameter", paramName);
        body.put("receivedValue", invalidValue);

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Booking road-route failures. Every error carries a stable {@code code} the mobile apps branch on, a
     * user-safe message, and whether a retry can help. Provider bodies and credentials are never included.
     */
    @ExceptionHandler(RoutingException.class)
    public ResponseEntity<Map<String, Object>> handleRouting(RoutingException ex,
            jakarta.servlet.http.HttpServletRequest request) {
        // One line per failed route request. The path carries only the booking id, never coordinates or tokens.
        log.info("[ROUTE_DIAG] status={} code={} path={}", ex.getCode().status().value(), ex.getCode().name(),
                request.getRequestURI());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", ex.getCode().status().value());
        body.put("error", ex.getCode().name());
        body.put("code", ex.getCode().name());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        if (ex.isRetryable()) {
            body.put("retryBackoffSeconds", com.homeease.backend.tracking.RetryBackoffPolicy.scheduleSeconds());
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.getCode().status())
                .cacheControl(org.springframework.http.CacheControl.noStore());
        if (ex.getRetryAfterSeconds() != null) {
            body.put("retryAfterSeconds", ex.getRetryAfterSeconds());
            builder.header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()));
        }
        return builder.body(body);
    }

    /** Live-tracking / arrival / PIN failures: same wire shape as routing errors (stable {@code code}). */
    @ExceptionHandler(TrackingApiException.class)
    public ResponseEntity<Map<String, Object>> handleTrackingApi(TrackingApiException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", ex.getCode().status().value());
        body.put("error", ex.getCode().name());
        body.put("code", ex.getCode().name());
        body.put("message", ex.getMessage());
        body.put("retryable", ex.isRetryable());
        if (ex.isRetryable()) {
            body.put("retryBackoffSeconds", com.homeease.backend.tracking.RetryBackoffPolicy.scheduleSeconds());
        }
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.getCode().status())
                .cacheControl(org.springframework.http.CacheControl.noStore());
        if (ex.getRetryAfterSeconds() != null) {
            body.put("retryAfterSeconds", ex.getRetryAfterSeconds());
            builder.header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()));
        }
        return builder.body(body);
    }

    /**
     * The worker already holds an in-flight instant job (see WorkerAcceptanceGuard): 409 Conflict.
     */
    @ExceptionHandler(WorkerBusyException.class)
    public ResponseEntity<Map<String, Object>> handleWorkerBusy(WorkerBusyException ex) {
        log.warn("Acceptance rejected, worker is busy: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "WORKER_BUSY");
        body.put("code", "WORKER_BUSY");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @ExceptionHandler(ScheduleConflictException.class)
    public ResponseEntity<Map<String, Object>> handleScheduleConflict(ScheduleConflictException ex) {
        log.warn("Schedule/buffer conflict rejected: {}", ex.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "SCHEDULE_CONFLICT");
        body.put("code", "SCHEDULE_CONFLICT");
        body.put("message", ex.getMessage());
        if (ex.getConflictingBookingId() != null) {
            body.put("conflictingBookingId", ex.getConflictingBookingId().toString());
        }
        if (ex.getConflictStart() != null) {
            body.put("conflictStart", ex.getConflictStart().toString());
        }
        if (ex.getConflictEnd() != null) {
            body.put("conflictEnd", ex.getConflictEnd().toString());
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * A different partner already holds the booking, or it can no longer be accepted: 409 Conflict. Without these
     * explicit handlers the generic RuntimeException fallback answered 400, which a client cannot tell apart from a
     * malformed request (and the worker app treated as "remove the booking").
     */
    @ExceptionHandler(JobAlreadyAcceptedException.class)
    public ResponseEntity<Map<String, Object>> handleJobAlreadyAccepted(JobAlreadyAcceptedException ex) {
        log.info("Acceptance refused, booking already taken: {}", ex.getMessage());
        return conflictBody("JOB_ALREADY_ACCEPTED", ex.getMessage());
    }

    @ExceptionHandler(BookingNoLongerAvailableException.class)
    public ResponseEntity<Map<String, Object>> handleBookingNoLongerAvailable(BookingNoLongerAvailableException ex) {
        log.info("Acceptance refused, booking no longer available: {}", ex.getMessage());
        return conflictBody("BOOKING_NO_LONGER_AVAILABLE", ex.getMessage());
    }

    /** The partner cannot go online yet: 409 with the exact list of what is missing. */
    @ExceptionHandler(WorkerNotEligibleException.class)
    public ResponseEntity<Map<String, Object>> handleWorkerNotEligible(WorkerNotEligibleException ex) {
        log.info("Go-online refused, partner not eligible: {}", ex.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "WORKER_NOT_ELIGIBLE");
        body.put("code", "WORKER_NOT_ELIGIBLE");
        body.put("message", ex.getMessage());
        body.put("missingRequirements", ex.getEligibility().missing());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    private static ResponseEntity<Map<String, Object>> conflictBody(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", code);
        body.put("code", code);
        body.put("message", message);
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * P0-2 — Duplicate booking detected via idempotency key.
     * Returns 409 Conflict with the existing booking ID so the client can redirect.
     */
    @ExceptionHandler(DuplicateBookingException.class)
    public ResponseEntity<Map<String, Object>> handleDuplicateBooking(DuplicateBookingException ex) {
        log.warn("Duplicate booking request blocked: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "DUPLICATE_BOOKING");
        body.put("message", ex.getMessage());
        body.put("existingBookingId", ex.getExistingBookingId());

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * Service Area — pincode not serviceable, city/state inactive, unknown pincode,
     * or serviceability check failure during booking creation.
     * Returns 422 Unprocessable Entity with "serviceable: false" so clients can distinguish
     * service area restrictions from generic 400 Bad Request.
     */
    @ExceptionHandler(ServiceabilityException.class)
    public ResponseEntity<Map<String, Object>> handleServiceabilityException(ServiceabilityException ex) {
        log.warn("Serviceability gate rejected booking/check: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.UNPROCESSABLE_ENTITY.value());
        body.put("error", "AREA_NOT_SERVICEABLE");
        body.put("message", ex.getMessage());
        body.put("serviceable", false);

        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * P0-3 — Unauthorized PIN verification attempt (wrong worker on booking).
     * Returns 403 Forbidden.
     */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, Object>> handleSecurityException(SecurityException ex) {
        log.warn("Security violation: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.FORBIDDEN.value());
        body.put("error", "FORBIDDEN");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }

    /** Guest abuse limits: 429 when exceeded, 503 when they cannot be checked. */
    @ExceptionHandler(com.homeease.backend.guest.GuestLimitException.class)
    public ResponseEntity<Map<String, Object>> handleGuestLimit(com.homeease.backend.guest.GuestLimitException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", ex.getStatus().value());
        body.put("error", ex.getCode());
        body.put("code", ex.getCode());
        body.put("message", ex.getMessage());

        return ResponseEntity.status(ex.getStatus()).body(body);
    }

    /**
     * Handles incorrect PIN verification when a worker attempts to unlock a job.
     */
    @ExceptionHandler(InvalidPinException.class)
    public ResponseEntity<Map<String, Object>> handleInvalidPinException(InvalidPinException ex) {
        log.warn("PIN verification failed: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "INVALID_PIN");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatusException(
            org.springframework.web.server.ResponseStatusException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        String errorName = status != null ? status.name() : "HTTP_" + ex.getStatusCode().value();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", ex.getStatusCode().value());
        body.put("error", errorName);
        body.put("message", ex.getReason() != null ? ex.getReason() : ex.getMessage());
        return ResponseEntity.status(ex.getStatusCode()).body(body);
    }

    /** Handles invalid or expired OTP verification. */
    @ExceptionHandler(com.homeease.backend.service.AuthService.OtpApiException.class)
    public ResponseEntity<Map<String, Object>> handleOtpApi(com.homeease.backend.service.AuthService.OtpApiException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", ex.getStatus());
        body.put("error", ex.getCode());
        body.put("code", ex.getCode());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(ex.getStatus())
                .cacheControl(org.springframework.http.CacheControl.noStore()).body(body);
    }

    @ExceptionHandler(InvalidOtpException.class)
    public ResponseEntity<Map<String, Object>> handleInvalidOtpException(InvalidOtpException ex) {
        log.warn("OTP verification failure: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "INVALID_OTP");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Handles missing user lookups.
     */
    @ExceptionHandler(UserNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleUserNotFoundException(UserNotFoundException ex) {
        log.warn("User lookup failure: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.NOT_FOUND.value());
        body.put("error", "USER_NOT_FOUND");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    /**
     * Handles missing entity lookups.
     */
    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleResourceNotFoundException(ResourceNotFoundException ex) {
        log.warn("Resource not found: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.NOT_FOUND.value());
        body.put("error", "RESOURCE_NOT_FOUND");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    /**
     * Handles bean validation failures (@Valid @RequestBody).
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationExceptions(MethodArgumentNotValidException ex) {
        Map<String, String> fieldErrors = new HashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.put(error.getField(), error.getDefaultMessage());
        }
        for (org.springframework.validation.ObjectError err : ex.getBindingResult().getGlobalErrors()) {
            fieldErrors.put(err.getObjectName(), err.getDefaultMessage());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "VALIDATION_FAILED");
        String detailedMessage = fieldErrors.isEmpty()
                ? "Validation failed for one or more fields."
                : String.join("; ", fieldErrors.values());
        log.warn("Validation failed for request: {}", fieldErrors);
        body.put("message", detailedMessage);
        body.put("fieldErrors", fieldErrors);

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Handles missing required HTTP headers (e.g. X-User-Id).
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Map<String, Object>> handleMissingHeader(MissingRequestHeaderException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "MISSING_REQUIRED_HEADER");
        body.put("message", String.format("Required header '%s' is missing.", ex.getHeaderName()));

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Handles validation and illegal argument exceptions.
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("Validation error / illegal argument: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "INVALID_ARGUMENT");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Handles concurrent booking state updates and optimistic locking exceptions.
     */
    @ExceptionHandler({
            org.springframework.dao.OptimisticLockingFailureException.class,
            org.springframework.orm.jpa.JpaOptimisticLockingFailureException.class,
            jakarta.persistence.OptimisticLockException.class,
            org.hibernate.StaleObjectStateException.class,
            org.hibernate.StaleStateException.class
    })
    public ResponseEntity<Map<String, Object>> handleOptimisticLockConflict(Exception ex) {
        log.warn("Optimistic lock conflict: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "CONCURRENT_MODIFICATION");
        body.put("message", "The booking was modified by another request. Please refresh to see the latest status.");

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    @ExceptionHandler(StalePricingVersionException.class)
    public ResponseEntity<Map<String, Object>> handleStalePricingVersion(StalePricingVersionException ex) {
        log.warn("Stale service pricing version for service {}: expected v{}, current v{}",
                ex.getServiceId(), ex.getExpectedPricingVersion(), ex.getCurrentPricingVersion());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "PRICING_VERSION_MISMATCH");
        body.put("code", "PRICING_VERSION_MISMATCH");
        body.put("message", ex.getMessage());
        body.put("serviceId", ex.getServiceId() != null ? ex.getServiceId().toString() : null);
        body.put("serviceName", ex.getServiceName());
        body.put("expectedPricingVersion", ex.getExpectedPricingVersion());
        body.put("currentPricingVersion", ex.getCurrentPricingVersion());
        body.put("latestBasePrice", ex.getLatestBasePrice());
        body.put("latestTotalPayable", ex.getLatestTotalPayable());

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * Fallback for standard application runtime exceptions.
     */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> handleGeneralRuntimeException(RuntimeException ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof org.springframework.dao.OptimisticLockingFailureException ||
                cause instanceof org.springframework.orm.jpa.JpaOptimisticLockingFailureException ||
                cause instanceof jakarta.persistence.OptimisticLockException ||
                cause instanceof org.hibernate.StaleObjectStateException ||
                cause instanceof org.hibernate.StaleStateException ||
                (cause.getMessage() != null && (cause.getMessage().contains("unexpected row count") ||
                                                cause.getMessage().contains("Row was updated or deleted") ||
                                                cause.getMessage().contains("StaleState") ||
                                                cause.getMessage().contains("optimistic")))) {
                log.warn("Nested optimistic lock conflict caught in runtime exception: {}", cause.getMessage());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("timestamp", Instant.now().toString());
                body.put("status", HttpStatus.CONFLICT.value());
                body.put("error", "CONCURRENT_MODIFICATION");
                body.put("message", "The booking was modified by another request. Please refresh to see the latest status.");
                return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
            }
            cause = cause.getCause();
        }

        log.error("Unhandled runtime exception caught in controller advice: ", ex);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "BAD_REQUEST");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResourceFound(org.springframework.web.servlet.resource.NoResourceFoundException ex) {
        log.warn("Resource not found: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.NOT_FOUND.value());
        body.put("error", "NOT_FOUND");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(org.springframework.web.HttpRequestMethodNotSupportedException ex) {
        log.warn("Method not supported: {}", ex.getMessage());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.METHOD_NOT_ALLOWED.value());
        body.put("error", "METHOD_NOT_ALLOWED");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(body);
    }

    /**
     * Fallback for general unhandled exceptions.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneralException(Exception ex) {
        log.error("Unhandled exception: ", ex);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.INTERNAL_SERVER_ERROR.value());
        body.put("error", "INTERNAL_SERVER_ERROR");
        body.put("message", "An unexpected server error occurred.");

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }
}
