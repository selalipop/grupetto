 <h1>grupetto: workout data for Gen 2 Peloton Bikes <img width="60" align="left" alt="Dougmeister" src="https://user-images.githubusercontent.com/17497673/192138426-4d96996a-738e-43a2-895e-4204ca11ed6d.png">
</h1>

&nbsp;

**grupetto** is an app that creates a system-wide overlay with live statistics about your ride, and transmits the metrics as a BLE power meter.

<p align="center">
<img width="500" alt="Grupetto Overlay Demo" src="grupetto_v2.gif">
</p>

You can use it to watch media from sources like Netflix and Youtube while viewing your current 
*power output, cadence, resistance, and speed.*

**Supported hardware:** Peloton Bike (Gen 1), Bike+ (Gen 2), G700 CrossTrainer, and Peloton Tread (broadcasts FTMS Treadmill Data `0x2ACD` &mdash; speed and incline)

In the default connection mode, Peloton's `peloton_platform` setting identifies a
Tread (`prism` or a `prism-` variant). The tablet model alone is not sufficient.
On a detected Tread, both overlay sizes show speed and incline, with speed selected
for the graph by default. Bike power, cadence, resistance, and cycling calorie
estimates remain on the bike display. With no platform setting, dedicated USB
controller IDs take precedence over shared tablet models.

**Tread+ (Aurora) has experimental live readings.** Keep the belt
stopped and the deck clear before opening Grupetto. On a confirmed G700,
[USB setup](docs/bike-service-discovery.md#automatic-g700-usb-handoff) starts
automatically and can request a belt stop. Grant Android access to the equipment
adapter if asked. In **Diagnostics**, look for the reader name and live speed
and incline. Affernet and MetricsService remain available as fallbacks. An increasing **Updates** count with **raw**
values means the service supplied no units for those values. Compare them with
the console. With the belt stopped, tap **Generate Report** and review the
[Tread+ report](docs/bike-service-discovery.md#tread-aurora). MetricsService
supplies readings only. [Local USB PIN and controls](docs/bike-service-discovery.md#local-usb-pin-and-controls)
are available to the direct USB owner. Supported [stock connections](docs/bike-service-discovery.md#local-adjustments-on-supported-consoles)
retain their own lock checks. Each adjustment requires confirmation during
an existing run. Hardware validation is pending.

**Row (Caesar) and Phoenix** have [read-only diagnostics](docs/bike-service-discovery.md#other-controllers).
**FlatIron** has experimental cadence, power and resistance readings through
Affernet, a compatible AfferFree service or the built-in USB reader. It has no
motor control or calibration support. These paths still need hardware testing.

The Tread connection reads telemetry only; it does not control belt speed or incline.

**Automatic sensor connections**

On an original Bike, Grupetto tries Affernet, SensorData, MetricsService,
installed AfferFree and built-in AfferFree in that order. If SensorData
times out during a Peloton ride, Grupetto checks for live workout readings
from MetricsService before asking Android to stop Affernet. Both AfferFree
readers can use the Bike’s internal sensors without an FTDI adapter.

On Bike+, leave automatic selection on. If built-in AfferFree needs USB
access, Android asks you to allow Grupetto to use the Bike+ controller.
Allow access and readings start automatically. If you dismissed the prompt,
tap **Request USB access** in the ride console or overlay to try again.

Open **Advanced settings → Diagnostics** to see the current service and
connection status. **Use AfferFree** switches to an open-source alternative
to Affernet, Peloton’s service for bike data. On the original Bike, the reader
keeps Affernet connected without requesting data and can ask Android to stop
it if readings fail. Diagnostics pauses service scans while SensorData,
MetricsService or AfferFree is in use. **Export report** opens Android’s file picker. See
[connection details and troubleshooting](docs/bike-service-discovery.md#built-in-afferfree).

When standalone AfferFree is unavailable, other Android apps can
[bind to Grupetto](docs/afferfree-provider.md) for live equipment metrics and
request Bike+ resistance with the rider's permission.

***Note: This project is wholly unaffiliated with Peloton. Please do not approach them for support
with this app. It relies on undocumented interfaces that are subject to change with any update.***

For developers: When forking this project, be sure to update
the [ReleaseChecker](app/src/main/java/com/spop/poverlay/releases/ReleaseChecker.kt) to point to
your repository

---

- [Installation](#installation)
- [Usage](#usage)
- [Implementation](#implementation)
  - [Getting access to sensor data](#getting-access-to-sensor-data)
    - [Exploring SerialPort](#exploring-serialport)
    - [Establishing system service connection](#establishing-system-service-connection)
  - [Android App Architecture](#android-app-architecture)
  - [Other hardware](#other-hardware)
- [Reporting Issues](#reporting-issues)
- [Unimplemented features](#unimplemented-features)
- [What's with the name?](#whats-with-the-name)

# Installation

grupetto must be side-loaded onto the Peloton, The easiest way is to use [OpenPelo](https://github.com/doudar/openpelo). You can either watch [this video](https://www.youtube.com/watch?v=Q5XIlXqa0Cg) , or follow the steps below to learn how to
sideload an APK.
1. Enable USB debugging on your Peloton:
   - Make sure your bike sensor cable is connected to the Peloton Tablet.
   - Go to Settings, system menu and perform a Firmware Reset.
   - Select your language on the setup screen, but don't go any further. 
   - Go to Settings.
   - Go to Device Preferences.
   - Tap 7 times on Build Number to enable Developer Options.
   - Go back to Settings.
   - Go To Developer Options.
   - Enable USB debugging.
   - Disable Verify apps over USB.
   - Enable Gabeldorsche (if availiable).
   - Plug your computer into the Peloton using a micro USB-B cable.  
   - Select "always allow this computer" and allow USB debugging. 
2. Run OpenPelo:
   - Double-click the downloaded executable.
   - The installer will automatically check for your device.
   - Wait for the "✅ Device connected" status.
   - Select the apps you want to install by checking the boxes (grupetto is one of the options).
   - Click "Install Selected Apps" and wait for the installation to complete.

After following those steps, the APK for grupetto can be found on the Releases tab above.

**Updating from Grupetto.** After your ride, open **About & updates** (highlighted as **New Version Available** when an update is available). Tap **Download update**, then **Install update**. If Android asks, allow Grupetto to install apps, return to Grupetto, and tap **Install update** again. Confirm the update in Android. For versions without this button, use OpenPelo to install the first updater-enabled release.

# Usage

- Open **Advanced settings → Appearance** to turn on [Greyscale](https://github.com/doudar/grupetto/issues/136)
  for Grupetto's settings and ride display. **Overlay transparency** fades the floating
  metrics and shift buttons from 0% to 70% in 5% steps. Both settings take effect
  immediately and are saved for your next ride. Compare [color](docs/appearance/colour-25.png)
  and [greyscale](docs/appearance/greyscale-25.png) at 25% transparency.
- On a connected Bike+ or G700 CrossTrainer, **Modes & tuning** provides ERG
  (25–1000 W), Sim, and Manual with a light selected-mode button. ERG has gain
  and watts-per-shift controls; Sim has incline, incline sensitivity, and
  resistance per shift; Manual has resistance and resistance per shift.
  Tall **− / +** shifters stay fixed at the bottom left and right in overlay
  mode, changing target watts in ERG and resistance in Sim/Manual. The
  **Shifters** tab has a visibility checkbox and a shared position slider that
  moves each button inward by up to 1/8 of the screen width. Settings hide
  them except for a temporary preview while moving that slider. Bluetooth
  and DirCon FTMS commands automatically update the mode and target, with an
  **External control** flag identifying the active transport. Original Bike
  and Tread remain read-only.
  The ERG/motor work builds on [dwj300's PR #50](https://github.com/doudar/grupetto/pull/50).
- Settings show live metrics and connection status in a compact dashboard, with
  dialogs for connections, **External Sensors**, and bike control. Sensor lists
  use pages instead of scrolling. External Sensors includes heart-rate monitors,
  HR zones, and Bluetooth Cycling Power meters; HR and power can connect together.
- A selected external power meter supplies watts for the overlay, broadcasts,
  and ERG. A small **Peloton … W** comparison appears below external watts in
  both overlay sizes. Missing data falls back to built-in power after three
  seconds. Changing or losing the power source stops ERG until explicitly
  restarted. Cadence, resistance, and speed remain supplied by the bike.
- Developer menu: tap the version label at the bottom left **five times**, with
  no more than two seconds between taps. Select Bike, Bike+, CrossTrainer, or
  Tread to restart into emulation. **Use detected hardware** restores normal
  operation. Emulation persists until changed, displays a banner and **DEMO**
  on the overlay, uses simulated sensors/motor commands, and disables broadcasts.
  Its configuration preferences are separate from normal settings.

See [Bike control implementation and validation](docs/bike-control.md) for protocol
details, Sim behavior, limits, and hardware validation still needed.

- Bikes can optionally broadcast power, speed/cadence, and heart rate over ANT+
  in addition to BLE and DirCon. Enable **ANT+** in settings on a tablet with
  ANT Radio Service installed and a compatible radio. Pair device **1** for power,
  **2** for speed/cadence, and **3** for heart rate. The cycling ANT+ option is
  hidden on detected Treads; their BLE speed/incline support is unchanged.
- On **Bike+**, the same **ANT+ sensors & trainer** switch also enables FE-C.
  This includes G700 and PLTN-ATR tablets when Grupetto detects Titan from
  the platform setting or, if that setting is blank, over USB.
  Pair **indoor trainer 4** on your head unit to set target watts (25–1000 W),
  resistance (0–100%), or simulated grade. Turning ANT+ off releases trainer control.
- Turn on **Start with the tablet** under **Advanced settings → Overlay & startup**
  to launch Grupetto on boot. This requires permission to draw over other apps.
  For automatic heart-rate reconnection after boot, allow background location
  when Android requests it and keep the saved monitor nearby.
- Heart-rate values and graph segments use the configured five zone colors.
  Default boundaries are 108, 126, 144, and 162 bpm; adjust them in heart-rate
  settings for your own zones.

- When first run, grupetto will ask for permission to draw over other apps. This permission is
  required for the app to function.

<p align="center">
<img width="639" alt="Permissions Screenshot" src="https://user-images.githubusercontent.com/17497673/192136649-ebbda631-c5d6-4233-a8d0-b7573a8d8250.png">
</p>

- The overlay starts expanded on first use. It remembers the edge, position, and minimized or
  expanded state you last chose, including after an idle restart.

- **Status chip** is off by default. Turn it on under **Show on the overlay** to see connection
  status alongside your metrics. The chip moves, minimizes and hides with the overlay.
  In **Advanced settings → Overlay & startup**, choose the overall badge, equipment status,
  Bluetooth, Wi-Fi (DirCon), ANT+ on supported bikes, connected app counts and heart rate.
  Hiding an indicator leaves the connection and the main heart-rate card unchanged.

- Hold the power graph to shrink it. Drag the overlay to position it.

<p align="center">
<img width="400" alt="Example of Dragging Overlay" src="https://user-images.githubusercontent.com/17497673/192136764-2f351135-366c-467d-a78d-b5f15de93aee.gif">
</p>

- Drag the minimized bar to reposition it. Slide it along the top or bottom, drag it across half the
  screen to switch between those edges, or drag it to a side to dock it as a column. Tap the bar
  to expand it. On a side column, tap the expand arrow.

<p align="center">

<img width="270" alt="Minimized Mode Gif" src="https://user-images.githubusercontent.com/17497673/192137812-ae7a4d4d-aa31-4220-90cf-9fe3f9a16ed4.gif">

<img width="270" alt="Minimized Mode Static" src="https://user-images.githubusercontent.com/17497673/192137073-55c4ee53-0897-478e-9e20-18bdf08f2018.png">
</p>

- The timer starts when you move. Tap it to pause or resume and hold it to reset. **Timer when minimized**
  under **Show on the overlay** controls its visibility. To keep the timer running when you
  stop moving, turn off **Auto-pause timer** under **Advanced settings → Overlay & startup**.

<p align="center">
<img width="270" alt="Shows Timer Operation" src="https://user-images.githubusercontent.com/17497673/192137306-66e1d0c9-12a5-49d3-8b2b-6fc2ee4c8d61.gif">
</p>

# Implementation

## Getting access to sensor data

### Exploring SerialPort

This project was greatly helped by the work done by @ihaque on the Pelomon
project: https://ihaque.org/tag/pelomon.html

My initial attempt was to directly interface with the serial port via the SerialPort API (which
would rely on reflection). But the OS is locked down quite extensively, and there was no clear way
for a non-system app to access the serial port directly. Additionally there is no (known) way to get
a system application onto the bike, which heavily limits our options, as many permissions used
internally are marked as system level permissions.

I explored trying to leverage the built-in updater services, but it seems unlikely that there is no
verification of installed packages, and they are also likely behind similar system level permissions
to the serial port.

### Establishing system service connection

After establishing the direct-access method was a non-starter, there I pulled APKs from my
production Generation 2 bike and decompiled them via JADX. They were heavily obfuscated, but using
the Pelomon project as a reference, I was able to track down an internal system service that
provides communication with a Generation 2 bike.

By leveraging that system service, we're able to "leapfrog" the restriction on direct access, since
technically the internal system service is accessing the Serial Port, not our application.

This also provides an ergonomic interface to build against (all the serial port resource handling is
done for us), but _drastically_ increases the odds of this being broken by an update.

---

I also explored a backup approach by using reflection to instantiate internal classes and manipulate
their APIs, but it's a much tricker approach since we're running any code found under the current
app's UID (meaning anything that was locked off to system-apps

## Android App Architecture

Grupetto is an example of implementing a system service with a rich UI. Jetpack Compose was
leveraged for rapid iteration.

A service acts as a `LifecycleOwner` to provide the scaffolding Compose expects outside of a normal
activity (see LifecycleEnabledService.kt)

Due to the nature of this project relying on an undocumented interface that may break without
notice, effort that has been put into organization of the composables themselves is somewhat
limited, and I would not use them as a reference for what a well-built Compose app looks like

However, the patterns used to provide them with data are generally sound, and could be used as a
reference for how a Service can provide data for a complex UI

## Other hardware

The app is intentionally designed to not necessarily rely on data from the Peloton. The app could be
expanded to support other tablets and sensor sources, such as ANT+ power meters.

# Reporting Issues

Please do not approach Peloton with issues related to this. They have no duty to support a reverse
engineered service.

Please use the Github issue tab, and mention which version of the OS you're running if possible (
this is displayed at the bottom of screen before the overlay is started)

# Unimplemented features

I've limited this project's scope due to the fact it could easily be broken by an update.

Features I would consider out-of-scope are mostly related to workout session tracking, and
interfacing directly with other apps.

# What's with the name?

https://en.wikipedia.org/wiki/Autobus_(cycling)
