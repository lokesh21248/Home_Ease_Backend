package com.homeease.backend.controller;

import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.repository.BookingEventRepository;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Retry matching: only the booking's customer (or an admin) may trigger it, and it must report the real outcome. */
@WebMvcTest(BookingController.class)
@AutoConfigureMockMvc(addFilters = false)
class RetryDispatchAuthorizationTest {

    @Autowired private MockMvc mockMvc;

    @MockBean private BookingStateMachine bookingStateMachine;
    @MockBean private DispatchEngine dispatchEngine;
    @MockBean private InstantBookingService instantBookingService;
    @MockBean private ScheduledBookingService scheduledBookingService;
    @MockBean private WorkerAvailabilityService availabilityService;
    @MockBean private BookingAssignmentService assignmentService;
    @MockBean private BookingCancellationService cancellationService;
    @MockBean private BookingOtpService bookingOtpService;
    @MockBean private ServiceSessionService sessionService;
    @MockBean private BookingEventRepository bookingEventRepository;
    @MockBean private BookingRepository bookingRepository;
    @MockBean private com.homeease.backend.repository.BookingServiceItemRepository bookingServiceItemRepository;
    @MockBean private WorkerRepository workerRepository;
    @MockBean private com.homeease.backend.repository.ReviewRepository reviewRepository;
    @MockBean private LedgerService ledgerService;
    @MockBean private FraudDetectionService fraudDetectionService;
    @MockBean private JwtService jwtService;

    private final UUID bookingId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private Booking booking;

    @BeforeEach
    void setUp() {
        booking = Booking.builder().bookingId(bookingId).status(BookingStage.WORKER_NOT_FOUND)
                .user(User.builder().userId(ownerId).build()).build();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(booking));
        when(bookingServiceItemRepository.findByBooking_BookingId(bookingId)).thenReturn(List.of());
    }

    @AfterEach
    void clearAuthentication() {
        TestAuth.clear();
    }

    @Test
    void another_customer_cannot_re_dispatch_the_booking() throws Exception {
        mockMvc.perform(post("/api/bookings/" + bookingId + "/retry-matching")
                        .with(TestAuth.customer(UUID.randomUUID())))
                .andExpect(status().isForbidden());
        verify(assignmentService, never()).dispatchInstantBookingById(any(), any());
        verify(bookingRepository, never()).save(any());
    }

    @Test
    void the_owner_is_told_when_no_partner_was_found() throws Exception {
        doAnswer(i -> {
            booking.setStatus(BookingStage.WORKER_NOT_FOUND);
            return null;
        }).when(assignmentService).dispatchInstantBookingById(any(), any());

        mockMvc.perform(post("/api/bookings/" + bookingId + "/retry-matching").with(TestAuth.customer(ownerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NO_PARTNER_AVAILABLE"));
    }

    @Test
    void the_owner_is_told_partners_were_alerted_when_the_search_is_running() throws Exception {
        doAnswer(i -> {
            booking.setStatus(BookingStage.SEARCHING);
            return null;
        }).when(assignmentService).dispatchInstantBookingById(any(), any());

        mockMvc.perform(post("/api/bookings/" + bookingId + "/retry-dispatch").with(TestAuth.customer(ownerId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANDIDATES_ALERTED"));
    }
}
