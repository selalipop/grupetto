package org.afferfree;

import android.os.SystemClock;

import org.afferfree.protocol.BikeSession;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.Titan;
import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** Replay transfers below the real CDC setup, USB read loop and Titan frame parser. */
public class UsbPortTest {
    private static final UsbPort.Layout TITAN = new UsbPort.Layout(0, 1, 0x81, 0x01, 64);
    private final FakeIo io = new FakeIo();

    private static class FakeIo implements UsbPort.Io {
        final List<Integer> claimed = new ArrayList<>(), released = new ArrayList<>();
        final List<Integer> controls = new ArrayList<>(), timeouts = new ArrayList<>();
        final List<byte[]> writes = new ArrayList<>();
        final ArrayDeque<byte[]> packets = new ArrayDeque<>();
        int busy = -1, codingResult = 7, stateResult, shortWrite = -1, closes;
        boolean ftdi, emptyAtDeadline, aurora;
        int divisor;

        void enqueue(byte[] frame) {
            for (int i = 0; i < frame.length; i += 64) {
                packets.add(Arrays.copyOfRange(frame, i, Math.min(i + 64, frame.length)));
            }
        }

        @Override public boolean claim(int id, boolean force) {
            assertEquals(!aurora, force);
            claimed.add(id);
            return id != busy;
        }

        @Override public int control(int type, int request, int value, int index, byte[] bytes, int timeoutMs) {
            controls.add(request);
            assertTrue(timeoutMs > 0);
            assertEquals(0, index);
            if (ftdi) {
                assertEquals(0x40, type);
                if (request == 3) divisor = value;
                return 0;
            }
            assertEquals(0x21, type);
            if (request == 0x20) {
                assertEquals(0, value);
                assertArrayEquals(new byte[]{0, (byte) 0xc2, 1, 0, 0, 0, 8}, bytes);
                return codingResult;
            }
            assertEquals(0x22, request);
            assertEquals(3, value);
            assertNull(bytes);
            return stateResult;
        }

        @Override public int bulk(int address, byte[] bytes, int length, int timeoutMs) {
            assertTrue(timeoutMs > 0);
            if (address == 1) {
                writes.add(Arrays.copyOf(bytes, length));
                return shortWrite < 0 ? length : shortWrite;
            }
            assertEquals(0x81, address);
            assertEquals(64, length);
            timeouts.add(timeoutMs);
            if (emptyAtDeadline) {
                emptyAtDeadline = false;
                SystemClock.sleep(timeoutMs);
                return 0;
            }
            if (packets.isEmpty()) return -1;
            byte[] next = packets.remove();
            System.arraycopy(next, 0, bytes, 0, next.length);
            return next.length;
        }

        @Override public void release(int id) { released.add(id); }
        @Override public void close() { closes++; }
    }

    private UsbPort aurora() throws IOException {
        io.aurora = io.ftdi = true;
        return new UsbPort(Machine.AURORA, new UsbPort.Layout(-1, 0, 0x81, 1, 64), io);
    }

    @Test public void auroraBridgeIsSpecificAndDoesNotReclassifyBikeAdapters() {
        assertTrue(AuroraUsb.g700("G700", "board"));
        assertTrue(AuroraUsb.g700("unknown", "g700"));
        assertFalse(AuroraUsb.g700("development-g700", null));
        assertTrue(AuroraUsb.bridge(0x0403, 0x6015));
        assertFalse(AuroraUsb.bridge(0x0403, 0x6001));
        assertFalse(AuroraUsb.bridge(0x317e, 0xa00c));
        assertFalse(AuroraUsb.bridge(0x0e8d, 0x7961));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
    }

    @Test public void deniedAuroraUsbPermissionRetriesOnceOnTheNextForegroundVisit() {
        AuroraUsb.Ownership owner = new AuroraUsb.Ownership();
        assertFalse(owner.prompt(false, 8));
        owner.opened();
        assertTrue(owner.prompt(true, 8));
        assertTrue(owner.permissionMissing());
        for (int i = 0; i < 10; i++) assertFalse(owner.prompt(true, 8));
        assertFalse(owner.prompt(false, 8));
        owner.opened();
        assertFalse(owner.permissionMissing());
        assertTrue(owner.prompt(true, 8));
        assertFalse(owner.prompt(true, 8));
        owner.granted();
        assertFalse(owner.permissionMissing());
        assertFalse(owner.prompt(true, 8));
        assertTrue(owner.prompt(true, 9));
        owner.live();
        owner.opened();
        assertTrue(owner.active);
        assertFalse(owner.prompt(false, 9));
        assertFalse(org.afferfree.protocol.AuroraHandoff.first(true, true, owner.active, 2, 1));
    }

    @Test public void auroraOnlyRequestsStockReleaseOnLaunchOrRecoveryAndBoundsRetries() {
        AuroraUsb.Ownership owner = new AuroraUsb.Ownership();
        assertFalse(owner.request(false, 3006002, 0));
        for (int version : new int[]{0, 3000001, 3004001, 3006003}) {
            assertFalse(owner.request(true, version, 0));
        }
        assertTrue(owner.request(true, 3006002, 100));
        assertFalse(owner.request(true, 3006002, 100000)); // No service stop loop while USB remains busy.
        owner.live();
        assertFalse(owner.request(false, 3006002, 200));
        assertTrue(owner.request(false, 3006002, 30100));
        assertFalse(org.afferfree.protocol.AuroraHandoff.first(true, true, owner.active, 2, 1));
        owner.live();
        assertTrue(owner.request(false, 3006002, 60100));
        assertFalse(org.afferfree.protocol.AuroraHandoff.first(true, false, owner.active, 2, 1));
    }

    @Test public void auroraUsesNonForcedFtdiClaimAndOnlyOneFixedStartupStop() throws Exception {
        try (UsbPort port = aurora()) {
            assertEquals(Arrays.asList(0), io.claimed);
            assertEquals(Arrays.asList(2, 3, 4), io.controls);
            assertEquals(0xc034, io.divisor);
            io.packets.add(new byte[]{1, 0});
            io.packets.add(new byte[]{1, 0, (byte) 0xaa, 7, 6});
            byte[] buffer = new byte[64];
            assertEquals(3, port.read(buffer, 100));
            assertArrayEquals(new byte[]{(byte) 0xaa, 7, 6}, Arrays.copyOf(buffer, 3));
            assertThrows(IOException.class, () -> port.write(new byte[]{0}));
            assertTrue(io.writes.isEmpty());
            port.stopAuroraOnce();
            assertThrows(IOException.class, port::stopAuroraOnce);
            assertEquals(1, io.writes.size());
            assertArrayEquals(new byte[]{(byte) 0xaa, 0, (byte) 0xac, 0, 2, 0, 0}, io.writes.get(0));
            io.packets.add(new byte[]{1, 8, 0});
            assertThrows(IOException.class, () -> port.read(buffer, 100));
        }
        assertEquals(Arrays.asList(0), io.released);
        assertEquals(1, io.closes);
    }

    @Test public void consoleWritesAreTypedBoundedAndNeverRetried() throws Exception {
        UsbPort port = aurora();
        AuroraConsole.Command lock = new AuroraConsole.Command(AuroraConsole.Kind.LOCK, 255);
        try (port) {
            port.applyAurora(lock);
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.UNLOCK, 1));
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.KEEP_ALIVE, 1));
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.SPEED, 31));
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.GRADE, 25));
            assertArrayEquals(new byte[]{-86, 0, -42, 0, 1, -1}, io.writes.get(0));
            assertArrayEquals(new byte[]{-86, 0, -42, 0, 1, 1}, io.writes.get(1));
            assertArrayEquals(io.writes.get(1), io.writes.get(2));
            assertArrayEquals(new byte[]{-86, 0, -84, 0, 2, 0, 31}, io.writes.get(3));
            assertArrayEquals(new byte[]{-86, 0, -62, 0, 2, 0, 25}, io.writes.get(4));
            for (AuroraConsole.Kind kind : AuroraConsole.Kind.values()) {
                assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(kind, -1)));
                assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(kind, 256)));
            }
            assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.SPEED, 0)));
            assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.SPEED, 126)));
            assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.GRADE, 151)));
            assertThrows(IOException.class, () -> port.write(io.writes.get(1)));
            io.shortWrite = 2;
            assertThrows(IOException.class, () -> port.applyAurora(lock));
        }
        assertThrows(IOException.class, () -> port.applyAurora(lock));
        assertEquals(6, io.writes.size());
    }

    @Test public void busyBridgeAndShortStartupWriteCannotQueueOrForceAnything() throws Exception {
        io.busy = 0;
        assertThrows(UsbPort.Busy.class, this::aurora);
        assertTrue(io.controls.isEmpty());
        assertTrue(io.writes.isEmpty());
        assertTrue(io.released.isEmpty());
        assertEquals(1, io.closes);
        io.busy = -1;
        io.shortWrite = 3;
        try (UsbPort port = aurora()) {
            assertThrows(IOException.class, port::stopAuroraOnce);
            assertThrows(IOException.class, port::stopAuroraOnce);
            assertEquals(1, io.writes.size());
        }
    }

    private UsbPort open() throws IOException {
        Machine machine = Machine.usb(0x317e, 0xa005);
        assertEquals(Machine.PLUS, machine);
        return new UsbPort(machine, TITAN, io);
    }

    private static byte[] identity() {
        return ByteBuffer.allocate(256).putInt(0xdeadfeed).putInt(0xdeadbeef)
                .put("private-serial".getBytes(StandardCharsets.US_ASCII)).array();
    }

    @Test public void titanCdcHandlesEmptyPacketsAndFragmentedReplies() throws Exception {
        byte[] status = ByteBuffer.allocate(256).putInt(0xdeadbeef)
                .putInt(32, 88).putInt(68, 23971).putInt(252, 0xccddeeff).array();
        io.enqueue(identity());
        io.packets.add(new byte[0]); // ZLP after the full-size identification reply
        io.enqueue(status);
        io.enqueue(status);
        try (BikeSession session = new BikeSession(open())) {
            assertEquals(Arrays.asList(0, 1), io.claimed);
            assertEquals(Arrays.asList(0x20, 0x22), io.controls);
            assertEquals("private-serial", session.connect().serial);
            assertEquals(88, session.poll().rpm);
            assertEquals(23971, session.poll().powerRaw);
            assertTrue(io.timeouts.get(0) > Titan.TIMEOUT_MS);
            assertTrue(io.timeouts.get(4) <= Titan.TIMEOUT_MS);
            assertTrue(io.timeouts.get(5) <= io.timeouts.get(4));
            assertArrayEquals(Titan.identify(), io.writes.get(0));
            assertArrayEquals(Titan.poll(), io.writes.get(1));
            assertEquals(3, io.writes.size());
        }
        assertEquals(Arrays.asList(1, 0), io.released);
        assertEquals(1, io.closes);
    }

    @Test public void failedClaimReleasesOnlyClaimedInterfacesAndNeverWrites() {
        io.busy = 0;
        assertThrows(IOException.class, this::open);
        assertTrue(io.released.isEmpty());
        io.busy = 1;
        assertThrows(IOException.class, this::open);
        assertEquals(Arrays.asList(0), io.released);
        assertEquals(2, io.closes);
        assertTrue(io.controls.isEmpty());
        assertTrue(io.writes.isEmpty());
    }

    @Test public void shortLineCodingAndFailedDtrCloseTheController() {
        io.codingResult = 6;
        assertThrows(IOException.class, this::open);
        assertEquals(Arrays.asList(0x20), io.controls);
        io.codingResult = 7;
        io.stateResult = -1;
        assertThrows(IOException.class, this::open);
        assertEquals(2, io.closes);
        assertTrue(io.writes.isEmpty());
    }

    @Test public void partialFrameThenNegativeReadProducesNoSample() throws Exception {
        io.enqueue(new byte[128]);
        try (BikeSession session = new BikeSession(open())) {
            assertThrows(IOException.class, session::connect);
            assertThrows(IOException.class, session::poll);
            assertNull(session.snapshot());
            assertEquals(1, io.writes.size());
        }
    }

    @Test public void emptyPacketsCannotExtendTheDeadline() throws Exception {
        try (UsbPort port = open()) {
            byte[] buffer = new byte[256];
            assertEquals(0, port.read(buffer, 0));
            assertTrue(io.timeouts.isEmpty());
            for (int i = 0; i < 40; i++) io.packets.add(new byte[0]);
            io.packets.add(new byte[]{11});
            assertEquals(1, port.read(buffer, 500));
            assertEquals(11, buffer[0]);
            io.emptyAtDeadline = true;
            assertEquals(0, port.read(buffer, 10));
            assertEquals(42, io.timeouts.size());
        }
    }

    @Test public void alternatePlatformRejectedWithoutTryingStatus() throws Exception {
        io.enqueue(ByteBuffer.wrap(identity()).putInt(50, 0xf1fff0f3).array());
        try (BikeSession session = new BikeSession(open())) {
            assertThrows(IOException.class, session::connect);
            assertThrows(IOException.class, session::poll);
            assertEquals(1, io.writes.size());
        }
    }

    @Test public void invalidStatusCannotBecomeTelemetry() throws Exception {
        io.enqueue(identity());
        io.enqueue(ByteBuffer.allocate(256).putInt(0xdeadbeef).array());
        try (BikeSession session = new BikeSession(open())) {
            session.connect();
            assertThrows(IOException.class, session::poll);
            assertNull(session.snapshot());
        }
    }

    @Test public void shortWriteFailsOnceWithoutReadingOrRetrying() throws Exception {
        io.shortWrite = 2;
        try (BikeSession session = new BikeSession(open())) {
            assertThrows(IOException.class, session::connect);
            assertEquals(1, io.writes.size());
            assertTrue(io.timeouts.isEmpty());
        }
    }

    @Test public void ftdiStillStripsEachModemHeaderAndSkipsStatusOnlyPackets() throws Exception {
        assertEquals(Machine.TREAD, Machine.usb(Prism.VENDOR, Prism.PRODUCT));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6001));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
        io.ftdi = true;
        try (UsbPort port = new UsbPort(Machine.BIKE, new UsbPort.Layout(-1, 0, 0x81, 1, 64), io)) {
            assertEquals(Arrays.asList(0), io.claimed);
            assertEquals(Arrays.asList(0, 2, 3, 4, 9), io.controls);
            io.packets.add(new byte[]{1, 0});
            io.packets.add(new byte[]{1, 0, 11, 22});
            byte[] result = new byte[256];
            assertEquals(2, port.read(result, 100));
            assertArrayEquals(new byte[]{11, 22}, Arrays.copyOf(result, 2));
        }
    }
}
