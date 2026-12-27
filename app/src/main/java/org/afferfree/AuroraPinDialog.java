package org.afferfree;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** A private keypad keeps PIN digits out of the IME, saved view state, reports and screenshots. */
@androidx.annotation.RequiresApi(26)
final class AuroraPinDialog {
    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    private static final String PARK = "Stop the belt, let the incline settle and insert the safety key. Check the console for warnings.";
    private final Activity screen;
    private final AuroraConsole console;
    private AuroraPin store;

    private AuroraPinDialog(Activity screen, AuroraConsole console) {
        this.screen = screen;
        this.console = console;
    }

    static void open(Activity screen, AuroraConsole console, boolean automatic) {
        AuroraPinDialog dialog = new AuroraPinDialog(screen, console);
        WORKER.execute(() -> {
            try {
                dialog.store = new AuroraPin(screen.getApplicationContext());
                boolean set = dialog.store.configured();
                screen.runOnUiThread(() -> {
                    if (!dialog.active() || !screen.hasWindowFocus()) return;
                    if (automatic) dialog.enter(set ? Mode.UNLOCK : Mode.SET);
                    else dialog.menu(set);
                });
            } catch (IOException | RuntimeException unavailable) {
                dialog.unavailable();
            }
        });
    }

    private boolean active() {
        return AuroraAdjustments.foreground(screen) && AuroraUsb.console() == console && console.supported();
    }

    private void unavailable() {
        screen.runOnUiThread(() -> message("Local PIN unavailable. Check the console."));
    }

    private void message(String text) {
        if (!screen.isDestroyed() && !screen.isFinishing()) Toast.makeText(screen, text, Toast.LENGTH_LONG).show();
    }

    private void menu(boolean configured) {
        if (!configured) {
            AlertDialog setup = new AlertDialog.Builder(screen).setTitle("Set a local Tread+ PIN")
                    .setMessage("Choose a separate four-digit PIN for this app. It can authorize a hardware unlock on this Tread+. "
                            + "Keep it private. Setting the PIN does not unlock the belt.")
                    .setPositiveButton("Set local PIN", (d, i) -> enter(Mode.SET))
                    .setNegativeButton(android.R.string.cancel, null).show();
            AuroraAdjustments.track(screen, setup);
            setup.getButton(DialogInterface.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
            return;
        }
        boolean open = console.unlocked();
        String[] actions = open ? new String[]{"Adjust speed or incline", "Lock Tread+"}
                : new String[]{"Enter PIN to unlock", "Lock Tread+", "Change local PIN"};
        AlertDialog menu = new AlertDialog.Builder(screen).setTitle(console.description())
                .setItems(actions, (d, item) -> {
                    if (!active()) return;
                    if (item == 1) message(console.lock() ? "Check the hardware lock status." : "Stop the belt before locking.");
                    else if (item == 2) enter(Mode.CHANGE);
                    else if (open) AuroraAdjustments.choose(screen, null, console);
                    else enter(Mode.UNLOCK);
                }).setNegativeButton(android.R.string.cancel, null).show();
        AuroraAdjustments.track(screen, menu);
        menu.getListView().setFilterTouchesWhenObscured(true);
    }

    private enum Mode { SET, CHANGE, UNLOCK }

    private void enter(Mode mode) {
        if (!active() || !console.canEnroll()) {
            message(PARK);
            return;
        }
        Object ticket = mode == Mode.UNLOCK ? console.challenge() : null;
        if (mode == Mode.UNLOCK && ticket == null) return;
        new Keypad(mode, ticket).show();
    }

    private final class Keypad {
        private final Mode mode;
        private final Object ticket;
        private final String[] titles;
        private final byte[][] pins;
        private int page, length;
        private boolean submitted;
        private final TextView mask = new TextView(screen);
        private AlertDialog dialog;
        private Button next;

        Keypad(Mode mode, Object ticket) {
            this.mode = mode;
            this.ticket = ticket;
            titles = switch (mode) {
                case UNLOCK -> new String[]{"Enter local PIN to unlock Tread+"};
                case SET -> new String[]{"Set local Tread+ PIN", "Confirm new PIN"};
                case CHANGE -> new String[]{"Enter current PIN", "Choose a new PIN", "Confirm new PIN"};
            };
            pins = new byte[titles.length][4];
        }

        void show() {
            LinearLayout body = new LinearLayout(screen);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setImportantForAutofill(LinearLayout.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            body.setSaveFromParentEnabled(false);
            TextView note = new TextView(screen);
            note.setText(mode == Mode.SET ? "Choose four digits for this app. Keep this PIN separate from your Peloton passcode."
                    : mode == Mode.UNLOCK ? "Unlocking enables the physical controls. Keep the belt stopped."
                    : "Verify your current PIN before changing it.");
            note.setGravity(Gravity.CENTER);
            int pad = (int) (16 * screen.getResources().getDisplayMetrics().density);
            note.setPadding(pad, 0, pad, pad / 2);
            body.addView(note);
            mask.setTextSize(22);
            mask.setGravity(Gravity.CENTER);
            body.addView(mask);
            for (int row = 0; row < 4; row++) {
                LinearLayout line = new LinearLayout(screen);
                line.setGravity(Gravity.CENTER);
                for (int index = row * 3; index < row * 3 + 3; index++) {
                    int digit = (index + 1) % 11;
                    Button button = new Button(screen);
                    button.setFilterTouchesWhenObscured(true);
                    button.setText(index == 9 ? "Clear" : index == 11 ? "Delete" : Integer.toString(digit));
                    int action = index == 9 ? -2 : index == 11 ? -1 : digit;
                    button.setOnClickListener(v -> {
                        if (!v.hasWindowFocus() || submitted) return;
                        if (action == -2) length = 0;
                        else if (action == -1) length = Math.max(0, length - 1);
                        else if (length < 4) pins[page][length++] = (byte) action;
                        refresh();
                    });
                    line.addView(button);
                }
                body.addView(line);
            }
            dialog = new AlertDialog.Builder(screen).setTitle(titles[0]).setView(body)
                    .setPositiveButton("Continue", null).setNegativeButton(android.R.string.cancel, null).create();
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.setOnDismissListener(d -> { if (!submitted) wipe(); });
            dialog.show();
            AuroraAdjustments.track(screen, dialog);
            next = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            next.setFilterTouchesWhenObscured(true);
            next.setOnClickListener(v -> {
                if (length != 4 || !v.hasWindowFocus() || submitted) return;
                if (!active() || !console.canEnroll()) {
                    dialog.dismiss();
                    message(PARK);
                } else if (page + 1 < pins.length) {
                    page++;
                    length = 0;
                    refresh();
                } else {
                    submitted = true;
                    dialog.dismiss();
                    WORKER.execute(this::check);
                }
            });
            refresh();
        }

        @SuppressLint("SetTextI18n")
        private void refresh() {
            dialog.setTitle(titles[page]);
            mask.setText("●●●●".substring(0, length) + "○○○○".substring(length));
            next.setText(page + 1 < pins.length ? "Continue" : mode == Mode.UNLOCK ? "Unlock Tread+" : "Save PIN");
            next.setEnabled(length == 4);
        }

        private void wipe() { for (byte[] pin : pins) Arrays.fill(pin, (byte) 0); }

        private void check() {
            try {
                AuroraPin.Result result = switch (mode) {
                    case SET -> store.set(null, pins[0], pins[1]);
                    case CHANGE -> store.set(pins[0], pins[1], pins[2]);
                    case UNLOCK -> store.verify(pins[0]);
                };
                screen.runOnUiThread(() -> {
                    if (!active()) return;
                    if (result == AuroraPin.Result.OK && mode == Mode.SET && console.canEnroll()) {
                        // Enrollment never unlocks the controller. A separate PIN entry and tap do that.
                        enter(Mode.UNLOCK);
                        return;
                    }
                    message(switch (result) {
                        case WAIT -> "Too many attempts. Wait before trying again.";
                        case INVALID -> "Incorrect PIN.";
                        case MISMATCH -> "The new PINs did not match.";
                        case EXISTS -> "A PIN is already set.";
                        case OK -> mode != Mode.UNLOCK ? "Local PIN saved. Enter it separately to unlock."
                                : console.authorize(ticket) ? "PIN verified. Check the hardware lock status."
                                : "Controller state changed. Enter the PIN again.";
                    });
                });
            } catch (GeneralSecurityException | IOException | RuntimeException failure) {
                unavailable();
            } finally {
                wipe();
            }
        }
    }
}
