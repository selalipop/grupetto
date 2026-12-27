package org.afferfree;

import org.afferfree.AuroraConsole.Command;
import org.afferfree.AuroraConsole.Kind;
import org.afferfree.AuroraGuard.Offer;
import org.afferfree.AuroraGuard.Step;
import org.afferfree.protocol.AuroraStream;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.Assert.*;

/** Synthetic controller, deterministic clock and in-memory decisions. No hardware or real PIN. */
public class AuroraConsoleTest {
    private static final class Rig {
        long now = 20_000;
        int sequence;
        final AuroraStream stream = new AuroraStream();
        final AuroraConsole console = new AuroraConsole(() -> now);
        final ByteBuffer packet = ByteBuffer.allocate(256);
        boolean ready = true;

        Rig() {
            console.foreground(true);
            put(0, 170).put(1, 3).word(2, 107).word(4, 86).put(57, 255).put(214, 255)
                    .word(164, 16).word(178, 125).word(180, 5).word(182, 1).word(200, 150)
                    .word(204, 5).word(251, 0xdead).word(253, 0xbeef);
        }

        Rig put(int index, int n) { packet.put(index, (byte) n); return this; }
        Rig word(int index, int n) { packet.putShort(index, (short) n); return this; }

        Command tick() throws Exception {
            now += 200;
            packet.putInt(223, (int) (now / 1000));
            word(241, ++sequence);
            byte[] p = packet.array();
            p[255] = 0;
            for (int i = 0; i < 255; i++) p[255] += p[i];
            assertNull(stream.accept(p, 60, now));
            AuroraStream.Reading r = stream.accept(Arrays.copyOfRange(p, 60, 256), 196, now);
            return r == null ? null : console.status(r, ready);
        }

        Rig idle() throws Exception {
            for (int i = 0; i < 12; i++) assertNull(tick());
            return this;
        }

        void authenticate() {
            Object ticket = console.challenge();
            assertNotNull(ticket);
            assertTrue(console.authorize(ticket));
            assertFalse(console.authorize(ticket));
        }

        Rig open() throws Exception {
            idle();
            authenticate();
            assertEquals(new Command(Kind.UNLOCK, 1), tick());
            assertFalse(console.unlocked());
            put(214, 1);
            assertNull(tick());
            assertTrue(console.unlocked());
            return this;
        }

        Rig run() throws Exception {
            open();
            put(1, 5).put(61, 255).word(192, 400).word(172, 30).word(174, 30)
                    .word(194, 20).word(196, 20);
            for (int i = 0; i < 10; i++) onlyKeepAlive(tick());
            return this;
        }

        void ask(Step step) {
            Offer offer = console.offer();
            assertNotNull(offer);
            assertTrue(console.request(offer, step));
            assertFalse(console.request(offer, step));
        }
    }

    private static void onlyKeepAlive(Command c) {
        if (c != null) assertEquals(new Command(Kind.KEEP_ALIVE, 1), c);
    }

    @Test public void pinPromptRequiresVerifiedParkedUsbAndStaysDismissedUntilNextVisit() throws Exception {
        Rig other = new Rig().word(2, 106).idle();
        assertNull(other.console.controls());
        assertFalse(other.console.takePrompt());
        Rig r = new Rig().put(57, 0);
        r.ready = false;
        assertNull(r.idle().console.controls());
        assertFalse(r.console.takePrompt());
        r.ready = true;
        assertFalse(r.idle().console.controls().pinReady());
        assertFalse(r.console.takePrompt());
        assertNull(r.put(57, 255).tick());
        assertFalse(r.console.takePrompt());
        assertTrue(r.idle().console.controls().pinReady());
        assertTrue(r.console.takePrompt());
        assertFalse(r.idle().console.takePrompt());
        assertNotNull(r.console.challenge());
        r.console.foreground(false);
        assertNull(r.console.controls());
        r.console.foreground(true);
        assertTrue(r.idle().console.takePrompt());
        assertFalse(r.console.takePrompt());
        r.authenticate();
        assertFalse(r.console.takePrompt());
        assertFalse(r.console.controls().pinReady());
    }

    @Test public void renderingControlsNeverConsumesAnOfferAndReflectsPendingAndStaleState() throws Exception {
        Rig r = new Rig().run();
        assertFalse(r.console.takePrompt());
        Offer offer = r.console.offer();
        assertNotNull(offer);
        for (int n = 0; n < 10; n++) {
            assertEquals(new AuroraAdjustments.Controls(false, true, true, true, true), r.console.controls());
        }
        assertTrue(r.console.request(offer, Step.SLOWER));
        AuroraAdjustments.Controls waiting = new AuroraAdjustments.Controls(false, false, false, false, false);
        assertEquals(waiting, r.console.controls());
        assertEquals(new Command(Kind.SPEED, 29), r.tick());
        assertEquals(waiting, r.console.controls());
        r.now += 5_000;
        assertNull(r.console.controls());
        assertFalse(r.console.takePrompt());
    }

    @Test public void noUnlockWithoutAnExplicitLiveTicketAndHardwareEcho() throws Exception {
        Rig rig = new Rig().idle();
        assertTrue(rig.console.description().contains("Hardware locked"));
        assertFalse(rig.console.authorize(null));
        assertFalse(rig.console.authorize(new Object()));
        assertNull(rig.console.offer());
        rig.authenticate();
        assertEquals(new Command(Kind.UNLOCK, 1), rig.tick());
        for (int i = 0; i < 12; i++) {
            assertNull(rig.tick());
            assertFalse(rig.console.unlocked());
        }
        assertNull(rig.put(214, 1).tick());
        assertFalse(rig.console.unlocked());
        assertNull(rig.console.offer());
    }

    @Test public void unknownFirmwareAndIncompleteHandoffStayPassive() throws Exception {
        assertNull(new Rig().word(2, 106).idle().console.challenge());
        assertNull(new Rig().word(4, 87).idle().console.challenge());
        Rig r = new Rig();
        r.ready = false;
        assertNull(r.idle().console.challenge());
        assertFalse(r.console.supported());
    }

    @Test public void anAlreadyUnlockedConsoleStillNeedsTheLocalPin() throws Exception {
        Rig r = new Rig().put(214, 1).idle();
        assertFalse(r.console.unlocked());
        r.authenticate();
        assertNull(r.tick());
        assertTrue(r.console.unlocked());
        assertNull(r.console.offer());
        assertTrue(r.console.lock());
        assertEquals(new Command(Kind.LOCK, 255), r.tick());
        assertNull(r.put(214, 255).tick());
        assertFalse(r.console.unlocked());
    }

    @Test public void staleCancelledOrDifferentSessionCannotCompleteUnlock() throws Exception {
        Rig r = new Rig().idle();
        Object first = r.console.challenge();
        assertNotNull(first);
        r.console.foreground(false);
        r.console.foreground(true);
        assertFalse(r.console.authorize(first));
        Object next = r.console.challenge();
        assertNotNull(next);
        assertFalse(new Rig().idle().console.authorize(next));
        assertNull(r.word(176, 1).tick());
        assertFalse(r.console.authorize(next));
        r.idle().authenticate();
        r.now += 350;
        assertNull(r.tick());
        assertFalse(r.console.unlocked());
        r.idle().authenticate();
        r.console.close();
        assertNull(r.tick());
        assertFalse(r.console.supported());
    }

    @Test public void hardwareFlagsMustStillBeSafeOnThePacketAfterEntry() throws Exception {
        for (int offset : new int[]{1, 57, 58, 59, 62, 156, 158, 162, 164, 172, 174, 182, 192, 194, 204, 214, 216}) {
            Rig r = new Rig().idle();
            r.authenticate();
            switch (offset) {
                case 1 -> r.put(1, 8);
                case 57, 214 -> r.put(offset, 0);
                case 164, 182, 204 -> r.word(offset, 0);
                case 156, 158, 162, 172, 174, 192, 194 -> r.word(offset, 4);
                default -> r.put(offset, 1);
            }
            assertNull("offset " + offset, r.tick());
            assertFalse(r.console.unlocked());
            assertNull(r.console.challenge());
        }
    }

    @Test public void wakeLockAndHeartbeatAreBoundToTheAuthenticatedSession() throws Exception {
        Rig r = new Rig().open();
        int pulses = 0;
        for (int i = 1; i < 225; i++) {
            Command change = r.tick();
            onlyKeepAlive(change);
            if (change != null) pulses++;
        }
        assertEquals(74, pulses);
        assertEquals(new Command(Kind.LOCK, 255), r.tick());
        for (int i = 0; i < 12; i++) assertNull(r.tick());
        assertTrue(r.console.description().contains("lock unconfirmed"));
        assertNull(r.console.challenge());
    }

    @Test public void unexpectedHardwareLockRevokesPinAndNeverClearsItAutomatically() throws Exception {
        Rig r = new Rig().run();
        r.ask(Step.FASTER);
        assertNull(r.put(214, 255).tick());
        assertFalse(r.console.unlocked());
        for (int i = 0; i < 15; i++) assertNull(r.tick());
        assertNull(r.console.offer());
        assertNull(r.console.challenge());
    }

    @Test public void oneLocalStepAtATimeWithTargetAndActualFeedback() throws Exception {
        for (Step step : Step.values()) {
            Rig r = new Rig().run();
            assertFalse(r.console.lock());
            r.ask(step);
            int target = (step.speed ? 30 : 20) + step.delta;
            assertEquals(new Command(step.speed ? Kind.SPEED : Kind.GRADE, target), r.tick());
            assertNull(r.console.offer());
            onlyKeepAlive(r.tick());
            r.word(step.speed ? 172 : 194, target);
            onlyKeepAlive(r.tick());
            assertNull(r.console.offer());
            r.word(step.speed ? 174 : 196, target);
            for (int i = 0; i < 5; i++) onlyKeepAlive(r.tick());
            assertNotNull(r.console.offer());
        }
    }

    @Test public void physicalInputAndInterlockChangesCancelAnUnsentStep() throws Exception {
        for (int offset : new int[]{1, 57, 58, 59, 61, 62, 156, 158, 164, 172, 176, 192, 198, 216, 219, 222}) {
            Rig r = new Rig().run();
            r.ask(Step.HIGHER);
            switch (offset) {
                case 1 -> r.put(1, 7);
                case 57, 61 -> r.put(offset, 0);
                case 164, 192 -> r.word(offset, 0);
                case 172 -> r.word(172, 31);
                default -> r.put(offset, 1);
            }
            for (int i = 0; i < 4; i++) onlyKeepAlive(r.tick());
            assertFalse(r.console.description().contains("checking target"));
        }
    }

    @Test public void noReplayAfterRiderOverrideTimeoutBackgroundOrReconnect() throws Exception {
        Rig changed = new Rig().run();
        changed.ask(Step.FASTER);
        assertEquals(Kind.SPEED, changed.tick().kind());
        assertNull(changed.word(172, 20).tick());
        assertNull(changed.console.offer());
        Rig timeout = new Rig().run();
        timeout.ask(Step.SLOWER);
        assertEquals(Kind.SPEED, timeout.tick().kind());
        for (int i = 0; i < 17; i++) onlyKeepAlive(timeout.tick());
        assertFalse(timeout.console.unlocked());
        Rig hidden = new Rig().run();
        Offer offer = hidden.console.offer();
        assertTrue(hidden.console.request(offer, Step.LOWER));
        hidden.console.foreground(false);
        onlyKeepAlive(hidden.tick());
        hidden.console.foreground(true);
        assertFalse(hidden.console.request(offer, Step.LOWER));
        hidden.console.close();
        assertNull(hidden.tick());
        assertFalse(new Rig().run().console.request(offer, Step.LOWER));
    }

    @Test public void physicalCountdownCannotIssueStepsOrUnlockButCanLeadToAStableRun() throws Exception {
        Rig r = new Rig().word(160, 3).open();
        r.word(172, 30);
        for (int i = 3; i > 0; i--) {
            assertNull(r.word(162, i).tick());
            assertNull(r.console.offer());
            assertNull(r.console.challenge());
        }
        r.word(162, 0).put(1, 5).put(61, 255).word(192, 400).word(174, 30);
        for (int i = 0; i < 10; i++) onlyKeepAlive(r.tick());
        assertNotNull(r.console.offer());
        r.ask(Step.HIGHER);
        assertNull(r.word(162, 4).tick());
        assertFalse(r.console.unlocked());
    }

    @Test public void expiredConfirmationIsRejectedBeforeTheUiReportsSubmission() throws Exception {
        Rig r = new Rig().run();
        Offer expired = r.console.offer();
        assertNotNull(expired);
        for (int i = 0; i < 25; i++) onlyKeepAlive(r.tick());
        assertFalse(r.console.request(expired, Step.FASTER));
        onlyKeepAlive(r.tick());
        assertNotNull(r.console.offer());
        onlyKeepAlive(r.word(176, 4).tick());
        assertNull(r.console.offer());
    }

    @Test public void runnerLossCancelsControlEvenIfPresenceReturns() throws Exception {
        Rig r = new Rig().run();
        r.ask(Step.HIGHER);
        assertNull(r.put(61, 0).tick());
        assertFalse(r.console.unlocked());
        r.put(61, 255);
        for (int i = 0; i < 12; i++) assertNull(r.tick());
        assertNull(r.console.offer());
    }

    @Test public void losingTheKeyWaitsForStoppedReadbackBeforeRelocking() throws Exception {
        Rig r = new Rig().run();
        r.put(57, 0).put(1, 8);
        for (int i = 0; i < 10; i++) assertNull(r.tick());
        assertFalse(r.console.unlocked());
        r.word(172, 0).word(174, 0).word(192, 0);
        for (int i = 0; i < 3; i++) assertNull(r.tick());
        assertEquals(new Command(Kind.LOCK, 255), r.tick());
        assertNull(r.put(214, 255).tick());
        assertNull(r.console.offer());
    }
}
