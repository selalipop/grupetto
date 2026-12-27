package org.afferfree.protocol;

import java.io.IOException;

/**
 * Receive-only Aurora runtime stream. USB transfers can start anywhere in a frame.
 * Retain just one partial packet and never include its identifiers in a reading or error.
 */
public final class AuroraStream {
    public static final int SIZE = 256;
    public static final long MAX_GAP_MS = 750;
    private final byte[] packet = new byte[SIZE];
    private int used, discarded;
    private final Progress progress = new Progress();
    private boolean synced;

    public record Status(int smartCard, int motorBoard, int state, int counter, int rpm,
                         int key, int stop, int present, int watchdog, int warning, int faults) {
        public boolean valid() {
            return smartCard >= 70 && smartCard < 65535 && motorBoard > 0 && motorBoard < 65535
                    && state >= 1 && state <= 13 && counter >= 0 && counter <= 65535
                    && rpm >= 0 && rpm < 65535 && octet(key) && octet(stop)
                    && octet(present) && octet(watchdog) && octet(warning)
                    && faults >= 0 && faults <= 65535;
        }

        private static boolean octet(int value) { return value >= 0 && value <= 255; }
    }

    // These controls belong to the live USB owner. They are never reconstructed from a client bundle.
    public record Controls(int minSpeed, int speedStep, int minGrade, int gradeStep,
                           int personTimeout, int countdown, int countdownLimit, int manual, int watchdogDisabled,
                           int speedKnob, int gradeKnob, int switches) {}

    public record Reading(Status status, long controllerTime, long receivedMs,
                          int maxSpeed, int maxGrade, int speed, int grade, int targetSpeed, int targetGrade,
                          Controls controls) {
        public Reading(Status status, long controllerTime, long receivedMs,
                       int maxSpeed, int maxGrade, int speed, int grade, int targetSpeed, int targetGrade) {
            this(status, controllerTime, receivedMs, maxSpeed, maxGrade, speed, grade, targetSpeed, targetGrade, null);
        }
    }

    public static int word(byte[] p, int i) {
        return (p[i] & 255) << 8 | (p[i + 1] & 255);
    }

    public static boolean validEnvelope(byte[] p) {
        if (p == null || p.length != SIZE || p[0] != (byte) 0xaa
                || word(p, 251) != 0xdead || word(p, 253) != 0xbeef) return false;
        byte sum = 0;
        for (int i = 0; i < 255; i++) sum += p[i];
        return sum == p[255];
    }

    private static Reading decode(byte[] p, long now) throws IOException {
        Status status = new Status(word(p, 2), word(p, 4), p[1] & 255, word(p, 241), word(p, 192),
                p[57] & 255, p[58] & 255, p[61] & 255, p[214] & 255, p[62] & 255,
                word(p, 156) | word(p, 158));
        long time = (word(p, 223) * 65536L) + word(p, 225);
        int speed = word(p, 174), targetSpeed = word(p, 172), maxSpeed = word(p, 178);
        int grade = word(p, 196), targetGrade = word(p, 194), maxGrade = word(p, 200);
        if (!status.valid() || maxSpeed <= 0 || maxSpeed > 125 || maxGrade <= 0 || maxGrade > 150
                || speed > maxSpeed || targetSpeed > maxSpeed || grade > maxGrade || targetGrade > maxGrade
                || word(p, 180) > maxSpeed || word(p, 202) > maxGrade) {
            throw new IOException("Unrecognized Tread+ USB status or limits");
        }
        Controls controls = new Controls(word(p, 180), word(p, 182), word(p, 202), word(p, 204),
                word(p, 164), word(p, 162), word(p, 160), p[59] & 255, p[216] & 255, word(p, 176), word(p, 198),
                (word(p, 219) << 16) | word(p, 221));
        return new Reading(status, time, now, maxSpeed, maxGrade, speed, grade, targetSpeed, targetGrade, controls);
    }

    /** A controller second may span several packets. Neither the clock nor the counter alone proves freshness. */
    public static final class Progress {
        private Status previous;
        private long received, time, advanced;
        private boolean live;

        public boolean accept(Status status, long controllerTime, long now) throws IOException {
            if (previous == null) {
                advanced = now;
            } else {
                if (status.smartCard != previous.smartCard || status.motorBoard != previous.motorBoard
                        || ((status.counter - previous.counter) & 65535) != 1
                        || now - received < 50 || now - received >= MAX_GAP_MS
                        || now - advanced >= 1500 || controllerTime < time || controllerTime > time + 1) {
                    throw new IOException("Tread+ USB sequence or clock interrupted");
                }
                if (controllerTime > time) {
                    live = true;
                    advanced = now;
                }
            }
            previous = status;
            received = now;
            time = controllerTime;
            return live;
        }
    }

    /** Accept at most one endpoint packet. Discard a partial first frame only during acquisition. */
    public Reading accept(byte[] bytes, int count, long now) throws IOException {
        if (count <= 0 || count > bytes.length || count > SIZE) throw new IOException("Invalid USB transfer");
        Reading result = null;
        for (int i = 0; i < count; i++) {
            if (used == 0 && bytes[i] != (byte) 0xaa) {
                skipped(1);
                continue;
            }
            packet[used++] = bytes[i];
            if (used != SIZE) continue;
            if (!validEnvelope(packet)) {
                int skip = 1;
                while (skip < SIZE && packet[skip] != (byte) 0xaa) skip++;
                skipped(skip);
                used -= skip;
                System.arraycopy(packet, skip, packet, 0, used);
                continue;
            }
            used = 0;
            synced = true;
            Reading reading = decode(packet, now);
            if (progress.accept(reading.status, reading.controllerTime, now)) result = reading;
        }
        return result;
    }

    private void skipped(int count) throws IOException {
        discarded += count;
        if (synced || discarded >= 3 * SIZE) throw new IOException("Invalid Tread+ USB framing or checksum");
    }
}
