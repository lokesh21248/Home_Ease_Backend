package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.BookingResponse;
import com.homeease.backend.dto.CartDto.*;
import com.homeease.backend.dto.ServiceDetailDto.ServiceDetailResponse;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class ServiceDetailAndCartSystemTest {

    @Mock private ServiceRepository serviceRepository;
    @Mock private ServiceDurationRepository durationRepository;
    @Mock private ServicePackageRepository packageRepository;
    @Mock private ServiceFeatureRepository featureRepository;
    @Mock private ServiceHowItWorksRepository howItWorksRepository;
    @Mock private ServiceInstructionRepository instructionRepository;
    @Mock private ServiceImageRepository imageRepository;
    @Mock private SubServiceRepository subServiceRepository;

    @Mock private BookingCartRepository cartRepository;
    @Mock private BookingCartItemRepository cartItemRepository;
    @Mock private BookingRepository bookingRepository;
    @Mock private BookingServiceItemRepository bookingServiceItemRepository;
    @Mock private BookingPricingDetailRepository pricingDetailRepository;
    @Mock private BookingStatusHistoryRepository statusHistoryRepository;
    @Mock private UserRepository userRepository;
    @Mock private CouponRepository couponRepository;
    @Mock private ServiceAreaService serviceAreaService;
    @Mock private BookingAssignmentService assignmentService;
    @Mock private BookingDomainEventService domainEventService;

    private ObjectMapper objectMapper = new ObjectMapper();
    private ServiceDetailService serviceDetailService;
    private PricingEngineService pricingEngineService;
    private BookingCartService cartService;
    private CartCheckoutService checkoutService;

    private UUID serviceId;
    private UUID durationId;
    private UUID userId;
    private ServiceEntity service;
    private ServiceDuration duration;
    private User user;

    @BeforeEach
    void setUp() {
        serviceDetailService = new ServiceDetailService(
                serviceRepository,
                durationRepository,
                packageRepository,
                featureRepository,
                howItWorksRepository,
                instructionRepository,
                imageRepository,
                subServiceRepository,
                objectMapper
        );

        pricingEngineService = new PricingEngineService(couponRepository, objectMapper);

        cartService = new BookingCartService(
                cartRepository,
                cartItemRepository,
                userRepository,
                serviceRepository,
                durationRepository,
                packageRepository,
                subServiceRepository,
                pricingEngineService
        );

        checkoutService = new CartCheckoutService(
                cartRepository,
                cartItemRepository,
                bookingRepository,
                bookingServiceItemRepository,
                pricingDetailRepository,
                statusHistoryRepository,
                userRepository,
                subServiceRepository,
                couponRepository,
                serviceAreaService,
                assignmentService,
                domainEventService,
                pricingEngineService
        );

        serviceId = UUID.randomUUID();
        durationId = UUID.randomUUID();
        userId = UUID.randomUUID();

        service = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("Hourly Cleaning Service")
                .description("Professional home cleaning")
                .startingPrice(new BigDecimal("99.00"))
                .rating(new BigDecimal("4.9"))
                .totalReviews(1200)
                .bookingTypes("INSTANT,SCHEDULED")
                .isActive(true)
                .build();

        duration = ServiceDuration.builder()
                .durationId(durationId)
                .service(service)
                .minutes(60)
                .label("60 Mins")
                .price(new BigDecimal("199.00"))
                .originalPrice(new BigDecimal("299.00"))
                .isActive(true)
                .displayOrder(1)
                .build();

        user = User.builder()
                .userId(userId)
                .fullName("John Customer")
                .phoneNumber("+919876543210")
                .build();
    }

    @Test
    @DisplayName("Service Detail API returns dynamic durations, packages, and starting price")
    void testGetServiceDetail() {
        when(serviceRepository.findById(serviceId)).thenReturn(Optional.of(service));
        when(durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(serviceId))
                .thenReturn(List.of(duration));
        when(packageRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAsc(serviceId))
                .thenReturn(Collections.emptyList());
        when(featureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(Collections.emptyList());
        when(howItWorksRepository.findByService_ServiceIdOrderByStepNumberAsc(serviceId))
                .thenReturn(Collections.emptyList());
        when(instructionRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(Collections.emptyList());
        when(imageRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(Collections.emptyList());
        when(subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId))
                .thenReturn(Collections.emptyList());

        ServiceDetailResponse response = serviceDetailService.getServiceDetail(serviceId);

        assertNotNull(response);
        assertEquals("Hourly Cleaning Service", response.getServiceName());
        assertEquals(1, response.getDurations().size());
        assertEquals(60, response.getDurations().get(0).getMinutes());
        assertEquals(new BigDecimal("199.00"), response.getDurations().get(0).getPrice());
        assertEquals(new BigDecimal("99.00"), response.getStartingPrice());
    }

    @Test
    @DisplayName("Pricing Engine computes 18% GST, platform fee, and coupon discount correctly")
    void testPricingEngineCalculation() {
        BookingCartItem item = BookingCartItem.builder()
                .cartItemId(UUID.randomUUID())
                .service(service)
                .duration(duration)
                .unitPrice(new BigDecimal("200.00"))
                .quantity(2)
                .build();

        Coupon coupon = Coupon.builder()
                .code("SAVE50")
                .discountType(DiscountModel.FIXED_AMOUNT)
                .discountVal(new BigDecimal("50.00"))
                .minOrderValue(new BigDecimal("200.00"))
                .validFrom(Instant.now().minus(1, ChronoUnit.DAYS))
                .validUntil(Instant.now().plus(1, ChronoUnit.DAYS))
                .isActive(true)
                .build();

        when(couponRepository.findByCodeAndIsActiveTrue("SAVE50")).thenReturn(Optional.of(coupon));

        PricingEngineService.PriceBreakdown result = pricingEngineService.calculateCartPricing(List.of(item), "SAVE50");

        assertNotNull(result);
        assertEquals(new BigDecimal("400.00"), result.getSubtotal()); // 200 * 2
        assertEquals(new BigDecimal("49.00"), result.getAdditionalCharges()); // Platform fee
        // Taxable = 400 + 49 = 449.00 * 0.18 = 80.82
        assertEquals(new BigDecimal("80.82"), result.getTaxAmount());
        assertEquals(new BigDecimal("50.00"), result.getDiscountAmount());
        // Final = 400 + 49 + 80.82 - 50 = 479.82
        assertEquals(new BigDecimal("479.82"), result.getFinalPayableAmount());
        assertNotNull(result.getBreakdownJson());
    }

    @Test
    @DisplayName("BookingCartService adds duration item securely using database price")
    void testAddToCart() {
        BookingCart cart = BookingCart.builder().cartId(UUID.randomUUID()).user(user).items(new ArrayList<>()).build();

        when(cartRepository.findByUser_UserId(userId)).thenReturn(Optional.of(cart));
        when(serviceRepository.findById(serviceId)).thenReturn(Optional.of(service));
        when(durationRepository.findById(durationId)).thenReturn(Optional.of(duration));
        when(cartItemRepository.findByCart_CartIdAndService_ServiceIdAndDuration_DurationId(cart.getCartId(), serviceId, durationId))
                .thenReturn(Optional.empty());

        AddToCartRequest req = AddToCartRequest.builder()
                .serviceId(serviceId)
                .durationId(durationId)
                .quantity(1)
                .build();

        cartService.addToCart(userId, req);

        verify(cartItemRepository, times(1)).save(argThat(item ->
                item.getUnitPrice().compareTo(new BigDecimal("199.00")) == 0 &&
                item.getQuantity() == 1
        ));
    }

    @Test
    @DisplayName("Cart Checkout converts cart items into booking and records domain event")
    void testCartCheckout() {
        UUID cartId = UUID.randomUUID();
        BookingCart cart = BookingCart.builder().cartId(cartId).user(user).build();

        BookingCartItem item = BookingCartItem.builder()
                .cartItemId(UUID.randomUUID())
                .service(service)
                .duration(duration)
                .unitPrice(new BigDecimal("199.00"))
                .quantity(1)
                .build();

        SubService defaultSub = SubService.builder()
                .subServiceId(UUID.randomUUID())
                .service(service)
                .name("Hourly Cleaning Service")
                .pricingType(PricingModel.FIXED)
                .basePrice(new BigDecimal("199.00"))
                .estimatedMins(60)
                .imageUrl("https://firstdoor.com/cleaning.png")
                .isActive(true)
                .isDefault(true)
                .build();

        when(cartRepository.findByUser_UserId(userId)).thenReturn(Optional.of(cart));
        when(cartItemRepository.findByCart_CartId(cartId)).thenReturn(List.of(item));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(subServiceRepository.findByService_ServiceIdAndIsDefaultTrue(serviceId)).thenReturn(Optional.of(defaultSub));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CheckoutFromCartRequest checkoutReq = CheckoutFromCartRequest.builder()
                .bookingType("INSTANT")
                .userLat(12.9716)
                .userLng(77.5946)
                .address("123 Indiranagar, Bangalore")
                .pincode("560038")
                .paymentMethod(PaymentMode.UPI)
                .idempotencyKey(UUID.randomUUID().toString())
                .build();

        BookingResponse response = checkoutService.checkout(userId, checkoutReq);

        assertNotNull(response);
        assertEquals(BookingStage.REQUESTED, response.getStatus());
        assertEquals(BookingType.INSTANT, response.getBookingType());
        verify(pricingDetailRepository, times(1)).save(any(BookingPricingDetail.class));
        verify(statusHistoryRepository, times(1)).save(any(BookingStatusHistory.class));
        verify(domainEventService, times(1)).recordEvent(
                any(Booking.class), eq(BookingEventType.BOOKING_CREATED), isNull(),
                eq(BookingStage.REQUESTED), eq(BookingActorType.CUSTOMER), eq(userId),
                anyString(), isNull(), isNull()
        );
        verify(cartItemRepository, times(1)).deleteByCart_CartId(cartId);
    }

    @Test
    @DisplayName("Cart Checkout enforces STARTING_FROM quote confirmation and honors ServiceEntity.workerPayout")
    void testCartCheckoutEnforcesStartingFromAndWorkerPayoutSnapshot() {
        UUID cartId = UUID.randomUUID();
        BookingCart cart = BookingCart.builder().cartId(cartId).user(user).build();

        ServiceEntity sfService = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("AC Deep Overhaul")
                .basePrice(new BigDecimal("200.00"))
                .startingPrice(new BigDecimal("200.00"))
                .pricingType(PricingModel.STARTING_FROM)
                .requireConfirmedQuote(true)
                .workerPayout(new BigDecimal("155.00"))
                .platformCommission(new BigDecimal("45.00"))
                .bookingTypes("INSTANT,SCHEDULED")
                .isActive(true)
                .build();

        BookingCartItem item = BookingCartItem.builder()
                .cartItemId(UUID.randomUUID())
                .service(sfService)
                .unitPrice(new BigDecimal("200.00"))
                .quantity(1)
                .build();

        SubService defaultSub = SubService.builder()
                .subServiceId(UUID.randomUUID())
                .service(sfService)
                .name("AC Deep Overhaul")
                .pricingType(PricingModel.STARTING_FROM)
                .basePrice(new BigDecimal("200.00"))
                .estimatedMins(60)
                .imageUrl("https://firstdoor.com/ac.png")
                .isActive(true)
                .isDefault(true)
                .build();

        when(cartRepository.findByUser_UserId(userId)).thenReturn(Optional.of(cart));
        when(cartItemRepository.findByCart_CartId(cartId)).thenReturn(List.of(item));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(subServiceRepository.findByService_ServiceIdAndIsDefaultTrue(serviceId)).thenReturn(Optional.of(defaultSub));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CheckoutFromCartRequest unconfirmed = CheckoutFromCartRequest.builder()
                .bookingType("INSTANT")
                .userLat(12.9716)
                .userLng(77.5946)
                .address("123 Indiranagar, Bangalore")
                .pincode("560038")
                .paymentMethod(PaymentMode.UPI)
                .quoteConfirmed(false)
                .build();

        assertThrows(com.homeease.backend.exception.BadRequestException.class,
                () -> checkoutService.checkout(userId, unconfirmed));

        CheckoutFromCartRequest confirmed = CheckoutFromCartRequest.builder()
                .bookingType("INSTANT")
                .userLat(12.9716)
                .userLng(77.5946)
                .address("123 Indiranagar, Bangalore")
                .pincode("560038")
                .paymentMethod(PaymentMode.UPI)
                .quoteConfirmed(true)
                .confirmedQuoteAmount(new BigDecimal("200.00"))
                .idempotencyKey(UUID.randomUUID().toString())
                .build();

        BookingResponse response = checkoutService.checkout(userId, confirmed);
        assertEquals(0, new BigDecimal("155.00").compareTo(response.getWorkerPayout()));
        assertEquals(0, new BigDecimal("45.00").compareTo(response.getPlatformCommission()));
    }

    @Test
    @DisplayName("ServiceSessionService records pre-tax commission snapshot without folding GST into platformCommissionAmount")
    void testSessionCompletionExcludesGstFromPlatformCommission() {
        ServiceSessionRepository sessionRepo = mock(ServiceSessionRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        FcmNotificationService fcm = mock(FcmNotificationService.class);
        org.springframework.messaging.simp.SimpMessagingTemplate stomp =
                mock(org.springframework.messaging.simp.SimpMessagingTemplate.class);
        ServiceSessionService sessionService = new ServiceSessionService(
                sessionRepo, bookingRepository, paymentRepo, domainEventService, fcm, stomp);

        UUID workerUserId = UUID.randomUUID();
        User workerUser = User.builder().userId(workerUserId).role(UserRole.WORKER).build();
        Worker worker = Worker.builder().workerId(UUID.randomUUID()).user(workerUser).build();
        Booking booking = Booking.builder()
                .bookingId(UUID.randomUUID())
                .user(user)
                .worker(worker)
                .service(service)
                .baseAmount(new BigDecimal("500.00"))
                .extraAmount(BigDecimal.ZERO)
                .taxAmount(new BigDecimal("90.00"))
                .discountAmount(BigDecimal.ZERO)
                .workerPayoutSnapshot(new BigDecimal("400.00"))
                .platformCommissionSnapshot(new BigDecimal("100.00"))
                .status(BookingStage.IN_PROGRESS)
                .build();
        ServiceSession activeSession = ServiceSession.builder()
                .sessionId(UUID.randomUUID())
                .booking(booking)
                .worker(worker)
                .customer(user)
                .startedAt(Instant.now().minusSeconds(1800))
                .status(ServiceSessionStatus.ACTIVE)
                .build();

        when(sessionRepo.findActiveSessionForBooking(booking.getBookingId())).thenReturn(Optional.of(activeSession));
        when(sessionRepo.save(any(ServiceSession.class))).thenAnswer(inv -> inv.getArgument(0));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepo.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        sessionService.completeSession(booking, workerUserId);

        verify(paymentRepo).save(argThat(p ->
                p.getGrossAmount().compareTo(new BigDecimal("590.00")) == 0
                        && p.getWorkerPayoutAmount().compareTo(new BigDecimal("400.00")) == 0
                        && p.getPlatformCommissionAmount().compareTo(new BigDecimal("100.00")) == 0
                        && p.getPlatformCommissionPercent().compareTo(new BigDecimal("20.00")) == 0
        ));
    }
}

