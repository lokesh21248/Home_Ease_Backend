package com.homeease.backend.controller;

import com.homeease.backend.exception.BookingNoLongerAvailableException;
import com.homeease.backend.exception.GlobalExceptionHandler;
import com.homeease.backend.exception.JobAlreadyAcceptedException;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.UserPrincipal;
import com.homeease.backend.service.InstantAcceptService;
import com.homeease.backend.service.InstantAcceptService.AcceptBookingResult;
import com.homeease.backend.service.WorkerStreamService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Partner identity on the stream endpoints comes ONLY from the verified token, an acceptance never returns the
 * customer's start PIN, and the failure cases are 409 (not the generic 400 that made the worker app drop a booking).
 */
class WorkerStreamControllerIdentityTest {

    private final InstantAcceptService accept = mock(InstantAcceptService.class);
    private final WorkerStreamService stream = mock(WorkerStreamService.class);
    private MockMvc mvc;

    private final UUID workerA = UUID.randomUUID();
    private final UUID workerB = UUID.randomUUID();
    private final UUID bookingId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new WorkerStreamController(stream, accept, mock(JwtService.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        when(stream.heartbeatTtlSeconds()).thenReturn(30);
        when(stream.heartbeatIntervalSeconds()).thenReturn(10);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void authenticateAs(UUID userId, UserRole role) {
        UserPrincipal principal = UserPrincipal.builder()
                .userId(userId).role(role)
                .authorities(List.of(new SimpleGrantedAuthority("ROLE_" + role.name())))
                .jwtVerified(true).build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private AcceptBookingResult accepted(UUID workerId, boolean retry) {
        return AcceptBookingResult.builder().success(true).alreadyAccepted(retry).bookingId(bookingId)
                .workerId(workerId).workerName("Partner").version(1).message("ok").build();
    }

    @Test
    @DisplayName("accept: a worker naming another worker in the query or X-User-Id header is still treated as themselves")
    void accept_ignoresClientSuppliedIdentity() throws Exception {
        authenticateAs(workerA, UserRole.WORKER);
        when(accept.acceptBooking(eq(bookingId), eq(workerA))).thenReturn(accepted(UUID.randomUUID(), false));

        mvc.perform(post("/api/v1/workers/stream/bookings/" + bookingId + "/accept")
                        .param("workerUserId", workerB.toString())
                        .header("X-User-Id", workerB.toString()))
                .andExpect(status().isOk());

        verify(accept).acceptBooking(bookingId, workerA);
        verify(accept, never()).acceptBooking(bookingId, workerB);
    }

    @Test
    @DisplayName("accept: only an administrator may act on behalf of a named partner")
    void accept_adminMayTargetAPartner() throws Exception {
        authenticateAs(UUID.randomUUID(), UserRole.ADMIN);
        when(accept.acceptBooking(eq(bookingId), eq(workerB))).thenReturn(accepted(UUID.randomUUID(), false));

        mvc.perform(post("/api/v1/workers/stream/bookings/" + bookingId + "/accept")
                        .param("workerUserId", workerB.toString()))
                .andExpect(status().isOk());

        verify(accept).acceptBooking(bookingId, workerB);
    }

    @Test
    @DisplayName("accept: without a verified principal nothing is accepted")
    void accept_unauthenticatedIsRefused() throws Exception {
        mvc.perform(post("/api/v1/workers/stream/bookings/" + bookingId + "/accept")
                        .param("workerUserId", workerA.toString())
                        .header("X-User-Id", workerA.toString()))
                .andExpect(status().isForbidden());
        verify(accept, never()).acceptBooking(any(), any());
    }

    @Test
    @DisplayName("accept: the response never contains a PIN, and a retry is reported as 200 with alreadyAccepted")
    void accept_responseHasNoPin_andRetryIs200() throws Exception {
        authenticateAs(workerA, UserRole.WORKER);
        when(accept.acceptBooking(eq(bookingId), eq(workerA))).thenReturn(accepted(UUID.randomUUID(), true));

        String body = mvc.perform(post("/api/v1/workers/stream/bookings/" + bookingId + "/accept"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.alreadyAccepted").value(true))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.toLowerCase().contains("pin"), "response leaked a PIN field: " + body);
    }

    @Test
    @DisplayName("accept: another partner already holds it -> 409 JOB_ALREADY_ACCEPTED")
    void accept_takenByAnother_is409() throws Exception {
        authenticateAs(workerA, UserRole.WORKER);
        when(accept.acceptBooking(any(), any()))
                .thenThrow(new JobAlreadyAcceptedException("This job has already been accepted by another partner."));

        mvc.perform(post("/api/v1/workers/stream/bookings/" + bookingId + "/accept"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_ALREADY_ACCEPTED"))
                .andExpect(jsonPath("$.status").value(409));
    }

    @Test
    @DisplayName("accept: cancelled/expired booking -> 409 BOOKING_NO_LONGER_AVAILABLE (not 400)")
    void accept_noLongerAvailable_is409() throws Exception {
        authenticateAs(workerA, UserRole.WORKER);
        when(accept.acceptBooking(any(), any()))
                .thenThrow(new BookingNoLongerAvailableException("This booking is no longer available. Current status: CANCELLED"));

        mvc.perform(post("/api/v1/workers/stream/bookings/" + bookingId + "/accept"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_NO_LONGER_AVAILABLE"));
    }

    @Test
    @DisplayName("ping: a worker id in the body or header cannot register presence for another partner")
    void ping_ignoresClientSuppliedWorkerId() throws Exception {
        authenticateAs(workerA, UserRole.WORKER);
        when(stream.recordWorkerPing(any(), anyDouble(), anyDouble(), any(), any())).thenReturn(true);

        mvc.perform(post("/api/v1/workers/stream/ping")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Id", workerB.toString())
                        .content("{\"workerId\":\"" + workerB + "\",\"lat\":17.4501,\"lng\":78.3802,\"accuracy\":8.0}"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString(workerA.toString())));

        verify(stream).recordWorkerPing(eq(workerA), anyDouble(), anyDouble(), any(), any());
        verify(stream, never()).recordWorkerPing(eq(workerB), anyDouble(), anyDouble(), any(), any());
    }
}
