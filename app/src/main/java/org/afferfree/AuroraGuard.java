package org.afferfree;

import org.afferfree.protocol.AuroraStream;

import static org.afferfree.protocol.AuroraStream.validEnvelope;
import static org.afferfree.protocol.AuroraStream.word;

/**
 * One local stock or USB session. No Binder client, workout feed or saved
 * sample can supply a permit. All times are local elapsed milliseconds.
 */
final class AuroraGuard implements ControllerCallback.Interlocks {
    static final int VERSION = 3000001;
    private static final int INTERVAL_LIMIT = 500;
    private static final int CLOCK_LIMIT = 1500;
    private static final int CONFIRM_LIMIT = 5000;

    enum Step {
        SLOWER(-1, true), FASTER(1, true), LOWER(-5, false), HIGHER(5, false);

        final int delta;
        final boolean speed;
        Step(int delta, boolean speed) { this.delta = delta; this.speed = speed; }
    }

    // Keep no raw bytes, timestamps from other providers, or device identifiers.
    record Position(int speed, int grade, int minSpeed, int maxSpeed, int minGrade, int maxGrade) {
        int target(Step step) { return (step.speed ? speed : grade) + step.delta; }

        boolean allows(Step step) {
            int next = target(step);
            return step.speed ? next > 0 && next >= minSpeed && next <= maxSpeed
                    : next >= minGrade && next <= maxGrade;
        }
    }

    record Offer(Position position, long opened) {}
    interface Sender { boolean send(Step step, int target); }

    private final AuroraReader.Clock clock;
    private final Sender sender;
    private boolean identified, unlocked, closed;
    private Position position;
    private long received = -1, advanced = -1, controllerTime = -1, stableSince;
    private Offer latestOffer;
    private int counter = -1;
    private long sent = -1;
    private int expectedSpeed, expectedGrade, priorSpeed, priorGrade;

    AuroraGuard(AuroraReader.Clock clock, Sender sender) {
        this.clock = clock;
        this.sender = sender;
    }

    // Require the physical status and the corresponding typed callback to agree.
    // In particular a zero/default lock field alone never grants motion.
    private static boolean matchingStatus(ControllerCallback.Aurora f, byte[] p) {
        return f.version() == VERSION && f.fields() == 76 && f.unit() == 0 && f.packetTime() > 0
                && validEnvelope(p) && word(p, 2) == 107 && word(p, 4) == 86
                && f.packetTime() == (word(p, 223) * 65536L + word(p, 225));
    }

    synchronized boolean supported() { return identified && !closed; }

    private static boolean safe(ControllerCallback.Aurora f, byte[] p, int key, int locked,
                                int present, int detection, int stop, int manual, int warning) {
        if ((p[1] != 5 && p[1] != 6) || locked != 0 || p[214] != 1 || p[216] != 0
                || (key != 1 && key != 255) || (p[57] & 255) != key
                || stop != 0 || p[58] != 0 || manual != 0 || p[59] != 0
                || present != 1 || detection != 1 || p[61] != (byte) 255 || word(p, 164) == 0
                || warning != 0 || p[62] != 0 || word(p, 156) != 0 || word(p, 158) != 0
                || word(p, 162) != 0 || word(p, 192) == 0) return false;
        return f.maxSpeed() > 0 && f.maxSpeed() <= 125 && f.maxSpeed() == word(p, 178)
                && f.maxGrade() > 0 && f.maxGrade() <= 150 && f.maxGrade() == word(p, 200)
                && f.speed() > 0 && f.speed() >= word(p, 180) && f.speed() <= f.maxSpeed()
                && f.grade() >= word(p, 202) && f.grade() <= f.maxGrade()
                && f.targetSpeed() == word(p, 172) && f.speed() == word(p, 174)
                && f.targetGrade() == word(p, 194) && f.grade() == word(p, 196)
                && word(p, 182) == 1 && word(p, 204) == 5;
    }

    private void invalidate() {
        latestOffer = null;
        position = null;
    }

    @Override public synchronized void lock(boolean locked) {
        invalidate();
        received = advanced = controllerTime = -1;
        if (sent >= 0) close();
        unlocked = !closed && !locked;
    }

    @Override public synchronized void close() {
        closed = true;
        unlocked = false;
        sent = -1;
        invalidate();
    }

    @Override public synchronized void status(ControllerCallback.Aurora f, byte[] packet, int key, int locked,
                                              int present, int detection, int stop, int manual, int warning) {
        if (closed) return;
        if (!matchingStatus(f, packet)) {
            close();
            return;
        }
        identified = true;
        if (!unlocked) return;
        long now = clock.elapsedMs();
        if (!safe(f, packet, key, locked, present, detection, stop, manual, warning)) {
            // The service may report unlock while the belt is still stationary.
            // Once running, any loss of safety evidence requires a new unlock event.
            if (received >= 0 || locked != 0 || packet[214] != 1) lock(true);
            return;
        }
        track(now, f.packetTime(), word(packet, 241), f.speed(), f.grade(), f.targetSpeed(), f.targetGrade(),
                word(packet, 180), f.maxSpeed(), word(packet, 202), f.maxGrade());
    }

    // Only the direct owner's PIN session supplies these readings, after hardware readback.
    synchronized void trackUsb(AuroraStream.Reading r) {
        if (closed || !unlocked || !AuroraConsole.running(r)) {
            close();
            return;
        }
        track(r.receivedMs(), r.controllerTime(), r.status().counter(), r.speed(), r.grade(),
                r.targetSpeed(), r.targetGrade(), r.controls().minSpeed(), r.maxSpeed(),
                r.controls().minGrade(), r.maxGrade());
    }

    private void track(long now, long time, int count, int speed, int grade, int targetSpeed, int targetGrade,
                       int minSpeed, int maxSpeed, int minGrade, int maxGrade) {
        if (received >= 0 && (now <= received || now - received >= INTERVAL_LIMIT
                || (advanced >= 0 && now - advanced >= CLOCK_LIMIT)
                || ((count - counter) & 65535) != 1 || time < controllerTime
                || time > controllerTime + 1)) {
            close();
            return;
        }
        if (controllerTime >= 0 && time > controllerTime) advanced = now;
        counter = count;
        received = now;
        controllerTime = time;
        if (sent >= 0) {
            if (now - sent >= 3000) {
                close();
                return;
            }
            if (targetSpeed != expectedSpeed || targetGrade != expectedGrade) {
                if (targetSpeed != priorSpeed || targetGrade != priorGrade) close();
                return;
            }
            sent = -1;
        }
        // No step in a ramp, during a rider change, or before the previous target has settled.
        if (speed != targetSpeed || grade != targetGrade) {
            invalidate();
            return;
        }
        if (position == null || position.speed != speed || position.grade != grade
                || position.minSpeed != minSpeed || position.maxSpeed != maxSpeed
                || position.minGrade != minGrade || position.maxGrade != maxGrade) {
            latestOffer = null;
            position = new Position(speed, grade, minSpeed, maxSpeed, minGrade, maxGrade);
            stableSince = now;
        }
    }

    synchronized boolean failed() { return closed; }
    synchronized boolean pending() { return sent >= 0; }
    synchronized void cancelOffer() { latestOffer = null; }

    private boolean ready(long now) {
        return !closed && unlocked && sent < 0 && position != null && now - stableSince >= 600
                && now >= received && now - received < INTERVAL_LIMIT
                && advanced >= 0 && now >= advanced && now - advanced < CLOCK_LIMIT;
    }

    // A display refresh never replaces the one offer a person is currently confirming.
    synchronized Position available() {
        return ready(clock.elapsedMs()) ? position : null;
    }

    synchronized Offer offer() {
        long now = clock.elapsedMs();
        latestOffer = ready(now) ? new Offer(position, now) : null;
        return latestOffer;
    }

    synchronized boolean canApply(Offer offer, Step step, long now) {
        return offer != null && step != null && ready(now) && offer == latestOffer
                && position.equals(offer.position) && now >= offer.opened && now - offer.opened < CONFIRM_LIMIT
                && position.allows(step);
    }

    synchronized boolean apply(Offer offer, Step step) {
        long now = clock.elapsedMs();
        if (!canApply(offer, step, now)) return false;
        int target = position.target(step);
        priorSpeed = position.speed();
        priorGrade = position.grade();
        expectedSpeed = step.speed ? target : priorSpeed;
        expectedGrade = step.speed ? priorGrade : target;
        sent = now;
        invalidate();
        // Never queue, repeat, infer success from dispatch, or carry a request across a rebind.
        if (sender.send(step, target)) return true;
        close();
        return false;
    }
}
