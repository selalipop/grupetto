package org.afferfree;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.DialogInterface;
import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.UserManager;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.afferfree.AuroraGuard.Offer;
import org.afferfree.AuroraGuard.Step;

/** Foreground, local user actions only. Nothing here is reachable via an exported command API. */
public final class AuroraAdjustments {
    private AuroraAdjustments() {}

    // One foreground console. Never keep its Activity alive after the reader or screen goes away.
    private static WeakReference<AlertDialog> current = new WeakReference<>(null);

    static void track(Activity screen, AlertDialog dialog) {
        dialog.setOwnerActivity(screen);
        current = new WeakReference<>(dialog);
    }

    public static void dismiss(Activity screen) {
        AlertDialog dialog = current.get();
        if (dialog != null && dialog.getOwnerActivity() == screen) {
            current.clear();
            if (dialog.isShowing()) dialog.dismiss();
        }
    }

    public static boolean supported() {
        AuroraGuard guard = ControllerProbe.localGuard();
        return guard != null && guard.supported();
    }

    static boolean foreground(Activity screen) {
        return !screen.isFinishing() && !screen.isDestroyed() && interactive(screen);
    }

    @SuppressLint("ObsoleteSdkInt") // This source is shared with the Android 5 client.
    static boolean interactive(Context screen) {
        if (Build.VERSION.SDK_INT < 24) return false;
        try {
            return screen.getSystemService(PowerManager.class).isInteractive()
                    && screen.getSystemService(UserManager.class).isUserUnlocked()
                    && !screen.getSystemService(KeyguardManager.class).isDeviceLocked()
                    && !screen.getSystemService(KeyguardManager.class).isKeyguardLocked()
                    && AuroraReader.identified(screen);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static String label(Offer offer, Step step) {
        String target = BigDecimal.valueOf(offer.position().target(step), 1).toPlainString();
        return switch (step) {
            case SLOWER -> "Decrease speed to " + target + " mph";
            case FASTER -> "Increase speed to " + target + " mph";
            case LOWER -> "Lower incline to " + target + "%";
            case HIGHER -> "Raise incline to " + target + "%";
        };
    }

    public static void show(Activity screen) {
        if (!foreground(screen) || !screen.hasWindowFocus()) return;
        AuroraGuard guard = ControllerProbe.localGuard();
        choose(screen, guard, null);
    }

    /** Display state only. A button tap still needs a new offer and explicit confirmation. */
    public record Controls(boolean pinReady, boolean slower, boolean faster, boolean lower, boolean higher) {
        static final Controls PIN = new Controls(true, false, false, false, false);
        private static final Controls WAITING = new Controls(false, false, false, false, false);
        static Controls forPosition(AuroraGuard.Position p) {
            return p == null ? WAITING : new Controls(false, p.allows(Step.SLOWER), p.allows(Step.FASTER),
                    p.allows(Step.LOWER), p.allows(Step.HIGHER));
        }
    }

    public static Controls controls(boolean usb) {
        if (usb) {
            AuroraConsole console = AuroraUsb.console();
            return console == null ? null : console.controls();
        }
        AuroraGuard guard = ControllerProbe.localGuard();
        return guard == null || !guard.supported() ? null : Controls.forPosition(guard.available());
    }

    @SuppressLint("ObsoleteSdkInt")
    public static void promptIfReady(Activity screen) {
        if (Build.VERSION.SDK_INT < 26 || !screen.hasWindowFocus()) return;
        AuroraConsole console = AuroraUsb.console();
        if (console != null && console.takePrompt() && foreground(screen)) {
            AuroraPinDialog.open(screen, console, true);
        }
    }

    @SuppressLint("ObsoleteSdkInt")
    public static void showUsb(Activity screen) {
        if (Build.VERSION.SDK_INT < 26 || !foreground(screen) || !screen.hasWindowFocus()) return;
        AuroraConsole console = AuroraUsb.console();
        if (console != null && console.supported()) AuroraPinDialog.open(screen, console, false);
    }

    public static void speed(Activity screen, boolean directUsb, boolean increase) {
        step(screen, directUsb, increase ? Step.FASTER : Step.SLOWER);
    }

    public static void incline(Activity screen, boolean directUsb, boolean increase) {
        step(screen, directUsb, increase ? Step.HIGHER : Step.LOWER);
    }

    private static void step(Activity screen, boolean directUsb, Step step) {
        if (!foreground(screen) || !screen.hasWindowFocus()) return;
        AuroraConsole usb = directUsb ? AuroraUsb.console() : null;
        AuroraGuard guard = directUsb ? null : ControllerProbe.localGuard();
        Offer offer = usb != null ? usb.offer() : guard == null ? null : guard.offer();
        if (offer != null && offer.position().allows(step)) confirm(screen, guard, usb, offer, step);
        else Toast.makeText(screen, "Adjustment unavailable. Check the console.", Toast.LENGTH_SHORT).show();
    }

    static void choose(Activity screen, AuroraGuard guard, AuroraConsole usb) {
        Offer offer = usb != null ? usb.offer() : guard == null ? null : guard.offer();
        if (offer == null) {
            track(screen, new AlertDialog.Builder(screen).setTitle("Tread+ adjustment unavailable")
                    .setMessage("Use the console. Adjustments require a verified unlock, safety key, runner and steady moving belt.")
                    .setPositiveButton(android.R.string.ok, null).show());
            return;
        }
        List<Step> steps = new ArrayList<>();
        for (Step step : Step.values()) if (offer.position().allows(step)) steps.add(step);
        String[] labels = new String[steps.size()];
        for (int i = 0; i < steps.size(); i++) labels[i] = label(offer, steps.get(i));
        AlertDialog choices = new AlertDialog.Builder(screen).setTitle("Adjust Tread+ by one step")
                .setItems(labels, (d, index) -> confirm(screen, guard, usb, offer, steps.get(index)))
                .setNegativeButton(android.R.string.cancel, null).show();
        track(screen, choices);
        choices.getListView().setFilterTouchesWhenObscured(true);
    }

    private static void confirm(Activity screen, AuroraGuard guard, AuroraConsole usb, Offer offer, Step step) {
        AlertDialog dialog = new AlertDialog.Builder(screen).setTitle(label(offer, step) + "?")
                .setMessage("This changes the running treadmill. Use the physical stop button to stop.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Apply one step", null).show();
        track(screen, dialog);
        var button = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        button.setFilterTouchesWhenObscured(true);
        button.setOnClickListener(view -> {
            button.setEnabled(false);
            boolean sent = view.hasWindowFocus() && foreground(screen)
                    && (usb != null ? AuroraUsb.console() == usb && usb.request(offer, step)
                    : ControllerProbe.localGuard() == guard && guard.apply(offer, step));
            dialog.dismiss();
            Toast.makeText(screen, sent ? "Request submitted. Check the console." :
                    "Adjustment unavailable. Use the console.", Toast.LENGTH_LONG).show();
        });
    }
}
