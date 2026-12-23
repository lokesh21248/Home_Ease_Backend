package com.homeease.backend.routing;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.tracking.GpsFix;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OsrmPilotClientTest {
    private HttpServer server;
    private String base;
    private final AtomicReference<String> request = new AtomicReference<>();
    private final AtomicReference<String> response = new AtomicReference<>();
    private volatile int status = 200;
    private volatile CountDownLatch blocker;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            request.set(exchange.getRequestURI().toString());
            if (blocker != null) {
                try { blocker.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            byte[] body = response.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach void stop() { if (server != null) server.stop(0); }
    private OsrmPilotClient client() { return new OsrmPilotClient(base, new ObjectMapper()); }

    @Test void parsesOsrmRouteAndSendsLongitudeFirst() throws Exception {
        response.set("{\"code\":\"Ok\",\"routes\":[{\"distance\":850.5,\"duration\":140.2}]}");
        var route = client().route(17.44, 78.39, 17.45, 78.40);
        assertEquals(850.5, route.distanceMeters());
        assertEquals(140.2, route.durationSeconds());
        assertTrue(request.get().startsWith("/route/v1/driving/78.390000,17.440000;78.400000,17.450000?"));
        assertTrue(request.get().contains("overview=false"));
    }

    @Test void noRouteAndMalformedFieldsAreNotFabricated() {
        response.set("{\"code\":\"NoRoute\"}");
        assertThrows(IOException.class, () -> client().route(17.44, 78.39, 17.45, 78.40));
        response.set("{\"code\":\"Ok\",\"routes\":[{\"distance\":-1,\"duration\":22}]}");
        assertThrows(IOException.class, () -> client().route(17.44, 78.39, 17.45, 78.40));
        response.set("{}"); status = 503;
        assertThrows(IOException.class, () -> client().route(17.44, 78.39, 17.45, 78.40));
    }

    @Test void parsesMatchingConfidenceAndPartialMatches() throws Exception {
        response.set("{\"code\":\"Ok\",\"matchings\":[{\"confidence\":0.89}],\"tracepoints\":[{},null,{}]}");
        List<GpsFix> points = List.of(new GpsFix(17.44, 78.39, 10000, 8.0, null, null),
                new GpsFix(17.441, 78.391, 20000, 12.0, null, null),
                new GpsFix(17.442, 78.392, 30000, 5.0, null, null));
        var match = client().match(points);
        assertEquals(0.89, match.confidence());
        assertEquals(2, match.matchedPoints());
        assertTrue(request.get().contains("timestamps=10;20;30"));
        assertTrue(request.get().contains("radiuses=8.0;12.0;5.0"));
        response.set("{\"code\":\"Ok\",\"matchings\":[{},{}],\"tracepoints\":[{},null,{}]}");
        assertThrows(IOException.class, () -> client().match(points));
    }

    @Test void optionalPilotDoesNotWaitForSlowProviderAndDropsExtraWork() throws Exception {
        response.set("{\"code\":\"Ok\",\"routes\":[{\"distance\":100,\"duration\":10}]}");
        blocker = new CountDownLatch(1);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OsrmShadowPilot pilot = new OsrmShadowPilot(new ObjectMapper(), registry, base, 100, 1000, false);
        try {
            ComputedRoute google = new ComputedRoute("test", 120, 15, 12L);
            long start = System.nanoTime();
            pilot.compareRoute(UUID.randomUUID(), 17.44, 78.39, 17.45, 78.4, google);
            pilot.compareRoute(UUID.randomUUID(), 17.44, 78.39, 17.45, 78.4, google);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 900, "No caller waits on OSRM");
            assertEquals(1, registry.counter("homeease.osrm.pilot.dropped").count());
            blocker.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (registry.counter("homeease.osrm.pilot.route.success").count() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, registry.counter("homeease.osrm.pilot.route.success").count());
            assertEquals(20, registry.summary("homeease.osrm.pilot.distance.delta.meters").totalAmount());
        } finally {
            blocker.countDown();
            pilot.close();
        }
    }

    @Test void missingEndpointDoesNotStartCalls() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OsrmShadowPilot pilot = new OsrmShadowPilot(new ObjectMapper(), registry, "", 100, 1000, true);
        try {
            pilot.compareRoute(UUID.randomUUID(), 17.44, 78.39, 17.45, 78.4, new ComputedRoute("test", 1, 1, null));
            assertNull(request.get());
            assertEquals(0, registry.counter("homeease.osrm.pilot.route.failure").count());
        } finally { pilot.close(); }
    }
}
