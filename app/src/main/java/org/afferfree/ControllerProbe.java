package org.afferfree;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/** One stock callback registration at a time, shared by diagnostics and the live reader. */
public final class ControllerProbe implements ServiceConnection {
    private static final String STOCK = "com.onepeloton.affernetservice";
    static final ComponentName SERVICE = new ComponentName(STOCK, STOCK + ".AffernetService");
    // A blocked Binder call is not interruptible. Bound both the caller's wait and the number
    // of outstanding sessions. A late registration still goes through the unregister path.
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>());
    private static final AtomicReference<AuroraReader> active = new AtomicReference<>();
    private final CountDownLatch connected = new CountDownLatch(1);
    private final ControllerCallback callback;
    private volatile IBinder remote;

    private ControllerProbe(ControllerCallback callback) { this.callback = callback; }

    public static String action(Machine machine) {
        return switch (machine) {
            case AURORA -> STOCK + ".IAuroraInterface";
            case CAESAR -> STOCK + ".ICaesarInterface";
            case PHOENIX -> STOCK + ".phoenix.IPhoenixInterface";
            default -> null;
        };
    }

    static boolean supported(Machine machine, int version) {
        if (action(machine) == null) return false;
        return switch (version) {
            case 2040444, 2040490, 3000001 -> machine != Machine.PHOENIX;
            case 3004001, 3006002 -> true;
            default -> false;
        };
    }

    static void start(Context app, AuroraReader reader) {
        if (active.compareAndSet(null, reader)) {
            try {
                IO.execute(() -> {
                    try {
                        reader.onEnd(bind(app, Machine.AURORA, reader));
                    } catch (InterruptedException | RuntimeException unavailable) {
                        reader.onEnd("Stock callback unavailable");
                    } finally {
                        active.compareAndSet(reader, null);
                        reader.detached();
                    }
                });
                return;
            } catch (RejectedExecutionException busy) {
                active.compareAndSet(reader, null);
            }
        }
        reader.onEnd("Callback check already running");
        reader.detached();
    }

    public static String inspect(Context context, Machine machine) {
        if (action(machine) == null) return "No verified callback";
        if (machine == Machine.AURORA && !AuroraReader.identified(context)) {
            return "Unconfirmed Tread+ platform · skipped";
        }
        AuroraReader live = active.get();
        if (machine == Machine.AURORA && live != null) return live.summary();
        Context app = context.getApplicationContext();
        Future<String> task;
        try {
            task = IO.submit(() -> bind(app, machine, null));
        } catch (RejectedExecutionException busy) {
            return "Callback check already running";
        }
        try {
            return task.get(3500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return "Check cancelled";
        } catch (TimeoutException timeout) {
            return "Callback check timed out";
        } catch (ExecutionException failed) {
            return "Callback check unavailable";
        } finally {
            task.cancel(true);
        }
    }

    @SuppressWarnings("deprecation")
    private static String bind(Context context, Machine machine, AuroraReader live) throws InterruptedException {
        if (machine == Machine.AURORA && AuroraUsb.occupied()) return "Tread+ USB in use";
        PackageManager pm = context.getPackageManager();
        try {
            int version = pm.getPackageInfo(STOCK, 0).versionCode;
            if (!supported(machine, version)) return "Unverified service version · skipped";
            Intent intent = new Intent(action(machine)).setPackage(STOCK);
            var match = pm.resolveService(intent, 0);
            if (match == null || match.serviceInfo == null || !match.serviceInfo.exported
                    || !SERVICE.equals(new ComponentName(match.serviceInfo.packageName, match.serviceInfo.name))) {
                return "Stock action unavailable";
            }
            ControllerProbe connection = new ControllerProbe(new ControllerCallback(machine, version, live));
            if (live != null && !live.attach(connection.callback)) return "Reader stopped";
            try {
                if (!context.bindService(intent.setComponent(SERVICE), connection, Context.BIND_AUTO_CREATE)) {
                    return "Stock binding refused";
                }
                if (!connection.connected.await(1000, TimeUnit.MILLISECONDS) || connection.remote == null) {
                    return "Stock service did not connect";
                }
                // Only a directly registered, stock system app has this command contract.
                // A matching action from a side-loaded app is insufficient.
                ApplicationInfo info = match.serviceInfo.applicationInfo;
                if (live != null && machine == Machine.AURORA && version == AuroraGuard.VERSION && info != null
                        && (info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                        && (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
                    live.attachGuard(directGuard(connection.remote, SystemClock::elapsedRealtime));
                }
                return observe(connection.remote, machine, version, context.getPackageName(),
                        connection.callback, live == null ? 1800 : Long.MAX_VALUE);
            } finally {
                try { context.unbindService(connection); } catch (IllegalArgumentException ignored) {}
            }
        } catch (PackageManager.NameNotFoundException absent) {
            return "Stock service unavailable";
        } catch (SecurityException denied) {
            return "Stock binding blocked";
        } catch (RemoteException disconnected) {
            return "Stock service disconnected";
        }
    }

    static AuroraGuard localGuard() {
        AuroraReader reader = active.get();
        return reader == null ? null : reader.adjustments();
    }

    // The stock service rechecks its own Tread Lock before processing a request. Its
    // method is one-way. Only a later sensor update can confirm a change.
    static AuroraGuard directGuard(IBinder service, AuroraReader.Clock clock) {
        return new AuroraGuard(clock, (step, target) -> sendStep(service, step, target));
    }

    private static boolean sendStep(IBinder service, AuroraGuard.Step step, int target) {
        Parcel request = Parcel.obtain();
        try {
            if (!service.isBinderAlive()) return false;
            request.writeInterfaceToken(action(Machine.AURORA));
            request.writeInt(target);
            return service.transact(step.speed ? 5 : 6, request, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException | RuntimeException failed) {
            return false;
        } finally {
            request.recycle();
        }
    }

    static String observe(IBinder service, Machine machine, int version, String client,
                          ControllerCallback callback, long timeout) throws RemoteException, InterruptedException {
        String action = action(machine);
        if (!supported(machine, version) || !action.equals(service.getInterfaceDescriptor())) {
            return "Unverified interface · skipped";
        }
        if (Thread.interrupted()) throw new InterruptedException();
        String name = version == 2040444 ? null : client;
        IBinder.DeathRecipient death = () -> callback.finish("Stock service disconnected");
        service.linkToDeath(death, 0);
        try {
            if (callback.finished()) return "Reader stopped";
            try {
                if (!registration(service, action, callback, name, true)) return "Registration unsupported";
                callback.registered();
                return callback.await(timeout);
            } finally {
                callback.finish("Check ended");
                registration(service, action, callback, name, false);
            }
        } finally {
            service.unlinkToDeath(death, 0);
        }
    }

    private static boolean registration(IBinder service, String action, IBinder callback,
                                        String name, boolean add) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(action);
            data.writeStrongBinder(callback);
            if (name != null) data.writeString(name);
            if (!service.transact(add ? 1 : 2, data, reply, 0)) return false;
            reply.readException();
            return true;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        if (SERVICE.equals(name)) remote = binder;
        connected.countDown();
    }

    @Override public void onServiceDisconnected(ComponentName name) {
        callback.finish("Stock service disconnected");
        connected.countDown();
    }

    @Override public void onNullBinding(ComponentName name) { onServiceDisconnected(name); }
    @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }
}
