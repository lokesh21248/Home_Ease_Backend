package com.homeease.backend.controller;

import com.homeease.backend.model.enums.BookingStage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Regression: a booking may remain active after the travel GPS session has ended. */
class BookingTrackingStatusContractTest {

    @Test
    void onlyOnTheWayCanAdvertiseLiveTravelTracking() {
        for (BookingStage status : BookingStage.values()) {
            assertThat(BookingController.isTravelTrackingActive(status))
                    .as("trackingActive for booking stage %s", status)
                    .isEqualTo(status == BookingStage.ON_THE_WAY);
        }
        assertThat(BookingController.isTravelTrackingActive(null)).isFalse();
    }
}
