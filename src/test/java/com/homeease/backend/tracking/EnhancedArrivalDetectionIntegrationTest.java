package com.homeease.backend.tracking;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.routing.RouteContext;
import com.homeease.backend.service.BookingAssignmentService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class EnhancedArrivalDetectionIntegrationTest {
    @Test
    @SuppressWarnings("unchecked")
    void assignedPartnerOnlyAndExistingTransitionIsInvokedAfterThreeFixes() {
        UUID booking = UUID.randomUUID(), worker = UUID.randomUUID(), user = UUID.randomUUID();
        double lat = 17.4486, lng = 78.3908;
        long now = 1_800_000_020_000L;
        BookingRouteContextLoader loader = mock(BookingRouteContextLoader.class);
        when(loader.load(booking)).thenReturn(Optional.of(new RouteContext(
                booking, BookingStage.ON_THE_WAY, UUID.randomUUID(), user, worker, lat, lng)));
        ObjectProvider<BookingAssignmentService> provider = mock(ObjectProvider.class);
        BookingAssignmentService assignment = mock(BookingAssignmentService.class);
        when(provider.getObject()).thenReturn(assignment);
        ArrivalDetectionService service = new ArrivalDetectionService(loader, provider,
                mock(SimpMessagingTemplate.class), new ArrivalGeofence(),
                Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC), true, 10_000);
        ReflectionTestUtils.setField(service, "enhancedEnabled", true);

        assertTrue(service.onFix(booking, UUID.randomUUID(),
                new GpsFix(lat, lng, now - 20_000, 5.0, 0.0, null)).isEmpty());
        assertTrue(service.onFix(booking, new GpsFix(lat, lng, now - 20_000, 5.0, 0.0, null)).isEmpty());
        service.onFix(booking, worker, new GpsFix(lat, lng, now - 20_000, 5.0, 0.0, null));
        service.onFix(booking, user, new GpsFix(lat, lng, now - 10_000, 5.0, 0.0, null));
        verifyNoInteractions(assignment);
        service.onFix(booking, worker, new GpsFix(lat, lng, now, 5.0, 0.0, null));
        verify(assignment).handleAutoArrival(booking, worker, lat, lng);
        verifyNoMoreInteractions(assignment);
    }
}
