package com.homeease.backend.controller;

import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.SecurityUtils;
import com.homeease.backend.service.InstantAcceptService;
import com.homeease.backend.service.InstantAcceptService.AcceptBookingResult;
import com.homeease.backend.service.WorkerStreamService;
import lombok.Data;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/workers/stream", "/api/workers/stream"})
@CrossOrigin(origins = "*")
public class WorkerStreamController {

    private final WorkerStreamService workerStreamService;
    private final InstantAcceptService instantAcceptService;
    private final JwtService jwtService;

    public WorkerStreamController(WorkerStreamService workerStreamService,
                                  InstantAcceptService instantAcceptService,
                                  JwtService jwtService) {
        this.workerStreamService = workerStreamService;
        this.instantAcceptService = instantAcceptService;
        this.jwtService = jwtService;
    }

    @Data
    public static class WorkerPingRequest {
        private UUID workerId;
        private double lat;
        private double lng;
        private String zone;
        private Double accuracy;
    }

    /**
     * Real-time worker telemetry ping endpoint:
     * Updates the Redis GEO sets and refreshes the worker heartbeat (TTL = WORKER_HEARTBEAT_TTL_SECONDS).
     * POST /api/v1/workers/stream/ping
     */
    @PostMapping("/ping")
    public ResponseEntity<Map<String, Object>> recordPing(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody WorkerPingRequest request) {

        // Identity comes ONLY from the verified token. A worker id in the body or an X-User-Id header is honoured
        // for administrators alone; for everyone else it is ignored, so one partner cannot register presence or a
        // position for another.
        UUID workerId = SecurityUtils.resolveAuthenticatedUserId(request.getWorkerId(), headerUserId);

        boolean registered = workerStreamService.recordWorkerPing(
                workerId, request.getLat(), request.getLng(), request.getZone(), request.getAccuracy());

        // "status" stays PONG for backward compatibility. "presence" tells the app whether this ping made the
        // worker discoverable: ACTIVE, or IGNORED (offline/unverified/blocked/invalid fix) so the app can
        // prompt the worker to go online. ttl/interval are the single configured heartbeat policy.
        return ResponseEntity.ok(Map.of(
                "status", "PONG",
                "presence", registered ? "ACTIVE" : "IGNORED",
                "workerId", workerId.toString(),
                "ttlSeconds", workerStreamService.heartbeatTtlSeconds(),
                "pingIntervalSeconds", workerStreamService.heartbeatIntervalSeconds(),
                "timestamp", System.currentTimeMillis()
        ));
    }

    /**
     * Atomic job acceptance with race condition protection:
     * When 20 workers accept simultaneously, exactly 1 wins (HTTP 200) and 19 get HTTP 409 Conflict ("job taken").
     * POST /api/v1/workers/stream/bookings/{id}/accept
     */
    @PostMapping("/bookings/{id}/accept")
    public ResponseEntity<AcceptBookingResult> acceptJob(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "workerUserId", required = false) UUID queryWorkerUserId) {

        // Identity comes ONLY from the verified token (an explicit target is honoured for administrators alone).
        // The previous order trusted ?workerUserId= and X-User-Id before the token, so any signed-in caller could
        // accept a booking as another partner.
        UUID workerUserId = SecurityUtils.resolveAuthenticatedUserId(queryWorkerUserId, headerUserId);

        AcceptBookingResult result = instantAcceptService.acceptBooking(bookingId, workerUserId);
        return ResponseEntity.ok(result);
    }
}

