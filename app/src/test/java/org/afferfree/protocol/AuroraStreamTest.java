package org.afferfree.protocol;

import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.*;

public class AuroraStreamTest {
    private static void set(byte[] p, int i, int n) {
        p[i] = (byte) (n >> 8);
        p[i + 1] = (byte) n;
    }

    private static byte[] seal(byte[] p) {
        p[255] = 0;
        for (int i = 0; i < 255; i++) p[255] += p[i];
        return p;
    }

    private static byte[] frame(int sequence, int seconds) {
        byte[] p = new byte[256];
        p[0] = (byte) 0xaa;
        p[1] = 5;
        set(p, 2, 107);
        set(p, 4, 86);
        p[57] = p[61] = (byte) 255;
        set(p, 172, 31);
        set(p, 174, 25);
        set(p, 178, 125);
        set(p, 192, 260);
        set(p, 194, 50);
        set(p, 196, 35);
        set(p, 200, 150);
        p[214] = 1;
        set(p, 223, seconds >>> 16);
        set(p, 225, seconds);
        set(p, 241, sequence);
        set(p, 251, 0xdead);
        set(p, 253, 0xbeef);
        return seal(p);
    }

    private static AuroraStream.Reading feed(AuroraStream stream, int count, int clock, long now) throws IOException {
        return stream.accept(frame(count, clock), 256, now);
    }

    @Test public void alignsAcrossEveryInitialSplitAndStreamsAtFiveHz() throws Exception {
        for (int skip = 1; skip <= 256; skip++) {
            AuroraStream stream = new AuroraStream();
            byte[] data = new byte[768];
            for (int i = 0; i < 3; i++) System.arraycopy(frame(i, 123 + i), 0, data, 256 * i, 256);
            if (skip < 200) data[200] = (byte) 0xaa;
            AuroraStream.Reading reading = null;
            for (int i = skip; i < data.length; i += 62) {
                byte[] chunk = Arrays.copyOfRange(data, i, Math.min(i + 62, data.length));
                reading = stream.accept(chunk, chunk.length, i);
            }
            assertNotNull(reading);
            assertEquals(2, reading.status().counter());
        }
        AuroraStream stream = new AuroraStream();
        for (int i = 0; i < 20_000; i++) {
            AuroraStream.Reading r = feed(stream, 65533 + i, 65535 + i / 5, i * 200L);
            if (i < 5) {
                assertNull(r);
                continue;
            }
            assertEquals(i * 200L, r.receivedMs());
            assertEquals((65533 + i) & 65535, r.status().counter());
            assertEquals(65535 + i / 5, r.controllerTime());
            assertEquals(25, r.speed());
            assertEquals(31, r.targetSpeed());
            assertEquals(35, r.grade());
            assertEquals(50, r.targetGrade());
            assertEquals(260, r.status().rpm());
        }
    }

    @Test public void reportsPhysicalFlagsSeparatelyEvenWhenLockedOrStopped() throws Exception {
        AuroraStream stream = new AuroraStream();
        assertNull(feed(stream, 8, 900, 0));
        byte[] p = frame(9, 901);
        p[1] = 8;
        p[57] = p[61] = 0;
        p[58] = 1;
        p[62] = 9;
        p[214] = (byte) 255;
        set(p, 158, 256);
        set(p, 172, 0);
        set(p, 174, 0);
        set(p, 192, 0);
        AuroraStream.Reading r = stream.accept(seal(p), 256, 200);
        assertEquals(0, r.speed());
        assertEquals(0, r.status().key());
        assertEquals(1, r.status().stop());
        assertEquals(0, r.status().present());
        assertEquals(255, r.status().watchdog());
        assertEquals(9, r.status().warning());
        assertEquals(256, r.status().faults());
    }

    @Test public void rejectsBadChecksumsAndResealedInvalidReadings() throws Exception {
        for (int i = 0; i < 256; i++) {
            byte[] p = frame(2, 11);
            p[i] ^= 1;
            assertFalse(AuroraStream.validEnvelope(p));
        }
        assertFalse(AuroraStream.validEnvelope(new byte[255]));
        assertFalse(AuroraStream.validEnvelope(Arrays.copyOf(frame(3, 9), 257)));
        for (int offset : new int[]{0, 1, 2, 4, 172, 174, 178, 180, 192, 194, 196, 200, 202, 251, 253}) {
            AuroraStream stream = new AuroraStream();
            assertNull(feed(stream, 1, 10, 0));
            byte[] p = frame(2, 11);
            set(p, offset, 65535);
            assertThrows(IOException.class, () -> stream.accept(seal(p), 256, 200));
        }
        AuroraStream stream = new AuroraStream();
        for (int i = 0; i < 2; i++) assertNull(stream.accept(new byte[256], 256, 10));
        assertThrows(IOException.class, () -> stream.accept(new byte[256], 256, 10));
    }

    @Test public void cachedBurstCounterGapClockJumpAndIdentityChangeInvalidateTheSession() throws Exception {
        for (int[] next : new int[][]{{1, 10, 200}, {3, 11, 200}, {2, 9, 200}, {2, 12, 200},
                {2, 11, 12}, {2, 11, 750}, {2, 11, -1}}) {
            AuroraStream stream = new AuroraStream();
            assertNull(feed(stream, 1, 10, 0));
            assertThrows(IOException.class, () -> feed(stream, next[0], next[1], next[2]));
        }
        for (int index : new int[]{2, 4}) {
            AuroraStream stream = new AuroraStream();
            assertNull(feed(stream, 1, 10, 0));
            byte[] p = frame(2, 11);
            p[index + 1]++;
            assertThrows(IOException.class, () -> stream.accept(seal(p), 256, 200));
        }
        AuroraStream stalled = new AuroraStream();
        for (int i = 0; i < 8; i++) assertNull(feed(stalled, i, 50, i * 200));
        assertThrows(IOException.class, () -> feed(stalled, 8, 50, 1600));
        assertNull(feed(new AuroraStream(), 9, 51, 2000));
    }
}
