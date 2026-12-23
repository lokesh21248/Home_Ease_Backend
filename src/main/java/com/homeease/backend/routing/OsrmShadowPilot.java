package com.homeease.backend.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.tracking.GpsFix;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Sampled, non-authoritative OSRM evaluation. No results enter booking, marker, ETA or PIN logic.
 * One worker, no backlog, a shared rate limit, bounded trace state and no raw location in metrics.
 */
@Component
@ConditionalOnProperty(name = "homeease.routes.osrm-pilot.enabled", havingValue = "true")
public class OsrmShadowPilot {
    private static final Logger log = LoggerFactory.getLogger(OsrmShadowPilot.class);
    private static final int MAX_TRACES = 500;
    private static final long TRACE_TTL_MS = 30_000;
    private final OsrmPilotClient client;
    private final int samplePercent;
    private final long interval;
    private final boolean matchEnabled;
    private final AtomicLong nextAllowed = new AtomicLong();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread t = new Thread(runnable, "osrm-shadow-pilot");
                t.setDaemon(true);
                return t;
            });
    private record Trace(UUID worker, Deque<GpsFix> fixes) {}
    private final Map<UUID, Trace> traces = new LinkedHashMap<>(64, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID, Trace> oldest) {
            return size() > MAX_TRACES;
        }
    };
    private final Counter routeOk, routeFailed, matchOk, matchFailed, dropped;
    private final DistributionSummary distanceDelta, staticDurationDelta, confidence, matchFraction;

    public OsrmShadowPilot(ObjectMapper json, MeterRegistry registry,
            @Value("${homeease.routes.osrm-pilot.base-url:}") String baseUrl,
            @Value("${homeease.routes.osrm-pilot.sample-percent:5}") int samplePercent,
            @Value("${homeease.routes.osrm-pilot.min-interval-ms:1000}") long minIntervalMs,
            @Value("${homeease.routes.osrm-pilot.match-enabled:false}") boolean matchEnabled) {
        OsrmPilotClient configured = null;
        try {
            configured = new OsrmPilotClient(baseUrl, json);
        } catch (RuntimeException e) {
            log.warn("OSRM pilot is inactive: configure an operator-controlled OSRM endpoint");
        }
        client = configured;
        this.samplePercent = Math.max(0, Math.min(100, samplePercent));
        interval = Math.max(1000, minIntervalMs);
        this.matchEnabled = matchEnabled;
        routeOk = registry.counter("homeease.osrm.pilot.route.success");
        routeFailed = registry.counter("homeease.osrm.pilot.route.failure");
        matchOk = registry.counter("homeease.osrm.pilot.match.success");
        matchFailed = registry.counter("homeease.osrm.pilot.match.failure");
        dropped = registry.counter("homeease.osrm.pilot.dropped");
        distanceDelta = registry.summary("homeease.osrm.pilot.distance.delta.meters");
        staticDurationDelta = registry.summary("homeease.osrm.pilot.static.duration.delta.seconds");
        confidence = registry.summary("homeease.osrm.pilot.match.confidence");
        matchFraction = registry.summary("homeease.osrm.pilot.match.fraction");
    }

    public void compareRoute(UUID booking, double lat, double lng, double destLat, double destLng, ComputedRoute google) {
        if (!sampled(booking)) return;
        submit(() -> {
            try {
                OsrmPilotClient.Route route = client.route(lat, lng, destLat, destLng);
                distanceDelta.record(Math.abs(route.distanceMeters() - google.distanceMeters()));
                if (google.staticDurationSeconds() != null) {
                    staticDurationDelta.record(Math.abs(route.durationSeconds() - google.staticDurationSeconds()));
                }
                routeOk.increment();
            } catch (Exception e) {
                routeFailed.increment(); // no location or upstream URLs in logs
            }
        });
    }

    public void observeFix(UUID booking, UUID worker, GpsFix fix) {
        if (!matchEnabled || !sampled(booking) || worker == null || fix == null
                || fix.accuracyM() == null || !Double.isFinite(fix.accuracyM())
                || fix.accuracyM() < 0 || fix.accuracyM() > 50) return;
        long now = System.currentTimeMillis();
        if (fix.timestampMs() <= 0 || now - fix.timestampMs() > TRACE_TTL_MS || fix.timestampMs() > now + 5000) return;
        List<GpsFix> snapshot;
        synchronized (traces) {
            traces.entrySet().removeIf(e -> now - e.getValue().fixes().getLast().timestampMs() > TRACE_TTL_MS);
            Trace trace = traces.get(booking);
            if (trace == null || !worker.equals(trace.worker())) {
                trace = new Trace(worker, new ArrayDeque<>());
                traces.put(booking, trace);
            }
            Deque<GpsFix> points = trace.fixes();
            if (!points.isEmpty() && fix.timestampMs() / 1000 <= points.getLast().timestampMs() / 1000) return;
            while (!points.isEmpty() && now - points.getFirst().timestampMs() > TRACE_TTL_MS) points.removeFirst();
            points.addLast(fix);
            while (points.size() > 5) points.removeFirst();
            if (points.size() < 3) return;
            snapshot = List.copyOf(points);
        }
        submit(() -> {
            try {
                OsrmPilotClient.Match match = client.match(snapshot);
                confidence.record(match.confidence());
                matchFraction.record((double) match.matchedPoints() / snapshot.size());
                matchOk.increment();
            } catch (Exception e) {
                matchFailed.increment();
            }
        });
    }

    private boolean sampled(UUID booking) {
        return client != null && booking != null && Math.floorMod(booking.hashCode(), 100) < samplePercent;
    }

    private void submit(Runnable task) {
        long now = System.currentTimeMillis();
        long next = nextAllowed.get();
        if (now < next || !nextAllowed.compareAndSet(next, now + interval)) {
            dropped.increment();
            return;
        }
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            dropped.increment();
        }
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
        synchronized (traces) { traces.clear(); }
    }
}
