package com.homeease.backend.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.routing.RouteContext;
import com.homeease.backend.security.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Clients may not publish to broker topics, and partner job-offer topics belong to their partner. */
@SuppressWarnings("unchecked")
class SocketPublishAndPartnerTopicTest {

    private static final UUID PARTNER = UUID.randomUUID();
    private static final UUID PARTNER_ENTITY = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    private static final UUID BOOKING = UUID.randomUUID();
    private static final UUID GUEST = UUID.randomUUID();

    private JwtService jwt;
    private BookingTopicSecurityInterceptor interceptor;

    @BeforeEach
    void setUp() {
        jwt = new JwtService(new ObjectMapper(), "core-interceptor-test-secret-0123456789-abcdefghijkl");
        ObjectProvider<JwtService> jwtProvider = mock(ObjectProvider.class);
        when(jwtProvider.getObject()).thenReturn(jwt);
        BookingRouteContextLoader bookings = mock(BookingRouteContextLoader.class);
        when(bookings.load(BOOKING)).thenReturn(Optional.of(new RouteContext(BOOKING, BookingStage.ON_THE_WAY,
                GUEST, PARTNER, PARTNER_ENTITY, 17.5, 78.5)));
        ObjectProvider<BookingRouteContextLoader> loaderProvider = mock(ObjectProvider.class);
        when(loaderProvider.getObject()).thenReturn(bookings);
        interceptor = new BookingTopicSecurityInterceptor(jwtProvider, loaderProvider)
                .protectPartnerTopics((user, segment) -> user.toString().equals(segment)
                        || (user.equals(PARTNER) && segment.equals(PARTNER_ENTITY.toString())));
    }

    private Map<String, Object> session(UUID user) {
        Map<String, Object> session = new HashMap<>();
        if (user != null) {
            frame(StompCommand.CONNECT, session, null, "Bearer " + jwt.generateToken(User.builder().userId(user)
                    .role(UserRole.WORKER).fullName("t").phoneNumber("1").build()));
        }
        return session;
    }

    private void frame(StompCommand command, Map<String, Object> session, String destination, String authorization) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionAttributes(session);
        if (destination != null) {
            accessor.setDestination(destination);
        }
        if (authorization != null) {
            accessor.addNativeHeader("Authorization", authorization);
        }
        accessor.setLeaveMutable(true);
        interceptor.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), null);
    }

    private Map<String, Object> bookingCredential() {
        Map<String, Object> session = new HashMap<>();
        User guest = User.builder().userId(GUEST).role(UserRole.CUSTOMER).fullName("g").phoneNumber("g:abc").build();
        frame(StompCommand.CONNECT, session, null,
                "Bearer " + jwt.generateBookingToken(guest, BOOKING, Instant.now().plusSeconds(600)));
        return session;
    }

    @Test
    void a_booking_credential_hears_its_own_booking_and_nothing_else() {
        for (String own : new String[] {"/topic/tracking/" + BOOKING, "/topic/booking/" + BOOKING}) {
            assertThatCode(() -> frame(StompCommand.SUBSCRIBE, bookingCredential(), own, null)).doesNotThrowAnyException();
        }
        for (String other : new String[] {"/topic/tracking/" + UUID.randomUUID(), "/topic/customer/" + GUEST,
                "/topic/worker/" + PARTNER + "/requests", "/topic/**", "/topic/anything"}) {
            assertThatThrownBy(() -> frame(StompCommand.SUBSCRIBE, bookingCredential(), other, null))
                    .as(other).isInstanceOf(SecurityException.class);
        }
        assertThatThrownBy(() -> frame(StompCommand.SEND, bookingCredential(), "/app/tracking/update", null))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void guests_are_refused_partner_topics_even_when_partner_protection_is_off() {
        ObjectProvider<JwtService> jwtProvider = mock(ObjectProvider.class);
        when(jwtProvider.getObject()).thenReturn(jwt);
        interceptor = new BookingTopicSecurityInterceptor(jwtProvider,
                (ObjectProvider<BookingRouteContextLoader>) mock(ObjectProvider.class));
        Map<String, Object> guest = new HashMap<>();
        frame(StompCommand.CONNECT, guest, null, "Bearer " + jwt.generateToken(User.builder().userId(GUEST)
                .role(UserRole.CUSTOMER).fullName("g").phoneNumber("g:abc").build()));
        assertThatThrownBy(() -> frame(StompCommand.SUBSCRIBE, guest, "/topic/worker/" + PARTNER + "/requests", null))
                .isInstanceOf(SecurityException.class);
        // partner sign-in behaviour is unchanged by default: a partner app that sends no token still subscribes
        assertThatCode(() -> frame(StompCommand.SUBSCRIBE, new HashMap<>(),
                "/topic/worker/" + PARTNER + "/requests", null)).doesNotThrowAnyException();
    }

    @Test
    void nobody_can_publish_straight_to_a_topic() {
        for (String destination : new String[] {"/topic/tracking/" + UUID.randomUUID(), "/topic/booking/x", "/queue/a"}) {
            assertThatThrownBy(() -> frame(StompCommand.SEND, session(OTHER), destination, null))
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Test
    void location_messages_need_a_signed_identity() {
        assertThatThrownBy(() -> frame(StompCommand.SEND, session(null), "/app/tracking/update", null))
                .isInstanceOf(SecurityException.class);
        assertThatCode(() -> frame(StompCommand.SEND, session(PARTNER), "/app/tracking/update", null))
                .doesNotThrowAnyException();
    }

    @Test
    void a_partner_hears_only_their_own_offers() {
        for (UUID id : new UUID[] {PARTNER, PARTNER_ENTITY}) {
            assertThatCode(() -> frame(StompCommand.SUBSCRIBE, session(PARTNER), "/topic/worker/" + id + "/requests", null))
                    .doesNotThrowAnyException();
        }
        for (String destination : new String[] {"/topic/worker/" + PARTNER + "/requests", "/topic/workers/" + PARTNER,
                "/topic/worker/*/requests", "/topic/**"}) {
            assertThatThrownBy(() -> frame(StompCommand.SUBSCRIBE, session(OTHER), destination, null))
                    .as(destination).isInstanceOf(SecurityException.class);
        }
        assertThatThrownBy(() -> frame(StompCommand.SUBSCRIBE, session(null), "/topic/worker/" + PARTNER + "/stream", null))
                .isInstanceOf(SecurityException.class);
    }
}
