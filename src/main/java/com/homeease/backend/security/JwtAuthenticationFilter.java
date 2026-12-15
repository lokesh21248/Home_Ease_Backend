package com.homeease.backend.security;

import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final com.homeease.backend.repository.WorkerRepository workerRepository;

    @Value("${homeease.security.allow-legacy-uuid-auth:false}")
    private boolean allowLegacyUuidAuth;

    public JwtAuthenticationFilter(JwtService jwtService,
                                   @Lazy UserRepository userRepository,
                                   @Lazy com.homeease.backend.repository.WorkerRepository workerRepository) {
        this.jwtService = jwtService;
        this.userRepository = userRepository;
        this.workerRepository = workerRepository;
    }

    /** Browsing that anonymous callers may already do; holding a guest token must not take it away. */
    private static final java.util.regex.Pattern GUEST_PUBLIC_READ = java.util.regex.Pattern.compile(
            "/(services|sub-services|categories|catalog|banners|explore|explore-services|customer/explore-services"
                    + "|coupons|service-detail|slots|slot-holds|bookings/available-dates|bookings/available-slots"
                    + "|bookings/time-slots|bookings/slots|booking/slots|bookings/nearby-workers|service-areas"
                    + "|serviceability|geo|app-version|app|health)(/.*)?");
    private static final String GUEST_ID = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private static final String GUEST_ADDRESSES = "/(user|users|users/me|user/me)/addresses";

    private static String apiPath(HttpServletRequest request) {
        String raw = request.getServletPath();
        if (raw == null || raw.isEmpty()) {
            raw = request.getRequestURI().substring(request.getContextPath().length());
        }
        return raw.replaceFirst("^/api(?:/v1)?(?=/)", "");
    }

    /**
     * A booking credential: public browsing, and reading, tracking, cancelling, retrying and rating that one booking.
     * Nothing else - no other booking, no new booking, no account data.
     */
    static boolean bookingScopeAllows(HttpServletRequest request, String bookingId) {
        if (!bookingId.matches(GUEST_ID)) {
            return false;
        }
        String path = apiPath(request);
        String method = request.getMethod();
        if ("OPTIONS".equals(method) || path.startsWith("/auth/")) {
            return true;
        }
        if ("GET".equals(method)) {
            if (GUEST_PUBLIC_READ.matcher(path).matches()) {
                return true;
            }
            if (path.equals("/tracking/distance")) {
                return bookingId.equalsIgnoreCase(request.getParameter("bookingId"));
            }
            String id = "(?i:" + bookingId + ")";
            return path.matches("/bookings/" + id + "(/(status|pin|service-pin|events|session|extensions))?")
                    || path.matches("/tracking/" + id + "(/(history|route|location))?")
                    || path.matches("/tracking/(latest|session)/" + id);
        }
        if ("POST".equals(method)) {
            return path.equals("/slot-holds") || path.equals("/coupons/validate") || path.equals("/user/fcm-token")
                    || path.matches("/bookings/(?i:" + bookingId + ")/(cancel|retry-dispatch|retry-matching|rating)")
                    || path.matches("/bookings/(?i:" + bookingId + ")/extensions/" + GUEST_ID + "/(approve|reject)");
        }
        return "DELETE".equals(method) && path.matches("/slot-holds/" + GUEST_ID);
    }

    /**
     * Anonymous customer tokens are limited to browsing and their own booking workflow (the controllers still check
     * that the booking belongs to the guest). OTP login is independent.
     */
    static boolean guestPathAllowed(HttpServletRequest request) {
        String path = apiPath(request);
        String method = request.getMethod();
        if ("OPTIONS".equals(method) || path.startsWith("/auth/")) {
            return true;
        }
        if (path.matches(GUEST_ADDRESSES + "(/" + GUEST_ID + ")?")) {
            return true;
        }
        if ("GET".equals(method)) {
            return GUEST_PUBLIC_READ.matcher(path).matches()
                    || path.equals("/user/me") || path.equals("/users/me")
                    || path.equals("/bookings/my-bookings")
                    || path.matches("/bookings/" + GUEST_ID + "(/(status|pin|service-pin|events|session|extensions))?")
                    || path.startsWith("/tracking/");
        }
        if ("POST".equals(method)) {
            return path.equals("/bookings") || path.equals("/bookings/instant") || path.equals("/bookings/scheduled")
                    || path.equals("/bookings/validate")
                    || path.equals("/slot-holds") || path.equals("/coupons/validate") || path.equals("/user/fcm-token")
                    || path.matches("/bookings/" + GUEST_ID + "/(cancel|retry-dispatch|retry-matching|rating)")
                    || path.matches("/bookings/" + GUEST_ID + "/extensions/" + GUEST_ID + "/(approve|reject)");
        }
        return "DELETE".equals(method) && path.matches("/slot-holds/" + GUEST_ID);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");

        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring(7).trim();
            Map<String, Object> claims = jwtService.validateAndExtractClaims(token);

            if (claims != null && SecurityContextHolder.getContext().getAuthentication() == null) {
                try {
                    Object userIdObj = claims.get("userId") != null ? claims.get("userId") : claims.get("sub");
                    if (userIdObj != null) {
                        UUID userId = UUID.fromString(userIdObj.toString());
                        String roleStr = claims.get("role") != null ? claims.get("role").toString() : "CUSTOMER";
                        UserRole role;
                        try {
                            role = UserRole.valueOf(roleStr);
                        } catch (Exception e) {
                            role = UserRole.CUSTOMER;
                        }

                        String phoneNumber = claims.get("phoneNumber") != null ? claims.get("phoneNumber").toString() : "";
                        Object bookingScope = claims.get(JwtService.BOOKING_SCOPE_CLAIM);
                        if (bookingScope != null) {
                            if (!bookingScopeAllows(request, bookingScope.toString())) {
                                response.sendError(403, "This access is limited to one booking.");
                                return;
                            }
                        } else if (phoneNumber.startsWith("g:") && !guestPathAllowed(request)) {
                            response.sendError(403, "Guest sessions are limited to customer booking.");
                            return;
                        }
                        String fullName = claims.get("fullName") != null ? claims.get("fullName").toString() : "";
                        String email = claims.get("email") != null ? claims.get("email").toString() : null;

                        List<SimpleGrantedAuthority> authorities = new java.util.ArrayList<>();
                        authorities.add(new SimpleGrantedAuthority("ROLE_" + role.name()));

                        UserPrincipal principal = UserPrincipal.builder()
                                .userId(userId)
                                .phoneNumber(phoneNumber)
                                .email(email)
                                .role(role)
                                .authorities(authorities)
                                .jwtVerified(true)
                                .build();

                        UsernamePasswordAuthenticationToken authentication =
                                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
                        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                        SecurityContextHolder.getContext().setAuthentication(authentication);
                        logger.debug("Authenticated user {} with role ROLE_{}", userId, role.name());
                    }
                } catch (Exception e) {
                    logger.warn("Could not set user authentication in SecurityContext: {}", e.getMessage());
                }
            }
        }

        // Safe DB-verified fallback: if no JWT or unparsed Bearer / X-User-Id
        if (allowLegacyUuidAuth && SecurityContextHolder.getContext().getAuthentication() == null) {
            UUID directUserId = null;
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String potentialUuid = authHeader.substring(7).trim();
                try {
                    directUserId = UUID.fromString(potentialUuid);
                } catch (IllegalArgumentException ignored) {}
            }
            if (directUserId == null) {
                String xUserId = request.getHeader("X-User-Id");
                if (xUserId != null && !xUserId.isBlank()) {
                    try {
                        directUserId = UUID.fromString(xUserId.trim());
                    } catch (IllegalArgumentException ignored) {}
                }
            }

            if (directUserId != null) {
                try {
                    Optional<User> userOpt = userRepository.findById(directUserId);
                    if (userOpt.isEmpty() && workerRepository != null) {
                        userOpt = workerRepository.findByIdWithUser(directUserId).map(Worker::getUser);
                    }
                    if (userOpt.isEmpty() && workerRepository != null) {
                        userOpt = workerRepository.findByUserIdWithUser(directUserId).map(Worker::getUser);
                    }

                    if (userOpt.isPresent()) {
                        User user = userOpt.get();
                        UserRole role = user.getRole() != null ? user.getRole() : UserRole.WORKER;
                        List<SimpleGrantedAuthority> authorities = new java.util.ArrayList<>();
                        authorities.add(new SimpleGrantedAuthority("ROLE_" + role.name()));

                        UserPrincipal principal = UserPrincipal.builder()
                                .userId(user.getUserId())
                                .phoneNumber(user.getPhoneNumber() != null ? user.getPhoneNumber() : "")
                                .email(user.getEmail())
                                .role(role)
                                .authorities(authorities)
                                .build();

                        UsernamePasswordAuthenticationToken authentication =
                                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
                        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                        SecurityContextHolder.getContext().setAuthentication(authentication);
                        logger.debug("Authenticated user {} via verified UUID fallback with role ROLE_{}", user.getUserId(), role.name());
                    } else {
                        logger.warn("Direct UUID fallback lookup failed: no User or Worker found for UUID {}", directUserId);
                    }
                } catch (Exception e) {
                    logger.warn("Failed authenticating verified UUID fallback for {}: {}", directUserId, e.getMessage());
                }
            }
        }

        filterChain.doFilter(request, response);
    }
}

