package com.homeease.backend.service;

import com.homeease.backend.routing.GeoMath;
import com.uber.h3core.H3Core;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** H3 resolution 13 keeps preview cache cells at street-address scale. No worker is filtered by this index. */
final class H3PreviewCells {
    static final int RESOLUTION = 13;
    private static final Logger log = LoggerFactory.getLogger(H3PreviewCells.class);
    private final H3Core core;
    private volatile boolean failed;

    private H3PreviewCells(H3Core core) {
        this.core = core;
    }

    static H3PreviewCells tryCreate() {
        try {
            H3PreviewCells cells = new H3PreviewCells(H3Core.newInstance());
            // Exercise the actual JNI entry point before reporting that H3 is active.
            cells.core.latLngToCell(17.4486, 78.3908, RESOLUTION);
            log.info("H3 preview cache active at resolution {}", RESOLUTION);
            return cells;
        } catch (java.io.IOException | RuntimeException | LinkageError e) {
            log.warn("H3 preview unavailable; using existing coordinate cache: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    OptionalLong cell(double lat, double lng) {
        if (failed || !GeoMath.isValidCoordinate(lat, lng)) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(core.latLngToCell(lat, lng, RESOLUTION));
        } catch (RuntimeException | LinkageError e) {
            failed = true; // do not repeatedly attempt a broken native library
            log.warn("H3 preview indexing failed; using existing coordinate cache: {}", e.getClass().getSimpleName());
            return OptionalLong.empty();
        }
    }
}
