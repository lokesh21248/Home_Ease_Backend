package com.homeease.backend.guest;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** Booking without sign-in is off unless enabled, and under the production profile needs a second switch. */
@Component
public class GuestBookingSwitch {

    private final boolean on;

    public GuestBookingSwitch(Environment environment,
            @Value("${homeease.auth.guest-booking-enabled:false}") boolean enabled,
            @Value("${homeease.auth.guest-booking-allow-in-production:false}") boolean allowInProduction) {
        this.on = isOn(environment, enabled, allowInProduction);
    }

    public static boolean isOn(Environment environment, boolean enabled, boolean allowInProduction) {
        boolean production = environment.acceptsProfiles(Profiles.of("prod", "production"));
        boolean on = enabled && (!production || allowInProduction);
        if (enabled && !on) {
            LoggerFactory.getLogger(GuestBookingSwitch.class).warn(
                    "Guest booking is requested but stays OFF under the production profile "
                            + "(HOMEEASE_AUTH_GUEST_BOOKING_ALLOW_IN_PRODUCTION is not set).");
        }
        return on;
    }

    public boolean isOn() {
        return on;
    }
}
