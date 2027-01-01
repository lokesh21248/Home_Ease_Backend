package com.homeease.backend.controller;

import com.homeease.backend.dto.SlotHoldDto.*;
import com.homeease.backend.guest.GuestBookingLimiter;
import com.homeease.backend.guest.GuestIdentity;
import com.homeease.backend.security.UserPrincipal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import com.homeease.backend.service.ServiceAreaService;
import com.homeease.backend.service.SlotHoldService;
import com.homeease.backend.service.WorkerAvailabilityService;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1", "/api"})
@CrossOrigin(origins = "*")
public class SlotHoldController {

    private final SlotHoldService slotHoldService;

    public SlotHoldController(SlotHoldService slotHoldService) {
        this.slotHoldService = slotHoldService;
    }

    private GuestBookingLimiter guestLimiter;
    private ServiceAreaService serviceAreaService;

    @Autowired(required = false)
    public void setGuestBookingLimiter(GuestBookingLimiter guestLimiter) {
        this.guestLimiter = guestLimiter;
    }

    @Autowired(required = false)
    public void setServiceAreaService(ServiceAreaService serviceAreaService) {
        this.serviceAreaService = serviceAreaService;
    }

    /**
     * Capacity-controlled slot discovery with Redis caching (Phase 1).
     * GET /api/v1/slots?serviceId={}&pincode={}&date=YYYY-MM-DD
     */
    @GetMapping("/slots")
    public ResponseEntity<List<SlotWindow>> getSlots(
            @RequestParam("serviceId") UUID serviceId,
            @RequestParam(value = "pincode", required = false) String pincode,
            @RequestParam(value = "date", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(value = "durationMinutes", required = false) Integer durationMinutes) {
        if (pincode != null && !pincode.isBlank() && serviceAreaService != null) {
            serviceAreaService.assertServiceable(pincode);
        }
        LocalDate queryDate = (date != null) ? date : LocalDate.now(WorkerAvailabilityService.IST_ZONE);
        List<SlotWindow> slots = slotHoldService.getSlots(serviceId, pincode, queryDate, durationMinutes);
        return ResponseEntity.ok(slots);
    }

    /**
     * Atomically holds a slot window for 10 minutes (Phase 1).
     * POST /api/v1/slot-holds
     */
    @PostMapping("/slot-holds")
    public ResponseEntity<HoldResponse> holdSlot(@Valid @RequestBody HoldRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal signedIn = auth != null && auth.getPrincipal() instanceof UserPrincipal p ? p : null;
        boolean unverified = signedIn == null || GuestIdentity.isCurrentCallerGuest();
        if (unverified && guestLimiter != null) {
            guestLimiter.checkSlotHold();
        }
        // The holder is whoever is calling, never an id supplied in the body.
        request.setUserId(signedIn == null ? null : signedIn.getUserId());
        HoldResponse response = slotHoldService.holdSlot(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * Explicitly releases an active slot hold.
     * DELETE /api/v1/slot-holds/{id}?lockToken={}
     */
    @DeleteMapping("/slot-holds/{id}")
    public ResponseEntity<Void> releaseHold(
            @PathVariable("id") UUID holdId,
            @RequestParam("lockToken") String lockToken) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        UserPrincipal signedIn = auth != null && auth.getPrincipal() instanceof UserPrincipal p ? p : null;
        UUID callerUserId = signedIn != null ? signedIn.getUserId() : null;
        slotHoldService.releaseHold(holdId, lockToken, callerUserId);
        return ResponseEntity.noContent().build();
    }
}

