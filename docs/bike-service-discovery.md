# Permanent bike service discovery

## Tread+ (Aurora)

Grupetto identifies Tread+ before using the tablet model or a saved bike
profile. A G700 can advertise both `IAuroraInterface` and `ITreadInterface`.
Only the former belongs to Aurora. Live readings require an explicit
`aurora` or `aurora-refresh` platform. Aurora Refresh USB `317e:a008` alone
allows diagnostics. An FTDI adapter alone cannot identify a Tread+.

* **Automatic** follows the current AfferFree USB owner if one exists.
  Otherwise it tries eligible G700 USB, Affernet, MetricsService and
  compatible installed AfferFree in turn.
* **Prefer AfferFree** tries the compatible installed app first, then the
  built-in readers. A compatible app advertises
  `org.afferfree.AURORA_TELEMETRY` and grants access to Grupetto.

Grupetto releases each subscription before switching providers, retries with
backoff and clears the display on disconnect. The Tread+ path never starts
SensorData, a workout, the automatic overlay or a broadcast.

### Automatic G700 USB handoff

**Open the app only with the belt stopped and the deck clear.** On a confirmed
Aurora G700 with a single matching FTDI adapter (`0403:6015`), Android may ask
for USB access. A foreground launch starts setup automatically. Boot, a report
and an equipment API subscription cannot initiate a takeover.
If you deny USB access, leave the app and reopen it to allow a new prompt.
The same visit never prompts repeatedly for the same adapter.

On Affernet 3.6.2 the app requests a stop of the stock service. Android 13 and
earlier also allow a background process cleanup request. Bound system clients
can keep the port busy. The app requires an exclusive USB claim, leaves any
kernel driver attached and requests that Android restart Affernet after release
if Android accepted the stop. If access fails, look for the USB result and the
fallback provider. Reopen Peloton if its service does not return.

The reader checks framing, checksum, limits, packet sequence and controller
time before accepting a stream. A gap of 750 ms or a frozen clock ends the
connection. The report separates actual speed and grade from their targets.
Diagnostics shows the hardware lock independently of local PIN verification.
Raw diagnostic fields from another reader cannot authorize a command.

After the first successful handoff from Affernet, a verified smart card 107
and motor board 86 can receive one fixed zero-speed request. The app records
the attempt per app and tablet boot before sending. It checks subsequent
target speed, actual speed and motor RPM for zero. A short transfer, missing
confirmation or maintenance reconnect never retries the request.
Use the physical stop for emergencies. Hardware validation is pending.

### Local USB PIN and controls

On a supported direct connection, **Tread+ PIN and controls** manages a
four-digit PIN for this app on this tablet. AfferFree and Grupetto have
separate PINs. With an installed AfferFree USB owner, **Open AfferFree for
PIN and controls** opens its dashboard. No credential or request crosses
between apps. Choose a PIN distinct from Peloton's. The app stores a
verifier outside Android backups and keeps its key in Android Keystore.
Changing the PIN requires the current one. Repeated failures delay further
attempts. Keep the PIN private and out of reports.

* With the belt stopped, incline settled and safety key inserted, the
  keypad opens on the ride console for setup or entry. Cancel to keep
  viewing readings. Reopen **Tread+ PIN and controls** to try again, or
  select **Change local PIN** while locked. Saving a PIN leaves the
  hardware lock unchanged. Unlocking requires a separate PIN entry.
* **Enter PIN to unlock** checks fresh controller status again before the
  request. The app waits for the controller to report an unlocked state.
  An open hardware lock alone never authorizes adjustments.
* An authenticated session refreshes the enabled watchdog while readings
  remain valid. Removing the key or losing the stream revokes control.
  A hardware lock always requires fresh PIN entry. Reconnecting cannot replay
  an unlock. **Lock Tread+** requests a lock at rest. The app also requests
  a lock after 45 seconds at rest or when hidden at rest. Check the hardware
  result on the console. The app cannot confirm a lock after disconnection.
* During an existing steady run, use **−0.1** or **+0.1** under speed
  for a 0.1 mph step, or **−0.5** or **+0.5** under incline for a
  0.5 percentage point step. Confirm the displayed target within
  five seconds. The next fresh packet must still show a runner, key, unlocked
  hardware, enabled detection, normal controls and no warnings or faults.
  Changes at the physical controls cancel an outstanding confirmation. The
  app waits for target feedback and settled readings before another step.

Use the physical controls to start and stop. The local PIN does not modify
your Peloton passcode. No remote client receives the PIN or control authority.

### Reading the diagnostics

On a confirmed Tread+ the app opens **Advanced settings → Diagnostics** without
asking for overlay, Bluetooth or background permissions.

* **Affernet** readings require a verified interface and an advancing
  controller clock on version 2.4.444, 2.4.490, 3.0.1, 3.4.1 or 3.6.2.
  Targets are separate from current values. Speed in mph is provisional.
  The raw unit field can be unset. If the interface is unavailable or the
  stream stops, Grupetto moves to the next reader.
* **MetricsService** requires repeated, complete speed and incline pairs in
  separate updates. A single snapshot at registration is inconclusive. Allow
  up to six seconds for a direct subscription to establish readings. A gap
  of 2.5 seconds or a change of units ends the stream. Each value marked
  **raw** has no unit label. Compare with the console, including its units.
  Without both units the screen shows an update count in place of estimated
  power. No control, lock or safety-key state comes from this feed.

With the belt stopped, tap **Generate Report**. The report reuses the current
subscription, includes the provider and the Affernet outcome, and distinguishes
a one-time snapshot from ongoing readings. A diagnostics-only session can still
check MetricsService for three seconds. Review **Copy details** before sharing.
Report the service versions, whether the update count increases, and how the
values compare with the console. No readings at rest can be inconclusive.

### Local adjustments on supported consoles

**MetricsService and the equipment API are read-only on Tread+.** A separate,
direct stock connection in Grupetto can offer **Adjust speed or incline** on an eligible
console. This is experimental and has only been exercised with synthetic
inputs. Use the physical controls for starting, stopping and emergencies.

The stock option requires a system installation of Affernet 3.0.1 and matching
smart card 107 and motor board 86 status. The app waits for a positive unlock
notification in the current connection. An already unlocked console may never
send one. The app also checks the hardware lock, safety key, runner detection,
actual motion, warnings, active errors, packet integrity and progress. No
reading can change a lock or enable a bypass. The stock service retains its
own Tread Lock check.

Each confirmation permits one 0.1 mph or 0.5 percentage point step within
the controller's limits during a steady run. A changed target, stalled
stream, removed key, disconnected provider or expired confirmation prevents
that step. The stock call is one-way. The app requires target feedback and
settled readings before another step. It never queues or retries a request.
The stock reader leaves PIN handling to Peloton.

The hardware checks, notification timing and physical response still need
controlled bench validation. A Tread+ diagnostics report only needs readings.

## Other controllers

Grupetto checks both `peloton_platform` and `peloton_platform_variant`. A
`flatiron` variant under `titan` selects the read-only FlatIron reader. USB
`317e:a00b` identifies FlatIron even when the variant is unavailable. If the
platform is missing or `unknown`, a dedicated USB ID takes priority over the
tablet model. Denied settings are handled independently.

Standard Tread and FlatIron skip bike service scans and ignore saved bike
profiles. Diagnostics still shows the current reader and lets you generate a
report. The standard Tread report shows the Prism interface (`ITreadInterface`)
and excludes bike service candidates and prior scan results. It does not
register an Aurora listener. The saved bike profile remains available when
returning to a bike.

| Platform | Dedicated USB | Reader |
| --- | --- | --- |
| `caesar` (Row) | `317e:a006` | Diagnostics for the 84-field `ICaesarInterface` callback, including power and stroke rate |
| `phoenix` | `317e:a00d` | Diagnostics for `phoenix.IPhoenixInterface`, two length-prefixed channels and optional array sizes |
| `v3` | `317e:a007` | Identification only |
| `flatiron` | `317e:a00b` | Read-only BikeData snapshot or FlatIron USB ride data |
| `prism`, `prism-l`, `prism-b` | `317e:a004`, `317e:a00e`, `317e:a00f` | Regular Tread telemetry only |

The diagnostic callback check runs only on **Generate Report**. It verifies
the stock component, version and descriptor, registers one listener and then
unregisters it. The caller waits at most 3.5 seconds. Supported Affernet builds
are 2.4.444, 2.4.490, 3.0.1, 3.4.1 and 3.6.2. Phoenix supports the last two.
Other versions get service metadata only. Diagnostic controllers do not
advertise a trainer, start a bike service scan or accept equipment commands.
No raw packets or serial numbers are included in the callback summary.

FlatIron uses the current resistance in the stock snapshot. Direct USB uses
115,200-baud FTDI and requests only category 2, command 0. The reader checks
COBS framing, sequence, acknowledgement, checksum and ranges. It reports raw
watts and interpolates resistance from brake position, with session-local
smoothing. It never asks Android to stop Affernet. The direct path requires a
dedicated USB ID. Prefer AfferFree skips the stock snapshot. Standard Bike+
features such as ERG, motor commands, board calibration and FE-C trainer mode
remain unavailable. Validate readings on hardware before relying on them.

For factory Affernet 2.4.444 the V1 and Tread callback registrations omit
client strings. TreadData accepts complete 68-, 74-, 76- and 79-field layouts.
The first six BikeData fields retain their wire order across the five builds.

## Bike reader selection

Open **Advanced settings → Diagnostics**. **Current service** shows the
reader, its connection status and how it was selected. With automatic
selection, the original Bike tries these sources in order.

1. **Affernet** uses the Bike callback interface.
2. **SensorData** requests cadence, power and resistance from the Bike’s Android sensor service.
3. **MetricsService** listens for power, cadence and manual resistance from Peloton’s workout service.
4. **Installed AfferFree** subscribes to the standalone app’s equipment API.
5. **Built-in AfferFree** runs inside Grupetto and needs no additional APK.

An installed AfferFree service that advertises `org.afferfree.MANAGES_AFFERNET`
may already be reading the port after boot. Grupetto keeps the same order
and tries the highest-priority SensorData service once, without holding or
stopping Affernet. If that attempt fails, Grupetto releases SensorData before
trying MetricsService. Bike+ and Tread skip steps 2 and 3.

MetricsService is read-only. Grupetto waits up to five seconds for a complete
Bike update and moves on if updates stop for six seconds. It never starts or
ends a Peloton workout, controls resistance or calibrates through this service.
If **Generate Report** shows **No callbacks**, try starting a Peloton ride
first. If Grupetto has moved on to AfferFree, choose **Retry automatic**
in Diagnostics while pedaling.

Each reader must deliver live telemetry. Zero watts and zero cadence are valid.
Grupetto advances if a provider is missing, denies access, has an incompatible
interface or stays silent after any applicable retry. The last reader
retries with a delay of up to eight seconds. A new session starts at the top
of the selected list.

AfferFree is an open-source alternative to Affernet, Peloton’s service for
bike data. Choose **Use AfferFree** to start with installed AfferFree and
fall back to the built-in reader. If automatic selection has already switched
to AfferFree, **Prefer AfferFree** keeps that preference for future rides and
**Retry automatic** tries Peloton’s services again.

Confirm with **Switch & restart**. This stops the overlay and trainer control.
Start the overlay again when ready. If you had a manually selected service,
**Restore saved service** returns to it. **Use automatic** clears both the
saved service and the AfferFree preference. Exit model emulation before
changing services.

## G700 and PLTN-ATR tablets

The same tablet can run on an original Bike or a Bike+. Leave service
selection on **Automatic**. Grupetto checks the Android `peloton_platform`
setting once at startup to choose the native reader.

- **`v1`** selects the original Bike readers, including built-in SensorData.
- **`titan`** selects Bike+. With no platform setting, a Titan USB controller
  (`317e:a005`) also identifies a Bike+ before you grant USB access.
- **Blank platform and no recognized USB controller** keeps Bike+ first.
  If that reader never produces a complete sample, Grupetto releases it
  and tries original Bike services. It accepts a connection only after
  receiving valid power, cadence and resistance. A failed USB scan or
  multiple selected controllers do not qualify for this fallback.

The fallback reads telemetry only. It does not stop Affernet, change
resistance or enable calibration. A Bike+ that loses readings during a ride
stays on the Bike+ path. If you prefer AfferFree, Grupetto skips the native
readers and checks for original Bike SensorData under the same conditions.

## Photograph a diagnostic report

While the problem is happening, open **Advanced settings → Diagnostics** and
tap **Generate Report** at the top. Wait for the report, then photograph the
whole screen. Leave the current reader selected. The button works even when
AfferFree, MetricsService or SensorData has paused service scans. No restart is needed.

The report freezes the tablet and build information, platform, reader selection,
USB IDs and access, service checks and recent connection events from this run.
The component check looks for the specific exported SensorData service. The
BIKE filter check also requires its advertised action and category. A null
binding means Android found the service but returned no binder. The MetricsService
row shows the last connection result, permission grant and workout service version,
even after a fallback. **No bike data** means the service sent callbacks without
a Bike update. **Invalid bike data** means a reading was incomplete or out of range.
Generating a Bike report leaves existing connections and USB access unchanged.

**Copy details** puts a text version on the clipboard, including additional
service rows and older events that did not fit in the photo. Nothing is sent
automatically. Close the report and generate another to refresh it.
**Export report** still saves the last service scan as JSON when available.

## Built-in AfferFree

The settings header shows the selected reader and connection status. Both
AfferFree readers can use the original Bike’s internal sensor service.
Grupetto needs no ADB serial permission for this path.

| Equipment | Connection | Readings |
| --- | --- | --- |
| Original Bike (RB1VO, RB1VQ, or a shared G700/PLTN-ATR tablet) | Built-in Android SensorData on supported, unlocked tablets, or a dedicated FTDI adapter (`0403:6001` or `0403:6015`, 19,200 baud) | Cadence, power and manual resistance |
| Bike+ | Titan USB `317e:a005` | Cadence, power and target resistance. Trainer control requires a verified Bike+ and fresh readings. |
| Tread | Prism USB `317e:a004` | Current speed and incline, read-only |

For USB, connect one controller. On tablets without a platform setting, connect
it **before** switching so Grupetto can select the correct Bluetooth profile.
On **Bike+**, leave selection on **Automatic**. If the built-in reader needs
permission, the ride console opens Android’s USB prompt once per app launch.
Allow Grupetto to access the Bike+ controller. Readings start as soon as
the reader connects. You can leave the overlay running throughout setup.
If you dismissed the prompt or started with the overlay alone, tap
**Request USB access** on the first status card or in the overlay.

For other equipment, use **Request USB access** in Diagnostics when prompted.
Grant access only to your equipment or its dedicated adapter. A permitted
adapter takes priority when the reader opens. Tread+ uses the separate [Aurora reader](#tread-aurora).
Row and Phoenix have diagnostics only.
Disconnecting disarms trainer control. Reconnecting never replays a target.

### Releasing Affernet

On some original Bikes, [Peloton Home reconnects to Affernet about every
30 seconds](https://github.com/doudar/AfferFree/issues/3). Each time Android
recreates the service, its startup probe can interrupt SensorData.

When Grupetto manages Affernet for internal sensor readings, it tries to keep
one connection open without registering a callback. It allows two seconds for the
initial probe. SensorData can still work if Android denies that connection.
The last consumer leaving the shared session releases it.

- Direct SensorData has five seconds to produce its first complete reading
  and six seconds between readings. On timeout, Grupetto releases SensorData
  and tries read-only MetricsService while leaving Affernet running. This
  lets Peloton keep displaying cadence, output, resistance and distance.
  The first complete workout reading releases the passive connection. If
  that stream later stalls, Grupetto moves on to AfferFree.
- If MetricsService is unavailable or fails before the first complete reading,
  Grupetto can still release the passive connection, ask Android to stop
  Affernet once and retry the timed-out SensorData reader. It checks
  MetricsService only once per automatic session. Older installed AfferFree
  readers that rely on Grupetto to manage Affernet retain their ten-second
  timeout and share the same one-stop limit.
- Built-in AfferFree retries a missed sensor round. After two consecutive
  failed rounds it releases the passive connection and requests the same
  stop if Grupetto has not already requested it this session.
- [Standalone AfferFree with passive binding](https://github.com/doudar/AfferFree/pull/4)
  handles its own retries. Grupetto clears stale readings on disconnect and
  allows up to 15 seconds for readings to resume on the same subscription.
  Versions that support MetricsService can switch to it when SensorData fails.
  The current service then shows **Installed AfferFree · MetricsService**.

Bike+ and Tread still request a stop before trying either AfferFree reader.
When Android accepts Grupetto’s stop request on Android 13 or earlier,
Grupetto also requests cleanup of that package’s background process.
A protected system process can remain cached after the service has stopped.
Other apps bound to Affernet can keep the service running. If readings time
out, close other apps using the Bike and retry. An administrator can also use
`adb shell am force-stop com.onepeloton.affernetservice` while the Bike is idle.

Automatic selection leaves a working Affernet or SensorData connection alone.
Grupetto pauses service scans while using SensorData, MetricsService or AfferFree.
On supported original Bikes, the USB and SensorData paths in both AfferFree readers
keep the flywheel estimate and
[Grupetto power calibration](grupetto-power-calibration.md#using-afferfree)
available. MetricsService supplies read-only workout values without raw sensor
data, so Grupetto skips calibration even when the readings come through
installed AfferFree. Experimental board setup still requires native Affernet.

### Source and scope

Grupetto adapts the reader, protocol sessions and client API from
[AfferFree 0.3.0](https://github.com/doudar/AfferFree/tree/8f4f61ef6d3467b2c06d8e4e4f74f9370e5c4f40)
under [the MIT license](../app/src/main/assets/licenses/AfferFree.txt).
The private [bound service](../app/src/main/java/org/afferfree/AfferFreeService.kt)
shares one session across all consumers. The embedded reader has no Affernet
bindings, compatibility interfaces, boot receiver, calibration writes or Tread
controls. Grupetto manages provider selection and Affernet shutdown separately.

When standalone AfferFree is absent, a separate [public Binder service](afferfree-provider.md)
lets other apps share this session, including the active native or SensorData reader.
The hardware service remains private.

The installed client uses `org.afferfree.client.EQUIPMENT` (0.3.0) or the
earlier `org.afferfree.client.USB` action (0.2.1). Grupetto ignores AfferFree’s
compatibility actions during Affernet selection and manual probes.

## Discover an installed service

Diagnostics automatically scans once when you open it with a native reader
or a manually selected service. Discovery is available on unrecognized tablets
too. **Cancel scan** or leaving the page stops a scan and saves a partial
report. Reopen Diagnostics to scan again. Each compatible service
appears with a sample of power, cadence and resistance. **In use** marks the
current connection. Its sample comes from the existing reader, so the scan
doesn’t open a second connection to it. Expand **Scan details** for individual
results, skipped services and notes.

The scanner inventories installed Android services and their manifest actions,
permissions, enabled/exported state, process, package version and system-app status.
With the optional developer grants below it also records active service processes,
binding actions and client identities. It reads APK manifests as resources without
loading another application's code. Unknown package/model names are not excluded.

It prioritizes known actions, then relevant or currently running accessible services.
It binds explicit components and reads their Binder descriptor before invoking a
telemetry adapter. Up to 24 endpoints are probed within a 45-second probing budget;
the passive inventory is capped at 10,000 services. Limits and unavailable metadata
are recorded in the report. Disabled, nonexported and permission-blocked services
remain in the inventory but are not bound. Services outside the candidate selection
remain in the report, even when their interface was not probed.

## Supported contracts

| Contract | Identification | Telemetry |
| --- | --- | --- |
| Affernet original Bike | `com.onepeloton.affernetservice.IV1Interface` Binder descriptor | Existing callback reader, with a separate discovery client name |
| Affernet Bike+ | `com.onepeloton.affernetservice.IBikeInterface` Binder descriptor | Existing read-only BikeData polling |
| Legacy SensorData | `android.os.IMessenger` descriptor **and** `android.intent.action.peloton.SensorData` action | Existing cadence, power and resistance request whitelist |

Affernet descriptors can be recognized under different packages and binding actions.
`IMessenger` alone is not evidence of the SensorData protocol. Discovery does not
copy alternative manifest categories into the bind intent.
SensorData always receives only the `com.peloton.sensor.category.BIKE` category;
advertised `FAKE_DATA` and `AURORA` categories are retained in the report but never
sent to select a sensor mode. Unknown descriptors
receive no guessed application transactions. Binder descriptor lookup uses a bounded
worker because a stalled native Binder call cannot be interrupted by coroutine
cancellation. Known telemetry calls use the existing adapters.

A compatible result requires a complete, plausible sample of watts, cadence and
resistance. Zero cadence/power is valid. A binder that returns no telemetry is not
offered as a connection. SensorData is skipped if an enabled Affernet provider is
advertised, including inaccessible providers; an identified Affernet binder also
prevents subsequent SensorData probes. The scanner does not stop vendor services
or claim that Android bindings prove ownership of the UART.

Choose **Use service** on a verified result, then **Switch & restart** to save its
component, action, categories and protocol. Grupetto stops its transmitters and
restarts. Subsequent launches check the service interface again before reading.
If the service changes or becomes unavailable, choose **Use automatic** to
restore automatic selection.
The selection works without a recognized tablet model. Known Tread/Tread+/Row
platforms cannot be reclassified as bikes just because Affernet exposes a bike binder.

Discovered connections provide telemetry only. They do not enable motor control,
tablet calibration overrides, sensor-board writes or pedal calibration collection.
These restrictions apply to manually selected discovery results. Choosing
The same calibration rules apply whether you choose **Use AfferFree** or reach it automatically.

## Diagnostic reports

Every scan saves `latest.json`, including scans that find no supported interface or
are cancelled. The passive inventory is saved before interface probing, and updated
after each result. Writes are atomic. Each new scan replaces the previous report.
Reports contain device/software identification, permission grants, service metadata,
Binder descriptors, verified samples, outcomes and scan limitations. Intent extras,
full system logs, bike serial numbers and unrelated application content are excluded.
Reports remain on the device; no upload occurs.

Once the scan ends, **Export report** opens Android’s document picker. Choose
a filename and destination, or cancel to keep the results on screen without
creating a copy. While scanning is paused for AfferFree or model emulation,
**Export last report** saves a copy of the previous scan if available. On
devices that allow access to external app storage, you can also use ADB.

```powershell
adb pull /sdcard/Android/data/com.spop.poverlay/files/service-discovery/latest.json
```

Internal app storage is used if external app storage is unavailable. On a debug build,
that fallback can be read with `adb exec-out run-as com.spop.poverlay cat files/service-discovery/latest.json`.
The report remains available after reopening Grupetto. Reopen Diagnostics to refresh
the interactive results or verify an endpoint before selecting it.

## OpenPelo / ADB provisioning

The app declares `QUERY_ALL_PACKAGES` for broad installed-service visibility. It is
a normal install-time permission on Android 11+, not a developer runtime grant.
Service access permissions still apply. If visibility is restricted, the report
identifies the limitation.

The following optional grants enable active service/client diagnostics on the tested
Peloton Android 11 firmware:

```powershell
adb shell pm grant com.spop.poverlay android.permission.DUMP
adb shell pm grant com.spop.poverlay android.permission.PACKAGE_USAGE_STATS
adb shell appops set com.spop.poverlay GET_USAGE_STATS allow
```

Existing serial-error logging can additionally use
`adb shell pm grant com.spop.poverlay android.permission.READ_LOGS`.
The permanent discovery report does not collect logcat. Missing grants reduce the
available diagnostics; installed-service discovery still runs. Grupetto never grants
these privileges itself, and OpenPelo's install flags alone should not be assumed
to provision them. No OpenPelo source changes are included here.

## Validation

JVM tests cover protocol recognition, generic Messenger rejection, unknown active
services, candidate ordering, inaccessible Affernet fallback, sample validation,
non-bike platform exclusion and filtered connection metadata.

Android tests use a separate fixture APK with unfamiliar service/action names. They
exercise real manifest discovery, Affernet V1/Bike+ Binder reads, unknown-interface
handling without telemetry calls, saved selection/restoration, changed-descriptor
rejection, report export and cancellation. Additional tests exercise service
handoff order, interrupted streams, cancellation, stale callbacks and combined
or reordered SensorData replies. Fixtures do not access bike hardware.
