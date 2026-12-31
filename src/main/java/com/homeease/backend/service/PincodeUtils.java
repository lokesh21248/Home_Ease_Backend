package com.homeease.backend.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Single source of truth for strict 6-digit Indian PIN code validation,
 * working-PIN list normalization, duplicate rejection, and exact matching.
 *
 * <p>Never strips letters out of malformed tokens (e.g. {@code "50AB78"} is rejected)
 * and never falls back to locality names or geographic centroids.
 */
public final class PincodeUtils {

    private static final String SIX_DIGIT_PATTERN = "^[0-9]{6}$";
    private static final String SPLIT_REGEX = "[,;|\\s\\[\\]\"']+";

    private PincodeUtils() {
    }

    /** True iff {@code raw} (trimmed) is exactly 6 ASCII digits. */
    public static boolean isValidPincode(String raw) {
        if (raw == null) {
            return false;
        }
        return raw.trim().matches(SIX_DIGIT_PATTERN);
    }

    /** Returns trimmed 6-digit PIN if valid, or {@code null} otherwise. */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.matches(SIX_DIGIT_PATTERN) ? trimmed : null;
    }

    /**
     * Parses a worker's {@code workingPincodes} column (comma/semicolon/pipe/whitespace
     * separated or JSON string array) into an ordered, deduplicated set of valid 6-digit PINs.
     * Malformed tokens are ignored for read-side matching.
     */
    public static Set<String> parseWorkingPincodes(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String token : raw.split(SPLIT_REGEX)) {
            if (token != null && token.matches(SIX_DIGIT_PATTERN)) {
                result.add(token);
            }
        }
        return result;
    }

    /**
     * Strictly matches a customer's 6-digit PIN against a worker's configured working PINs.
     * Returns {@code false} when either side is missing, invalid, or does not contain an exact match.
     */
    public static boolean matchesWorkingPincode(String workingPincodes, String customerPincode) {
        String cleanPin = normalize(customerPincode);
        if (cleanPin == null || workingPincodes == null || workingPincodes.isBlank()) {
            return false;
        }
        return parseWorkingPincodes(workingPincodes).contains(cleanPin);
    }

    /**
     * Strictly validates a worker-submitted or admin-submitted {@code workingPincodes} value:
     * <ul>
     *   <li>Blank/empty input returns {@code null} (clears working PIN codes).</li>
     *   <li>Every non-empty token must be exactly 6 ASCII digits.</li>
     *   <li>Duplicate PIN codes are rejected with {@link IllegalArgumentException}.</li>
     * </ul>
     *
     * @return normalized list of unique 6-digit PIN codes in original order
     */
    public static List<String> validateWorkingPincodeList(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        List<String> ordered = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String piece : raw.split(SPLIT_REGEX)) {
            if (piece == null || piece.isBlank()) {
                continue;
            }
            if (!piece.matches(SIX_DIGIT_PATTERN)) {
                throw new IllegalArgumentException(
                        "Invalid working PIN code '" + piece + "'. Each PIN code must be exactly 6 digits.");
            }
            if (!seen.add(piece)) {
                throw new IllegalArgumentException(
                        "Duplicate working PIN code '" + piece + "' is not allowed.");
            }
            ordered.add(piece);
        }
        return ordered;
    }

    /** Formats a validated list of working PIN codes for persistence, or {@code null} when empty. */
    public static String formatWorkingPincodes(List<String> pincodes) {
        if (pincodes == null || pincodes.isEmpty()) {
            return null;
        }
        return String.join(", ", pincodes);
    }
}
