# Bind to Grupetto with an AfferFree client

Grupetto provides the [AfferFree 0.3.0 Binder interface](../app/src/main/aidl/org/afferfree/client/IAfferFree.aidl) when Android cannot resolve either supported standalone AfferFree service. A compatible standalone installation has priority even when its sensor has gone offline. The original AfferFree APK and Grupetto can be installed in either order.

## Find the service

Use the [AfferFree client AAR](https://github.com/doudar/AfferFree/blob/main/docs/CLIENT.md). Its default intents target `org.afferfree`. To opt into the fallback, add these entries to the client manifest and merge the package names with any existing `<queries>` block.

```xml
<uses-permission android:name="com.spop.poverlay.permission.AFFERFREE" />
<queries>
    <package android:name="org.afferfree" />
    <package android:name="com.spop.poverlay" />
</queries>
```

The AAR already requests standalone's `org.afferfree.permission.BIKE`. Grupetto defines its own normal read permission so the two apps can be signed and installed independently. Any app declaring that read permission can access live metrics.

Install the provider before the client when possible. On Android 16, a normal permission declared by a provider installed later can remain ungranted. Updating or reinstalling the client in place after installing the provider restores access. This also applies to Grupetto itself when it is a client of standalone AfferFree.

With the [optional client helper](https://github.com/doudar/AfferFree/pull/2), choose an intent before binding. Keep the same `ServiceConnection`, `IAfferFree.Stub.asInterface(binder)` and `IMetricsListener` as in the standalone client.

```kotlin
val intent = GrupettoFallback.findEquipment(context) ?: return false
return context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
```

For the original 0.3.0 AAR, the equivalent package selection is

```kotlin
fun equipmentIntent(context: Context): Intent? {
    val candidates = listOf(
        AfferFree.intent(),
        AfferFree.usbIntent(),
        AfferFree.intent().setPackage("com.spop.poverlay")
    )
    val target = candidates.firstOrNull {
        context.packageManager.resolveService(it, 0)?.serviceInfo?.exported == true
    } ?: return null
    val permission = if (target.`package` == "com.spop.poverlay")
        "com.spop.poverlay.permission.AFFERFREE" else "org.afferfree.permission.BIKE"
    return target.takeIf { context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED }
}
```

Only the equipment action shares the whole session. Use `GrupettoFallback.findUsb(context)` for direct USB only. The `org.afferfree.client.USB` and legacy `org.afferfree.client.IAfferFree` actions never send SensorData or native readings.

## What clients receive

Binding shares Grupetto's [current sensor selection](bike-service-discovery.md), including a saved provider or the **Use AfferFree** preference. The first consumer can start the session. A new client joining a ride leaves the current provider, overlay, recording and other transports running. The last consumer releasing the session lets the reader shut down. Demo and preview modes never publish simulated data.

| `SOURCE` | Readings | Maximum age |
| --- | --- | --- |
| `usb` | Built-in AfferFree using direct USB | 500 ms |
| `sensor_data` | Original Bike SensorData, including the built-in serial path | 1,000 ms |
| `metrics_service` | Original Bike workout metrics or current Tread+ speed and incline | 2,500 ms |
| `grupetto_native` | Grupetto's native Affernet connection | 500 ms |
| `aurora_usb` | Tread+ G700 controller status, current readings and targets | 750 ms |
| `aurora_stock` | Read-only Tread+ via the stock Aurora callback | 2,500 ms |

Each update represents one complete reading. Bike metrics include watts, cadence and actual resistance. Bike+ also reports target resistance and, when available, motor position in reported counts. Check for `MOTOR_POSITION` before reading it. The built-in reader preserves the hardware sample time. Titan 5.11 can also supply raw driver and load-cell IDs, power mode, target watts and the separate floating-point power-follow resistance. Fresh external power takes priority over bike watts. Tread speed is in mph and grade is a percentage. Check for optional fields before using them. A zero measurement can be valid.

Use `subscribe` for new readings and `getLatest()` for a snapshot. Check `AfferFree.isFresh` at the point of use. A null snapshot means the reading has expired or the reader is offline. Check `getConnectionError()` for status. Clear local values on `onDisconnected()` and always unsubscribe and unbind when finished.

Android can still list the Grupetto component when standalone is installed. Grupetto checks at bind time and monitors package changes while bound. It declines new connections and clears existing readings, subscriptions and resistance requests when standalone appears.

When standalone takes over, every subscribed listener receives `onDisconnected()`, even before the first reading or after an earlier sensor disconnect. Check for standalone on that callback. If it now resolves, unbind and repeat discovery. A sensor disconnect alone can resolve on the same subscription.

Also unbind and repeat discovery after an AfferFree package change, null binding or binding death. Handle `SecurityException` if access changes between discovery and binding.

On supported original Prism controllers, the built-in reader reports `TREAD_HEALTH` independently of `TREAD_LOCKED`. A missing lock value means unknown. Optional event and watchdog counters require checked, matching 2.50 or 2.74 firmware. The L/B products use a separate layout. Tread+ readings use the equipment API only.

When `MACHINE=tread_plus` and `SOURCE=aurora_stock`, `SPEED_RAW` and `GRADE_RAW` are current readings. `TARGET_SPEED_RAW` and `TARGET_GRADE_RAW` are targets. Values are in tenths. The clock in `CONTROLLER_TIME` is only comparable within a session. Use `RECEIVED_MS` to expire cached data. Preserve `STOCK_VERSION` and `SPEED_UNIT_RAW` for diagnostics. `SPEED_UNIT_CONFIRMED` is false. Speed in mph is provisional even when the raw unit is zero. Power on the diagnostic screen is estimated. The stock callback supplies no measured watts or safety state on this API. USB-only clients receive no Aurora data. Grupetto never republishes an installed AfferFree subscription.

With `SOURCE=aurora_usb`, speed and grade use the same current and target fields in tenths. There is no stock version or unit flag. The packet counter `AURORA_COUNT` advances modulo 65,536 even when the controller clock repeats. The raw key, stop, runner, watchdog, fault and motor RPM fields are diagnostic observations. They cannot authorize control. Equipment API calls cannot initiate USB takeover, adjust speed, change incline or stop the Tread+.

For `MACHINE=tread_plus` and `SOURCE=metrics_service`, read `METRICS_SPEED` and `METRICS_INCLINE` as doubles in the original scale. `METRICS_SPEED_UNIT` and `METRICS_INCLINE_UNIT` contain the recognized units or empty strings. `SPEED_MPH` and `GRADE_PERCENT` are optional and require the corresponding label. Check for each key before use. An unlabeled value must stay raw. `METRICS_UPDATES` counts complete pairs within the subscription. The stream begins publishing after repeated updates and expires from `RECEIVED_MS`. It carries no targets, hardware clock, measured power, lock or key state.

## Bike+ resistance

An app requesting Bike+ resistance must also declare the following dangerous permission and request it from the rider at runtime.

```xml
<uses-permission android:name="com.spop.poverlay.permission.CONTROL_BIKE_RESISTANCE" />
```

Wait for a fresh Bike+ reading on an active subscription, then call `setResistance(percent)` with a value from 0 through 100 on a worker thread. An accepted request sets a target in Grupetto's trainer controller. The existing rate limits, knob override, acknowledgement and stale-data checks still apply. Watch the reported readings for the actual change.

A competing controller, active local workout, read-only discovered service or stale reading can cause `IllegalStateException`. Handle `SecurityException` for missing permission and `IllegalArgumentException` for invalid values. Losing the controlling subscription releases its target. Reconnects never replay commands.

Grupetto rejects target power, motor positioning, homing, calibration and all Tread commands with `UnsupportedOperationException`. Original Bike resistance remains manual. The private USB reader and its permission requests stay inside Grupetto.
