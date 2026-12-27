package org.afferfree;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.LocalServerSocket;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import org.afferfree.protocol.AuroraHandoff;
import org.afferfree.protocol.AuroraStream;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** A foreground launch can acquire one G700 FT231X. A boot, Binder call or diagnostic cannot. */
public final class AuroraUsb {
    private static final String OWNER = "org.afferfree.aurora.usb";
    private static final int STOCK = 3006002;
    private static final AtomicReference<AuroraConsole> CURRENT = new AtomicReference<>();
    private volatile AuroraConsole local;
    private final Context context;
    private volatile boolean visible;
    private final Ownership ownership = new Ownership();
    private volatile String result;

    public AuroraUsb(Context context) { this.context = context.getApplicationContext(); }

    static boolean bridge(int vendor, int product) { return vendor == 0x0403 && product == 0x6015; }

    // A grant can outlive a process or a missing platform setting. Never probe that grant as a V1.
    @SuppressLint("ObsoleteSdkInt") // Shared with Grupetto, which supports Android 5.
    static boolean reserved(Context context, UsbDevice device, String platform) {
        return Build.VERSION.SDK_INT >= 26 && bridge(device.getVendorId(), device.getProductId())
                && Machine.platform(platform) != Machine.BIKE && context.createDeviceProtectedStorageContext()
                .getSharedPreferences(OWNER, Context.MODE_PRIVATE).getBoolean("aurora", false);
    }

    static boolean g700(String model, String device) {
        return "g700".equalsIgnoreCase(model) || "g700".equalsIgnoreCase(device);
    }

    @SuppressLint("ObsoleteSdkInt")
    private boolean eligible() {
        return Build.VERSION.SDK_INT >= 26 && g700(Build.MODEL, Build.DEVICE) && AuroraReader.identified(context);
    }

    // The abstract socket has no clients or traffic. It coordinates the two applications
    // during permission, handoff and teardown. Only claimInterface establishes USB ownership.
    public static boolean occupied() {
        if (!g700(Build.MODEL, Build.DEVICE)) return false;
        try (LocalServerSocket ignored = new LocalServerSocket(OWNER)) {
            return false;
        } catch (IOException unavailable) {
            return true;
        }
    }

    public String result() { return result; }
    public boolean permissionMissing() { return ownership.permissionMissing(); }
    static AuroraConsole console() { return CURRENT.get(); }

    /** Activity visibility allows acquisition. A live owner can recover without a new prompt. */
    public boolean foreground(boolean shown) {
        boolean launch = shown && !visible && eligible();
        if (launch) ownership.opened();
        visible = shown && (visible || launch);
        AuroraConsole active = local;
        if (active != null) active.foreground(visible);
        return launch;
    }

    public void end() {
        ownership.active = false;
        AuroraConsole active = local;
        if (active != null) {
            CURRENT.compareAndSet(active, null);
            active.close();
        }
        result = null;
    }

    /** One service request per acquisition. A lost stream may need a maintenance handoff. */
    static final class Ownership {
        private long lastRequest = -1;
        private boolean attempted;
        private int requestedDevice = -1;
        private boolean missing;
        volatile boolean active;

        // Only a new foreground visit re-arms a denied Android prompt. Background retries,
        // service rebinds and repeated samples must never start a permission loop.
        synchronized void opened() {
            requestedDevice = -1;
            missing = false;
            if (!active) attempted = false;
        }

        synchronized boolean prompt(boolean visible, int device) {
            if (!visible || requestedDevice == device) return false;
            requestedDevice = device;
            missing = true;
            return true;
        }

        synchronized void granted() { missing = false; }
        synchronized boolean permissionMissing() { return missing; }

        synchronized boolean request(boolean visible, int version, long now) {
            if (version != STOCK || (!visible && !active) || attempted
                    || (lastRequest >= 0 && now - lastRequest < 30000)) return false;
            attempted = true;
            lastRequest = now;
            return true;
        }

        synchronized void live() {
            active = true;
            attempted = false;
        }
    }

    private void permission(UsbManager manager, UsbDevice device) throws IOException, InterruptedException {
        if (manager.hasPermission(device)) {
            ownership.granted();
            return;
        }
        if (!ownership.prompt(visible, device.getDeviceId())) throw new IOException("Android USB permission missing");
        String action = context.getPackageName() + ".AURORA_USB_PERMISSION";
        CountDownLatch answered = new CountDownLatch(1);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) { answered.countDown(); }
        };
        IntentFilter filter = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver, filter);
        try {
            result = "Waiting for Android USB access";
            manager.requestPermission(device, PendingIntent.getBroadcast(context, 0,
                    new Intent(action).setPackage(context.getPackageName()), PendingIntent.FLAG_IMMUTABLE));
            for (int i = 0; i < 60 && visible && !answered.await(250, TimeUnit.MILLISECONDS); i++) {
                // Bound the wait and let a closing activity release the reservation.
            }
            if (!manager.hasPermission(device)) throw new IOException("Android USB permission missing");
            ownership.granted();
        } finally {
            context.unregisterReceiver(receiver);
        }
    }

    private static UsbDevice find(UsbManager manager) {
        UsbDevice found = null;
        for (UsbDevice device : manager.getDeviceList().values()) {
            int vendor = device.getVendorId(), product = device.getProductId();
            if (Machine.usb(vendor, product) == Machine.NONE) continue;
            if (found != null || !bridge(vendor, product)) return null;
            found = device;
        }
        return found;
    }

    private void verify(UsbManager manager, UsbDevice device) throws IOException {
        if ((!visible && !ownership.active) || Thread.currentThread().isInterrupted()
                || !eligible() || !device.equals(find(manager)) || !manager.hasPermission(device)) {
            throw new IOException("Tread+ USB handoff cancelled");
        }
    }

    @SuppressWarnings("deprecation")
    private int version() {
        try {
            PackageInfo stock = context.getPackageManager().getPackageInfo(ControllerProbe.SERVICE.getPackageName(), 0);
            if (stock.applicationInfo == null || (stock.applicationInfo.flags &
                    (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0) return -1;
            return stock.versionCode;
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return 0;
        }
    }

    @SuppressWarnings("deprecation")
    private void releaseStock(Session session, UsbManager manager, UsbDevice device)
            throws IOException, InterruptedException {
        verify(manager, device);
        if (!ownership.request(visible, version(), SystemClock.elapsedRealtime())) return;
        session.restore = context.stopService(new Intent().setComponent(ControllerProbe.SERVICE));
        if (!session.restore) return;
        // Match the Bike+ service handoff. A bound system client can keep the service alive.
        Thread.sleep(300);
        verify(manager, device);
        if (Build.VERSION.SDK_INT < 34) {
            ActivityManager processes = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (processes != null) processes.killBackgroundProcesses(ControllerProbe.SERVICE.getPackageName());
        }
    }

    /** Call on the single sensor worker, after closing our own stock subscription. */
    @SuppressLint("ObsoleteSdkInt") // Shared with the Android 5 client.
    public Session open() throws InterruptedException {
        if (Build.VERSION.SDK_INT < 26 || (!visible && !ownership.active) || !eligible()) return null;
        UsbManager manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (manager == null) return null;
        Session session = null;
        try {
            UsbDevice device = find(manager);
            if (device == null) return null;
            // Keep working stock readers on their original path.
            int installed = version();
            if (installed != 0 && installed != STOCK) {
                result = "Tread+ USB unavailable with this stock service";
                return null;
            }
            session = new Session(new LocalServerSocket(OWNER));
            SharedPreferences prefs = context.createDeviceProtectedStorageContext().getSharedPreferences(OWNER, Context.MODE_PRIVATE);
            if (!prefs.getBoolean("aurora", false) && !prefs.edit().putBoolean("aurora", true).commit()) {
                throw new IOException("Cannot reserve Tread+ adapter");
            }
            permission(manager, device);
            verify(manager, device);
            UsbPort.checkAurora(device);
            releaseStock(session, manager, device);
            result = session.restore ? "Stock service stop requested · claiming Tread+ USB" : "Claiming Tread+ USB";
            for (int attempt = 0; ; attempt++) {
                verify(manager, device);
                try {
                    session.port = UsbPort.openAurora(manager, device);
                    break;
                } catch (UsbPort.Busy busy) {
                    if (!session.restore) throw busy;
                    if (attempt == 2) throw new IOException("Tread+ USB still busy · exclusive access unavailable");
                    Thread.sleep(250);
                }
            }
            // Persist before I/O so a process restart cannot replay a stop during a workout.
            int boot = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
            boolean initial = AuroraHandoff.first(session.restore, visible, ownership.active, boot, prefs.getInt("stopBoot", -1))
                    && prefs.edit().putInt("stopBoot", boot).commit();
            session.handoff = new AuroraHandoff(initial);
            result = "Waiting for advancing Tread+ USB packets";
            Session ready = session;
            session = null;
            return ready;
        } catch (IOException | RuntimeException failure) {
            result = failure instanceof SecurityException ? "Android denied Tread+ USB or service access"
                    : failure instanceof IOException ? failure.getMessage() : "Tread+ USB unavailable";
            return null;
        } finally {
            if (session != null) session.close();
        }
    }

    public final class Session implements AutoCloseable {
        private final LocalServerSocket owner;
        private final AuroraStream stream = new AuroraStream();
        private final AuroraConsole console = new AuroraConsole(SystemClock::elapsedRealtime);
        private final byte[] bytes = new byte[64];
        private UsbPort port;
        private AuroraHandoff handoff;
        private final AuroraHandoff.Stop stop = () -> port.stopAuroraOnce();
        private boolean restore, closed, streaming;
        private long deadline;

        private Session(LocalServerSocket owner) { this.owner = owner; }

        public AuroraReader.Sample next() throws IOException {
            if (closed) throw new IOException("Tread+ USB closed");
            if (deadline == 0) deadline = SystemClock.elapsedRealtime() + 2500;
            try {
                while (true) {
                    long left = deadline - SystemClock.elapsedRealtime();
                    if (left <= 0) throw new IOException("Tread+ USB readings timed out");
                    int n = port.read(bytes, (int) Math.min(left, AuroraStream.MAX_GAP_MS));
                    long now = SystemClock.elapsedRealtime();
                    if (n <= 0 || now >= deadline) throw new IOException("Tread+ USB readings expired");
                    AuroraStream.Reading r = stream.accept(bytes, n, now);
                    if (r != null) {
                        deadline = now + AuroraStream.MAX_GAP_MS;
                        if (!streaming && ((!visible && !ownership.active) || !eligible()
                                || Thread.currentThread().isInterrupted())) {
                            throw new IOException("Tread+ USB handoff cancelled");
                        }
                        handoff.status(r, SystemClock.elapsedRealtime(), stop);
                        if (!streaming) {
                            ownership.live();
                            streaming = true;
                            local = console;
                            console.foreground(visible);
                            CURRENT.set(console);
                        }
                        AuroraConsole.Command command = console.status(r, handoff.ready());
                        if (command != null) {
                            boolean automatic = command.kind() == AuroraConsole.Kind.LOCK
                                    || command.kind() == AuroraConsole.Kind.KEEP_ALIVE;
                            if (closed || CURRENT.get() != console || Thread.currentThread().isInterrupted()
                                    || !eligible() || (!automatic && (!visible || !AuroraAdjustments.interactive(context)))
                                    || SystemClock.elapsedRealtime() - r.receivedMs() >= 500) {
                                throw new IOException("Tread+ local control interrupted");
                            }
                            port.applyAurora(command);
                        }
                        result = handoff.outcome() + " · " + console.description();
                        return AuroraReader.Sample.fromUsb(r);
                    }
                }
            } catch (IOException failure) {
                result = failure.getMessage();
                throw failure;
            }
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            CURRENT.compareAndSet(console, null);
            if (local == console) local = null;
            console.close();
            try {
                if (port != null) port.close();
            } finally {
                if (restore) {
                    try {
                        if (context.startService(new Intent().setComponent(ControllerProbe.SERVICE)) == null) restoreFailed();
                    } catch (RuntimeException denied) {
                        restoreFailed();
                    }
                }
                try { owner.close(); } catch (IOException ignored) {}
                if (handoff != null && result != null && result.startsWith(handoff.outcome())
                        && !result.contains("Reopen Peloton")) result = "Tread+ USB closed";
            }
        }

        private void restoreFailed() {
            String reason = result;
            result = (reason == null ? "" : reason + " · ") + "Reopen Peloton to restore the stock service";
        }
    }
}
