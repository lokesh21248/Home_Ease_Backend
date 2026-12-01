package com.homeease.backend.tracking;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homeease.backend.controller.TrackingController;
import com.homeease.backend.exception.GlobalExceptionHandler;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.routing.BookingRouteService;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.UserPrincipal;
import com.homeease.backend.security.VerifiedCaller;
import com.homeease.backend.service.TrackingService;
import com.homeease.backend.tracking.DeviceStatusStore;
import com.homeease.backend.tracking.TrackingPhaseResolver.DeviceGpsState;
import com.homeease.backend.tracking.TrackingSnapshotService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Wiring tests for the simplified TrackingController (3-arg constructor).
 * Full snapshot/security tests live in TrackingSnapshotService layer.
 */
class TrackingApiSecurityTest {

    final UUID bookingId = UUID.randomUUID();
    final UUID customerId = UUID.randomUUID();
    final UUID workerUserId = UUID.randomUUID();

    final TrackingService trackingService = mock(TrackingService.class);

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        TrackingController controller = new TrackingController(
                trackingService,
                mock(JwtService.class),
                mock(BookingRouteService.class));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static RequestPostProcessor as(UUID userId, UserRole role) {
        List<SimpleGrantedAuthority> auth = List.of(new SimpleGrantedAuthority("ROLE_" + role.name()));
        UserPrincipal p = UserPrincipal.builder()
                .userId(userId).role(role).phoneNumber("")
                .authorities(auth).jwtVerified(true).build();
        return req -> {
            SecurityContext ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(new UsernamePasswordAuthenticationToken(p, null, auth));
            SecurityContextHolder.setContext(ctx);
            return req;
        };
    }

    @Test
    @DisplayName("stop endpoint: delegates to trackingService with the given reason")
    void stopDelegatesToService() throws Exception {
        mvc.perform(post("/api/v1/tracking/" + bookingId + "/stop?reason=ARRIVED")
                        .with(as(workerUserId, UserRole.WORKER)))
                .andExpect(status().isOk());
        verify(trackingService).stopTracking(bookingId, "ARRIVED");
    }

    private MockMvc withAccessCheck(TrackingSnapshotService access) {
        return MockMvcBuilders.standaloneSetup(new TrackingController(trackingService, mock(JwtService.class),
                        mock(BookingRouteService.class), access, mock(DeviceStatusStore.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    @DisplayName("session endpoint returns 404 when service returns null")
    void sessionNotFound() throws Exception {
        when(trackingService.getSession(bookingId)).thenReturn(null);
        withAccessCheck(mock(TrackingSnapshotService.class))
                .perform(get("/api/v1/tracking/session/" + bookingId).with(as(customerId, UserRole.CUSTOMER)))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("getLatestLocation delegates to trackingService for a participant")
    void latestLocationDelegates() throws Exception {
        when(trackingService.getLatestLocation(bookingId)).thenReturn(null);
        withAccessCheck(mock(TrackingSnapshotService.class))
                .perform(get("/api/tracking/" + bookingId + "/location").with(as(customerId, UserRole.CUSTOMER)))
                .andExpect(status().isOk());
        verify(trackingService).getLatestLocation(bookingId);
    }

    @Test
    @DisplayName("location, session and distance are refused to strangers and anonymous callers")
    void trackingReadsAreParticipantOnly() throws Exception {
        TrackingSnapshotService access = mock(TrackingSnapshotService.class);
        when(access.requireParticipant(org.mockito.ArgumentMatchers.eq(bookingId),
                org.mockito.ArgumentMatchers.any(VerifiedCaller.class)))
                .thenThrow(new SecurityException("not a participant"));
        MockMvc guarded = withAccessCheck(access);
        for (String path : new String[] {"/api/tracking/" + bookingId + "/location",
                "/api/v1/tracking/latest/" + bookingId, "/api/v1/tracking/session/" + bookingId,
                "/api/v1/tracking/distance?bookingId=" + bookingId + "&customerLat=1&customerLng=1"}) {
            guarded.perform(get(path).with(as(UUID.randomUUID(), UserRole.CUSTOMER))).andExpect(status().isForbidden());
            SecurityContextHolder.clearContext();
            guarded.perform(get(path)).andExpect(status().isUnauthorized());
        }
        org.mockito.Mockito.verifyNoInteractions(trackingService);
    }

    @Test
    @DisplayName("snapshot, history, and device-status delegate to TrackingSnapshotService & DeviceStatusStore")
    void snapshotHistoryAndDeviceStatusDelegate() throws Exception {
        TrackingSnapshotService snapshotService = mock(TrackingSnapshotService.class);
        DeviceStatusStore deviceStatusStore = mock(DeviceStatusStore.class);
        MockMvc fullMvc = MockMvcBuilders.standaloneSetup(new TrackingController(
                        trackingService,
                        mock(JwtService.class),
                        mock(BookingRouteService.class),
                        snapshotService,
                        deviceStatusStore))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        when(snapshotService.snapshot(org.mockito.ArgumentMatchers.eq(bookingId), org.mockito.ArgumentMatchers.any(VerifiedCaller.class)))
                .thenReturn(Map.of("bookingId", bookingId.toString(), "phase", "EN_ROUTE"));
        when(snapshotService.history(org.mockito.ArgumentMatchers.eq(bookingId), org.mockito.ArgumentMatchers.any(VerifiedCaller.class), org.mockito.ArgumentMatchers.eq(500)))
                .thenReturn(Map.of("bookingId", bookingId.toString(), "points", List.of()));

        fullMvc.perform(get("/api/tracking/" + bookingId).with(as(customerId, UserRole.CUSTOMER)))
                .andExpect(status().isOk());
        fullMvc.perform(get("/api/v1/tracking/" + bookingId + "/history").with(as(customerId, UserRole.CUSTOMER)))
                .andExpect(status().isOk());
        fullMvc.perform(post("/api/tracking/" + bookingId + "/device-status")
                        .with(as(workerUserId, UserRole.WORKER))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"state\":\"GPS_DISABLED\"}"))
                .andExpect(status().isOk());

        verify(deviceStatusStore).report(bookingId, DeviceGpsState.GPS_DISABLED);
    }
}
