package org.afferfree;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;

import org.afferfree.ControllerCallback.Aurora;
import org.afferfree.protocol.AuroraStream;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.afferfree.client.AfferFree.*;

/** One stock Tread+ subscription. Only this instance can own its optional local adjustment guard. */
public final class AuroraReader implements ControllerCallback.Listener, AutoCloseable {
    // Android 5 supports the reader. Use elapsed milliseconds without java.util.function.
    interface Clock { long elapsedMs(); }
    private final Clock clock;
    private final CountDownLatch released = new CountDownLatch(1);
    private final ArrayDeque<Sample> pending = new ArrayDeque<>(8);
    private ControllerCallback callback;
    private boolean registered;
    private String ended;
    private long packetTime;
    private long deadline;
    private Sample latest;
    private AuroraGuard guard;

    public static boolean identified(Context context) {
        return Machine.liveAurora(key -> Settings.Global.getString(context.getContentResolver(), key));
    }

    public static AuroraReader open(Context context) throws IOException {
        Context app = context.getApplicationContext();
        if (!identified(app)) throw new IOException("Tread+ platform unconfirmed");
        AuroraReader reader = new AuroraReader(SystemClock::elapsedRealtime);
        ControllerProbe.start(app, reader);
        return reader;
    }

    AuroraReader(Clock clock) {
        this.clock = clock;
        deadline = clock.elapsedMs() + 5000;
    }

    synchronized boolean attach(ControllerCallback binder) {
        if (ended != null) return false;
        callback = binder;
        return true;
    }

    synchronized void attachGuard(AuroraGuard local) {
        if (ended == null && !registered) guard = local;
    }

    @Override public synchronized ControllerCallback.Interlocks interlocks() {
        return registered && ended == null ? guard : null;
    }

    synchronized AuroraGuard adjustments() {
        return registered && ended == null && latest != null && clock.elapsedMs() < deadline ? guard : null;
    }

    @Override public synchronized void onRegistered() {
        registered = true;
        notifyAll();
    }

    // Stock Aurora clients use tenths of mph and percent. Unit zero may be unset, so keep
    // this interpretation provisional and reject other markers until verified on a console.
    private static boolean plausible(Aurora frame) {
        return frame.packetTime() > 0 && frame.unit() == 0
                && within(frame.speed(), frame.targetSpeed(), frame.maxSpeed(), 125)
                && within(frame.grade(), frame.targetGrade(), frame.maxGrade(), 150);
    }

    private static boolean within(int actual, int target, int advertised, int limit) {
        if (advertised < 0 || advertised > limit) return false;
        int max = advertised == 0 ? limit : advertised;
        return actual >= 0 && actual <= max && target >= 0 && target <= max;
    }

    @Override public synchronized void onReading(Aurora frame) {
        if (ended != null) return;
        long now = clock.elapsedMs();
        if (now >= deadline || frame.packetTime() < packetTime) {
            onEnd("Tread+ readings expired or out of order");
        } else if (!plausible(frame)) {
            onEnd("Unverified Tread+ sample · " + frame.summary() + " · unit " + frame.unit());
        } else if (frame.packetTime() != packetTime) {
            // The controller reports operating time. A first (possibly cached) packet is
            // only a baseline. Repeated times cannot publish or refresh a reading.
            boolean advanced = packetTime != 0;
            packetTime = frame.packetTime();
            if (!advanced) return;
            deadline = now + AURORA_MAX_AGE_MS;
            latest = new Sample(frame, now);
            if (pending.size() == 8) pending.removeFirst();
            pending.addLast(latest);
            notifyAll();
        }
    }

    public synchronized Sample next() throws IOException, InterruptedException {
        while (ended == null) {
            long now = clock.elapsedMs();
            if (now >= deadline) {
                onEnd("Tread+ readings timed out");
            } else if (registered && !pending.isEmpty()) {
                Sample sample = pending.removeFirst();
                if (now - sample.receivedMs() < AURORA_MAX_AGE_MS) return sample;
            } else {
                wait(deadline - now);
            }
        }
        throw new IOException(ended);
    }

    synchronized String summary() {
        if (ended != null) return ended;
        return registered && latest != null && clock.elapsedMs() < deadline
                ? latest.summary() : "Waiting for advancing Tread+ readings";
    }

    @Override public synchronized void onEnd(String reason) {
        if (ended == null) ended = reason;
        if (guard != null) guard.close();
        guard = null;
        pending.clear();
        latest = null;
        notifyAll();
    }

    public synchronized void cancel() {
        onEnd("Tread+ reader stopped");
        if (callback != null) callback.finish(ended);
    }

    void detached() { released.countDown(); }

    /** Called by the reader's I/O owner. A wedged Binder keeps the single registration slot. */
    @Override public void close() {
        cancel();
        try {
            released.await(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        }
    }

    public record Sample(Aurora frame, long receivedMs, AuroraStream.Status usb) {
        public Sample(Aurora frame, long receivedMs) {
            this(frame, receivedMs, null);
        }

        static Sample fromUsb(AuroraStream.Reading r) {
            return new Sample(new Aurora(0, 0, r.controllerTime(), -1, r.maxSpeed(), r.maxGrade(),
                    r.speed(), r.grade(), r.targetSpeed(), r.targetGrade()), r.receivedMs(), r.status());
        }

        public String source() { return usb == null ? AURORA_STOCK : AURORA_USB; }

        public String summary() {
            if (usb != null) return "Tread+ USB · SC " + usb.smartCard() + " / MCB " + usb.motorBoard()
                    + " · packet " + usb.counter() + " · state " + usb.state() + " · RPM " + usb.rpm()
                    + "\nRaw speed / grade " + frame.speed() + "/" + frame.grade()
                    + " · targets " + frame.targetSpeed() + "/" + frame.targetGrade()
                    + "\nKey " + usb.key() + " · stop " + usb.stop() + " · runner " + usb.present()
                    + " · watchdog " + usb.watchdog() + " · warning " + usb.warning() + " · faults " + usb.faults();
            return frame.summary() + " · targets " + frame.targetSpeed() + "/" + frame.targetGrade()
                    + " · unit " + frame.unit() + " · provisional mph";
        }

        public void writeTo(Bundle b) {
            b.putString(MACHINE, TREAD_PLUS);
            b.putString(SOURCE, source());
            b.putLong(RECEIVED_MS, receivedMs);
            if (usb == null) {
                b.putInt(STOCK_VERSION, frame.version());
                b.putInt(SPEED_UNIT_RAW, frame.unit());
            } else {
                b.putInt(AURORA_SC, usb.smartCard());
                b.putInt(AURORA_MCB, usb.motorBoard());
                b.putInt(AURORA_STATE, usb.state());
                b.putInt(AURORA_COUNT, usb.counter());
                b.putInt(MOTOR_RPM, usb.rpm());
                b.putInt(AURORA_KEY_RAW, usb.key());
                b.putInt(AURORA_STOP_RAW, usb.stop());
                b.putInt(PERSON_PRESENT, usb.present());
                b.putInt(AURORA_WATCHDOG, usb.watchdog());
                b.putInt(AURORA_WARNING, usb.warning());
                b.putInt(AURORA_FAULTS, usb.faults());
            }
            b.putLong(CONTROLLER_TIME, frame.packetTime());
            b.putBoolean(SPEED_UNIT_CONFIRMED, false);
            b.putInt(SPEED_RAW, frame.speed());
            b.putInt(GRADE_RAW, frame.grade());
            b.putInt(TARGET_SPEED_RAW, frame.targetSpeed());
            b.putInt(TARGET_GRADE_RAW, frame.targetGrade());
            b.putDouble(SPEED_MPH, frame.speed() / 10.0);
            b.putDouble(GRADE_PERCENT, frame.grade() / 10.0);
            b.putDouble(TARGET_SPEED_MPH, frame.targetSpeed() / 10.0);
            b.putDouble(TARGET_GRADE_PERCENT, frame.targetGrade() / 10.0);
            if (frame.maxSpeed() > 0) b.putDouble(MAX_SPEED_MPH, frame.maxSpeed() / 10.0);
            if (frame.maxGrade() > 0) b.putDouble(MAX_GRADE_PERCENT, frame.maxGrade() / 10.0);
        }

        private static int maximum(Bundle b, String key) {
            if (!b.containsKey(key)) return 0;
            double value = b.getDouble(key, -1);
            int tenths = (int) Math.round(value * 10);
            return tenths > 0 && tenths / 10.0 == value ? tenths : -1;
        }

        /** Validate the installed equipment service's data just as strictly as stock callbacks. */
        public static Sample fromBundle(Bundle b) {
            if (!isFresh(b) || !TREAD_PLUS.equals(b.getString(MACHINE))
                    || b.getBoolean(SPEED_UNIT_CONFIRMED, true)) return null;
            boolean direct = AURORA_USB.equals(b.getString(SOURCE));
            AuroraStream.Status status = null;
            int version = b.getInt(STOCK_VERSION);
            if (direct) {
                if (b.containsKey(STOCK_VERSION) || b.containsKey(SPEED_UNIT_RAW)
                        || b.containsKey(TREAD_LOCKED) || b.containsKey(SAFETY_KEY)) return null;
                status = new AuroraStream.Status(b.getInt(AURORA_SC, -1), b.getInt(AURORA_MCB, -1),
                        b.getInt(AURORA_STATE, -1), b.getInt(AURORA_COUNT, -1), b.getInt(MOTOR_RPM, -1),
                        b.getInt(AURORA_KEY_RAW, -1), b.getInt(AURORA_STOP_RAW, -1), b.getInt(PERSON_PRESENT, -1),
                        b.getInt(AURORA_WATCHDOG, -1), b.getInt(AURORA_WARNING, -1), b.getInt(AURORA_FAULTS, -1));
                if (!status.valid()) return null;
            } else if (!AURORA_STOCK.equals(b.getString(SOURCE)) || b.containsKey(AURORA_SC)
                    || !ControllerProbe.supported(Machine.AURORA, version)) return null;
            Aurora frame = new Aurora(version, direct ? 0 : ControllerCallback.auroraFields(version),
                    b.getLong(CONTROLLER_TIME), b.getInt(SPEED_UNIT_RAW, -1),
                    maximum(b, MAX_SPEED_MPH), maximum(b, MAX_GRADE_PERCENT),
                    b.getInt(SPEED_RAW, -1), b.getInt(GRADE_RAW, -1),
                    b.getInt(TARGET_SPEED_RAW, -1), b.getInt(TARGET_GRADE_RAW, -1));
            if (direct ? frame.packetTime() <= 0 || frame.packetTime() > 0xffffffffL
                    || frame.maxSpeed() <= 0 || frame.maxGrade() <= 0
                    || !within(frame.speed(), frame.targetSpeed(), frame.maxSpeed(), 125)
                    || !within(frame.grade(), frame.targetGrade(), frame.maxGrade(), 150)
                    : !plausible(frame)) return null;
            if (frame.speed() / 10.0 != b.getDouble(SPEED_MPH, -1)
                    || frame.grade() / 10.0 != b.getDouble(GRADE_PERCENT, -1)
                    || frame.targetSpeed() / 10.0 != b.getDouble(TARGET_SPEED_MPH, -1)
                    || frame.targetGrade() / 10.0 != b.getDouble(TARGET_GRADE_PERCENT, -1)) return null;
            return new Sample(frame, b.getLong(RECEIVED_MS), status);
        }
    }
}
