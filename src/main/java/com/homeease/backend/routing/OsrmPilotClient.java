package com.homeease.backend.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.tracking.GpsFix;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** Private OSRM endpoint only. No Google credentials, redirects, coordinate logging or user-controlled host. */
final class OsrmPilotClient {
    record Route(double distanceMeters, double durationSeconds) {}
    record Match(double confidence, int matchedPoints) {}
    private final String base;
    private final ObjectMapper json;

    OsrmPilotClient(String baseUrl, ObjectMapper json) {
        URI uri = URI.create(baseUrl.trim());
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException("Invalid OSRM base URL");
        }
        this.base = uri.toASCIIString().replaceAll("/+$", "");
        this.json = json;
    }

    Route route(double lat, double lng, double destLat, double destLng) throws IOException {
        JsonNode root = request("/route/v1/driving/" + point(lat, lng) + ";" + point(destLat, destLng)
                + "?overview=false&steps=false&alternatives=false");
        JsonNode route = root.path("routes").path(0);
        return new Route(nonnegative(route.path("distance")), nonnegative(route.path("duration")));
    }

    Match match(List<GpsFix> points) throws IOException {
        if (points.size() < 3 || points.size() > 5) throw new IllegalArgumentException("Invalid trace length");
        String coords = points.stream().map(p -> point(p.lat(), p.lng())).collect(Collectors.joining(";"));
        String times = points.stream().map(p -> Long.toString(p.timestampMs() / 1000)).collect(Collectors.joining(";"));
        String radiuses = points.stream().map(p -> String.format(Locale.ROOT, "%.1f", Math.max(5, Math.min(50,
                p.accuracyM())))).collect(Collectors.joining(";"));
        JsonNode root = request("/match/v1/driving/" + coords + "?overview=false&steps=false&timestamps="
                + times + "&radiuses=" + radiuses + "&gaps=split&tidy=false");
        JsonNode matches = root.path("matchings");
        // Split traces are not treated as a confident match.
        if (!matches.isArray() || matches.size() != 1) throw new IOException("OSRM trace split or missing");
        double confidence = nonnegative(matches.path(0).path("confidence"));
        if (confidence > 1) throw new IOException("Invalid matching confidence");
        JsonNode tracepoints = root.path("tracepoints");
        if (!tracepoints.isArray() || tracepoints.size() != points.size()) throw new IOException("Malformed tracepoints");
        int matched = 0;
        for (JsonNode node : tracepoints) if (node.isObject()) matched++;
        return new Match(confidence, matched);
    }

    private JsonNode request(String path) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(base + path).toURL().openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(1500);
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) throw new IOException("OSRM request failed");
            try (InputStream stream = conn.getInputStream()) {
                byte[] body = stream.readNBytes(65_537);
                if (body.length > 65_536) throw new IOException("OSRM response too large");
                JsonNode node = json.readTree(body);
                if (node == null || !"Ok".equals(node.path("code").asText())) throw new IOException("OSRM no result");
                return node;
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String point(double lat, double lng) {
        if (!GeoMath.isUsableCoordinate(lat, lng)) throw new IllegalArgumentException("Invalid OSRM coordinate");
        return String.format(Locale.ROOT, "%.6f,%.6f", lng, lat); // OSRM expects longitude first
    }

    private static double nonnegative(JsonNode n) throws IOException {
        if (!n.isNumber() || !Double.isFinite(n.asDouble()) || n.asDouble() < 0) {
            throw new IOException("Invalid OSRM numeric field");
        }
        return n.asDouble();
    }
}
