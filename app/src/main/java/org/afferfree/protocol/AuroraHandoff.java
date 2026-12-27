package org.afferfree.protocol;

import java.io.IOException;

/** A stop belongs to a successful initial Affernet handoff, never to a read or reconnect loop. */
public final class AuroraHandoff {
    public interface Stop { void send() throws IOException; }

    /** Only the first foreground handoff from a running stock service may issue the fixed stop. */
    public static boolean first(boolean stoppedStock, boolean visible, boolean recovering, int boot, int lastBoot) {
        return stoppedStock && visible && !recovering && boot >= 0 && lastBoot != boot;
    }

    private boolean initial, ready;
    private long sentAt = -1;
    private String outcome;

    public AuroraHandoff(boolean initial) {
        this.initial = initial;
        ready = !initial;
        outcome = initial ? "Awaiting controller identification" : "No startup stop requested";
    }

    public String outcome() { return outcome; }
    public boolean ready() { return ready; }

    /** Consumes the opportunity before any I/O. A failed or short transfer must never be retried. */
    public void status(AuroraStream.Reading reading, long now, Stop stop) throws IOException {
        if (initial) {
            initial = false;
            AuroraStream.Status status = reading.status();
            if (status.smartCard() != 107 || status.motorBoard() != 86) {
                outcome = "Startup stop unavailable on this firmware";
                return;
            }
            if (now < reading.receivedMs() || now - reading.receivedMs() >= 500) {
                throw new IOException("Tread+ startup status expired");
            }
            outcome = "Startup stop transfer failed";
            stop.send();
            sentAt = now;
            outcome = "Startup stop sent · waiting for zero speed";
            return;
        }
        if (sentAt < 0) return;
        if (reading.targetSpeed() == 0 && reading.speed() == 0 && reading.status().rpm() == 0) {
            sentAt = -1;
            ready = true;
            outcome = "Startup stop confirmed";
        } else if (now - sentAt >= 15000 || (now - sentAt >= 1500 && reading.targetSpeed() != 0)) {
            sentAt = -1;
            outcome = "Startup stop unconfirmed · check the console";
        }
    }
}
