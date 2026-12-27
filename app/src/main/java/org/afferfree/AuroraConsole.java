package org.afferfree;

import org.afferfree.AuroraGuard.Offer;
import org.afferfree.AuroraGuard.Step;
import org.afferfree.protocol.AuroraStream.Controls;
import org.afferfree.protocol.AuroraStream.Reading;
import org.afferfree.protocol.AuroraStream.Status;

/**
 * One USB controller and one authenticated local session. The UI can express one intent.
 * Only a subsequent live packet on the USB worker can produce an immediate transfer.
 * Nothing here accepts client, stock or workout data.
 */
final class AuroraConsole {
    interface Clock { long now(); }
    enum Kind { LOCK, UNLOCK, KEEP_ALIVE, SPEED, GRADE }
    record Command(Kind kind, int value) {}
    private enum Phase { IDLE, UNLOCKING, OPEN, CLOSING, LOCKING, FAILED }

    private static final long FRESH_MS = 500, IDLE_MS = 45_000, READBACK_MS = 2_000;
    private static final Command LOCK = new Command(Kind.LOCK, 255);
    private static final Command UNLOCK = new Command(Kind.UNLOCK, 1);
    private static final Command KEEP_ALIVE = new Command(Kind.KEEP_ALIVE, 1);
    private final Clock clock;
    private Phase phase = Phase.IDLE;
    private Reading last;
    private boolean ready, visible, closed;
    private long stableAt, sentAt, activeAt, beatAt;
    private Object challenge;
    private long challengeAt, requestedAt;
    private boolean verified, prompted;
    private AuroraGuard steps;
    private Offer offered;
    private Step requested;
    private Command outgoing;

    AuroraConsole(Clock clock) { this.clock = clock; }

    static boolean identified(Reading r) {
        return r != null && r.status().smartCard() == 107 && r.status().motorBoard() == 86
                && r.controls() != null && r.status().valid();
    }

    private static boolean still(Reading r) {
        return r.speed() == 0 && r.targetSpeed() == 0 && r.status().rpm() == 0
                && r.grade() == r.targetGrade() && r.controls().countdown() == 0;
    }

    private static boolean normal(Reading r) {
        if (!identified(r)) return false;
        Status s = r.status();
        Controls c = r.controls();
        return (s.key() == 1 || s.key() == 255) && s.stop() == 0 && c.manual() == 0
                && (s.present() == 0 || s.present() == 255) && s.warning() == 0 && s.faults() == 0
                && (s.watchdog() == 1 || s.watchdog() == 255) && c.watchdogDisabled() == 0
                && c.personTimeout() > 0 && c.personTimeout() <= 16 && c.countdown() <= c.countdownLimit()
                && c.speedStep() == 1 && c.gradeStep() == 5 && r.maxSpeed() > 0 && r.maxSpeed() <= 125
                && c.minSpeed() >= 0 && c.minSpeed() < r.maxSpeed() && r.maxGrade() > 0 && r.maxGrade() <= 150
                && c.minGrade() >= 0 && c.minGrade() < r.maxGrade()
                && r.grade() >= c.minGrade() && r.grade() <= r.maxGrade()
                && r.targetGrade() >= c.minGrade() && r.targetGrade() <= r.maxGrade();
    }

    private static boolean parked(Reading r) {
        return normal(r) && still(r) && (r.status().state() == 3 || r.status().state() == 4);
    }

    static boolean running(Reading r) {
        return normal(r) && (r.status().state() == 5 || r.status().state() == 6)
                && r.controls().countdown() == 0
                && r.status().watchdog() == 1 && r.status().rpm() > 0 && r.status().present() == 255
                && r.speed() > 0 && r.speed() >= r.controls().minSpeed() && r.speed() <= r.maxSpeed()
                && r.targetSpeed() > 0 && r.targetSpeed() >= r.controls().minSpeed() && r.targetSpeed() <= r.maxSpeed();
    }

    private boolean fresh(long now) {
        return !closed && ready && identified(last)
                && now >= last.receivedMs() && now - last.receivedMs() < FRESH_MS;
    }

    synchronized boolean supported() { return visible && fresh(clock.now()); }

    synchronized boolean canEnroll() {
        long now = clock.now();
        return visible && fresh(now) && phase == Phase.IDLE && parked(last) && now - stableAt >= 600;
    }

    synchronized boolean unlocked() {
        return supported() && phase == Phase.OPEN && last.status().watchdog() == 1;
    }

    // A cancelled keypad stays dismissed for this foreground lock cycle. Manual entry remains available.
    synchronized boolean takePrompt() {
        if (prompted || verified || !canEnroll()) return false;
        prompted = true;
        return true;
    }

    synchronized AuroraAdjustments.Controls controls() {
        if (!supported()) return null;
        if (canEnroll() && !verified) return AuroraAdjustments.Controls.PIN;
        return AuroraAdjustments.Controls.forPosition(unlocked() && steps != null && requested == null
                && clock.now() - stableAt >= 600 ? steps.available() : null);
    }

    // The ticket is tied to this uninterrupted stationary state and expires while the PIN UI is open.
    synchronized Object challenge() {
        if (!canEnroll() || verified) return null;
        challengeAt = clock.now();
        return challenge = new Object();
    }

    synchronized boolean authorize(Object ticket) {
        long now = clock.now();
        if (ticket == null || ticket != challenge || !canEnroll() || now - challengeAt >= 30_000) return false;
        challenge = null;
        requestedAt = now;
        verified = true;
        return true;
    }

    synchronized Offer offer() {
        return unlocked() && steps != null && requested == null && clock.now() - stableAt >= 600
                ? (offered = steps.offer()) : null;
    }

    synchronized boolean request(Offer offer, Step step) {
        long now = clock.now();
        if (!unlocked() || steps == null || offer != offered || requested != null
                || !steps.canApply(offer, step, now)) return false;
        requestedAt = now;
        requested = step;
        return true;
    }

    synchronized boolean lock() {
        if (!supported() || !still(last) || (phase != Phase.IDLE && phase != Phase.OPEN)) return false;
        secure();
        if (last.status().watchdog() == 1) phase = Phase.CLOSING;
        return true;
    }

    private void cancel() {
        verified = false;
        challenge = null;
        offered = null;
        requested = null;
        if (steps != null) steps.cancelOffer();
    }

    private void secure() {
        cancel();
        if (steps != null) steps.close();
        steps = null;
        if (phase == Phase.OPEN || phase == Phase.UNLOCKING) phase = Phase.CLOSING;
    }

    synchronized void foreground(boolean shown) {
        visible = shown;
        if (!shown) {
            prompted = false;
            cancel();
            if (last != null && (phase == Phase.UNLOCKING || still(last))) secure();
        }
    }

    synchronized void close() {
        closed = true;
        secure();
        last = null;
    }

    private static boolean changed(Reading previous, Reading current) {
        return previous == null || !previous.controls().equals(current.controls())
                || previous.status().key() != current.status().key()
                || previous.status().state() != current.status().state()
                || previous.status().watchdog() != current.status().watchdog()
                || previous.maxSpeed() != current.maxSpeed() || previous.maxGrade() != current.maxGrade()
                || previous.targetSpeed() != current.targetSpeed() || previous.targetGrade() != current.targetGrade()
                || previous.speed() != current.speed() || previous.grade() != current.grade();
    }

    private void opened(long now) {
        phase = Phase.OPEN;
        prompted = false;
        beatAt = activeAt = now;
    }

    // Called only from the advancing stream. Ignore an isolated good packet after a pause.
    synchronized Command status(Reading r, boolean handoffReady) {
        long now = clock.now();
        Reading prior = last;
        last = r;
        ready = handoffReady;
        if (!fresh(now)) {
            secure();
            return null;
        }
        if (prior != null && (r.receivedMs() <= prior.receivedMs()
                || r.receivedMs() - prior.receivedMs() >= FRESH_MS
                || ((r.status().counter() - prior.status().counter()) & 65535) != 1)) {
            secure();
            stableAt = now;
            return null;
        }
        if (changed(prior, r) || normal(prior) != normal(r)) {
            stableAt = now;
            cancel();
        }
        int lock = r.status().watchdog();
        if (phase == Phase.LOCKING) {
            if (lock == 255) phase = Phase.IDLE;
            else if (now - sentAt >= READBACK_MS) phase = Phase.FAILED;
            return null;
        }
        if (phase == Phase.UNLOCKING) {
            if (!visible || !parked(r) || now - sentAt >= READBACK_MS) {
                secure();
            } else if (lock == 1) {
                opened(now);
            } else return null;
        }
        if (phase == Phase.IDLE) {
            if (!parked(r)) cancel();
            if (!verified) return null;
            verified = false;
            if (!visible || now - requestedAt >= FRESH_MS || now - stableAt < 600) return null;
            if (lock == 255) {
                phase = Phase.UNLOCKING;
                sentAt = now;
                return UNLOCK;
            }
            // Hardware can already be open. A PIN is still required to acquire control.
            opened(now);
        }
        if (phase == Phase.OPEN) {
            if (lock != 1 || !normal(r) || (steps != null && r.speed() > 0
                    && (r.status().present() != 255 || r.status().rpm() == 0))) {
                secure();
            } else if (running(r)) {
                activeAt = now;
                if (steps == null) {
                    steps = new AuroraGuard(clock::now, (step, target) -> {
                        outgoing = new Command(step.speed ? Kind.SPEED : Kind.GRADE, target);
                        return true;
                    });
                    steps.lock(false);
                }
                steps.trackUsb(r);
                if (steps.failed()) {
                    secure();
                } else if (requested != null) {
                    Step step = requested;
                    Offer offer = offered;
                    requested = null;
                    offered = null;
                    if (visible && now - requestedAt < FRESH_MS && steps.apply(offer, step)) {
                        Command command = outgoing;
                        outgoing = null;
                        return command;
                    }
                }
            } else if (parked(r)) {
                // A stopped belt ends the previous run. A new PIN is required after inactivity.
                if (steps != null) {
                    steps.close();
                    steps = null;
                    cancel();
                }
                if (!visible || now - activeAt >= IDLE_MS) secure();
            } else {
                // During a physical countdown or ramp, discard the offer and require a new
                // steady run. Neither PIN entry nor any speed or incline step is allowed here.
                cancel();
                if (steps != null) {
                    if (steps.pending()) secure();
                    else { steps.close(); steps = null; }
                }
                if (r.status().state() < 3 || r.status().state() > 6 || now - activeAt >= IDLE_MS) secure();
                return null;
            }
        }
        if (phase == Phase.CLOSING) {
            if (lock == 255) phase = Phase.IDLE;
            else if (lock == 1 && still(r) && now - stableAt >= 600 && r.controls().watchdogDisabled() == 0) {
                sentAt = now;
                phase = Phase.LOCKING;
                return LOCK;
            }
            return null;
        }
        // Refresh only an explicitly authenticated, currently unlocked controller. Never clear a
        // reported lock or disable the watchdog as part of maintenance or a reconnect.
        if (phase == Phase.OPEN && now - beatAt >= 500) {
            beatAt = now;
            return KEEP_ALIVE;
        }
        return null;
    }

    synchronized String description() {
        if (!identified(last)) return "Local control unavailable";
        int wd = last.status().watchdog();
        String hardware = wd == 255 ? "Hardware locked" : wd == 1 ? "Hardware unlocked" : "Hardware lock unknown";
        if (!ready) return hardware;
        return switch (phase) {
            case IDLE -> hardware + " · local PIN required";
            case OPEN -> hardware + (steps != null && steps.pending() ? " · checking target" : " · PIN verified");
            case UNLOCKING -> "Waiting for hardware unlock";
            case CLOSING -> hardware + " · waiting to lock";
            case LOCKING -> "Waiting for hardware lock";
            case FAILED -> hardware + " · lock unconfirmed · check the console";
        };
    }
}
