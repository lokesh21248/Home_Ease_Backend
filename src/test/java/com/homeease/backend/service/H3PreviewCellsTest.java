package com.homeease.backend.service;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class H3PreviewCellsTest {
    @Test void actualNativeH3IndexIsDeterministicAndSeparatesNeighbourhoods() {
        H3PreviewCells cells = H3PreviewCells.tryCreate();
        assertNotNull(cells, "H3 JNI must load on the CI runtime");
        var a = cells.cell(17.4486, 78.3908);
        assertTrue(a.isPresent());
        assertEquals(a, cells.cell(17.4486, 78.3908));
        assertNotEquals(a, cells.cell(17.4586, 78.3908));
        assertTrue(cells.cell(Double.NaN, 78.3908).isEmpty());
        assertTrue(cells.cell(17.4486, 181).isEmpty());
    }

    @Test void h3CacheKeepsTtlAndServiceRadiusIsolation() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        UUID service = UUID.randomUUID();
        NearbyWorkersCache<String> cache = new NearbyWorkersCache<>(10, 4, 100, clock::get, true);
        java.util.function.Supplier<List<String>> load = () -> List.of("v" + calls.incrementAndGet());
        assertEquals(List.of("v1"), cache.get(service, null, 17.4486, 78.3908, 5000, load));
        assertEquals(List.of("v1"), cache.get(service, null, 17.4486, 78.3908, 5000, load));
        assertEquals(List.of("v2"), cache.get(service, null, 17.4486, 78.3908, 6000, load));
        assertEquals(List.of("v3"), cache.get(UUID.randomUUID(), null, 17.4486, 78.3908, 5000, load));
        assertEquals(List.of("v4"), cache.get(service, null, 17.4586, 78.3908, 5000, load));
        clock.set(10_001);
        assertEquals(List.of("v5"), cache.get(service, null, 17.4486, 78.3908, 5000, load));
    }
}
