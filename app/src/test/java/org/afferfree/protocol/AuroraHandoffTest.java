package org.afferfree.protocol;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import static org.junit.Assert.*;

public class AuroraHandoffTest {
    @Test public void stopIsScopedToOneForegroundHandoffEvenAcrossProcessRecreation() {
        assertTrue(AuroraHandoff.first(true, true, false, 12, -1));
        assertTrue(AuroraHandoff.first(true, true, false, 13, 12));
        assertFalse(AuroraHandoff.first(true, true, false, 12, 12));
        assertFalse(AuroraHandoff.first(true, false, false, 12, -1));
        assertFalse(AuroraHandoff.first(false, true, false, 12, -1));
        assertFalse(AuroraHandoff.first(true, true, true, 12, -1));
        assertFalse(AuroraHandoff.first(true, true, false, -1, 12));
    }

    private static AuroraStream.Reading reading(int sc, int mcb, int speed, int target, int rpm) {
        return new AuroraStream.Reading(new AuroraStream.Status(sc, mcb, 5, 40, rpm, 1, 0, 255, 1, 0, 0),
                11, 1000, 125, 150, speed, 30, target, 30);
    }

    @Test public void onlyInitialHandoffSendsOnceAndRequiresAllThreeZeroReadbacks() throws Exception {
        AtomicInteger stops = new AtomicInteger();
        AuroraHandoff initial = new AuroraHandoff(true);
        initial.status(reading(107, 86, 23, 25, 250), 1000, stops::incrementAndGet);
        assertEquals(1, stops.get());
        assertTrue(initial.outcome().contains("sent"));
        initial.status(reading(107, 86, 23, 0, 250), 1200, stops::incrementAndGet);
        initial.status(reading(107, 86, 0, 0, 2), 1400, stops::incrementAndGet);
        initial.status(reading(107, 86, 0, 1, 0), 1600, stops::incrementAndGet);
        assertTrue(initial.outcome().contains("sent"));
        initial.status(reading(107, 86, 0, 0, 0), 1800, stops::incrementAndGet);
        assertEquals("Startup stop confirmed", initial.outcome());
        for (int i = 0; i < 500; i++) {
            initial.status(reading(107, 86, 45, 45, 500), 2000 + i * 200L, stops::incrementAndGet);
            AuroraHandoff maintenance = new AuroraHandoff(false);
            maintenance.status(reading(107, 86, 45, 45, 500), 1000, stops::incrementAndGet);
        }
        assertEquals(1, stops.get());
    }

    @Test public void noDeferredStopAfterFailureStaleDataOrFirmwareMismatch() throws Exception {
        AtomicInteger stops = new AtomicInteger();
        AuroraStream.Reading live = reading(107, 86, 0, 0, 0);
        for (int[] versions : new int[][]{{107, 64}, {98, 86}, {0, 0}}) {
            AuroraHandoff unknown = new AuroraHandoff(true);
            unknown.status(reading(versions[0], versions[1], 1, 1, 55), 1000, stops::incrementAndGet);
            unknown.status(live, 1000, stops::incrementAndGet);
        }
        for (long time : new long[]{999, 1500}) {
            AuroraHandoff stale = new AuroraHandoff(true);
            assertThrows(IOException.class, () -> stale.status(live, time, stops::incrementAndGet));
            stale.status(live, 1000, stops::incrementAndGet);
        }
        assertEquals(0, stops.get());
        AuroraHandoff failed = new AuroraHandoff(true);
        assertThrows(IOException.class, () -> failed.status(live, 1000, () -> {
            stops.incrementAndGet();
            throw new IOException("short write");
        }));
        failed.status(live, 1200, stops::incrementAndGet);
        assertEquals(1, stops.get());
    }

    @Test public void missingAcknowledgementNeverResendsOrClaimsSuccess() throws Exception {
        AtomicInteger stops = new AtomicInteger();
        for (int target : new int[]{0, 30}) {
            AuroraHandoff owner = new AuroraHandoff(true);
            owner.status(reading(107, 86, 30, 30, 300), 1000, stops::incrementAndGet);
            owner.status(reading(107, 86, 15, target, 200), target == 0 ? 16000 : 2500, stops::incrementAndGet);
            owner.status(reading(107, 86, 0, 0, 0), 16200, stops::incrementAndGet);
            assertTrue(owner.outcome().contains("unconfirmed"));
        }
        assertEquals(2, stops.get());
    }
}
