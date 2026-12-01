package com.homeease.backend.guest;

import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.security.UserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.security.SecureRandom;
import java.util.Base64;

/** An anonymous customer is recognised by the opaque marker stored where a phone number would be. */
public final class GuestIdentity {

    public static final String MARKER_PREFIX = "g:";
    private static final SecureRandom RANDOM = new SecureRandom();

    private GuestIdentity() {
    }

    /** A new placeholder account. It is never matched to a real account by an unverified number. */
    public static User newGuest(String displayName) {
        byte[] entropy = new byte[12];
        RANDOM.nextBytes(entropy);
        // The opaque marker fits the unique 20-character phone_number column.
        String marker = MARKER_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        return User.builder().role(UserRole.CUSTOMER).fullName(displayName).phoneNumber(marker).build();
    }

    public static boolean isGuestMarker(String phoneNumber) {
        return phoneNumber != null && phoneNumber.startsWith(MARKER_PREFIX);
    }

    /** Whether the current request is authenticated with a guest token. */
    public static boolean isCurrentCallerGuest() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof UserPrincipal p && isGuestMarker(p.getPhoneNumber());
    }
}
