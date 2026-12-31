# DirCon audit for issue #121

The [rider's update](https://github.com/doudar/grupetto/issues/121#issuecomment-8260548174) concerns a G700 running Android 13 with a Titan Bike+, Grupetto v0.0.93 (build 95), and a custom OpenRadlr v0.6.0 build. The rider received live readings over AfferFree, saw two startup crashes of `OutboundTransportService`, and could not reach TCP 8081. The update contains no exception trace or failed FTMS exchange. The precise cause on that tablet remains open.

Grupetto already routes Titan FTMS commands to the shared Bike+ controller. The G700 exclusion in [GrupettoApplication](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/GrupettoApplication.kt#L76-L77) applies to the exported AfferFree Binder. Binding to that provider alone does not start the network listener. This patch leaves that permission boundary and the physical motor safeguards intact.

## Findings in build 95

| Priority | Trigger and observed behavior | Proposed change |
| --- | --- | --- |
| High | [BLE setup](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/ble/BleServer.kt#L788-L866) gated TCP startup and the available services on successful Android GATT callbacks. A [late callback](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/ble/BleServer.kt#L1548-L1571) could discard the remaining queue. A failed Bluetooth restart stopped the shared transmitter. | Start TCP independently. Build the model's full service list once, feed both transports from one sensor job, and use the registered subset only for BLE. Ignore mismatched late callbacks. |
| High | [Discovery setup](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/dircon/DirConMdnsAdvertiser.kt#L8-L14) crashed on a missing Android discovery manager. A synchronous registration error [closed an already bound socket](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/dircon/DirConServer.kt#L64-L104). Both failures reproduced with test doubles. | Treat mDNS as optional. Direct connections work even when local discovery fails. A port conflict still fails visibly. |
| High, plausible crash path | The app caught rejected service launches, but [foreground promotion](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/OutboundTransportService.kt#L127-L204) could itself throw under [Android's foreground-service rules](https://developer.android.com/develop/background-work/services/fgs/launch). | Handle permission and start restrictions at both points, log the cause under `OutboundTransport`, and avoid stopping a pending launch when the overlay takes over. A denied promotion cannot provide background priority. |
| High | A [strap connection change](https://github.com/doudar/grupetto/blob/8a10545e/app/src/main/java/com/spop/poverlay/ble/BleServer.kt#L1061-L1079) disconnected every TCP client in mixed mode. A stalled TCP reader could block all sensor publishing while the BLE monitor was held. | Keep the standard heart-rate relay discoverable across strap changes. Give each session an ordered 64-frame buffer. A full queue closes that session and releases its controller. |
| Medium | The mDNS list claimed cycling services on Tread. Passive machines exposed a control point that accepted Request Control even with zero target flags. The device name and serial were initially empty. | Derive discovery from the network service list, expose trainer commands only for capable equipment, and initialize identity before the first sample. Keep the proprietary watch input BLE-only. |
| Medium | Indications carried a separate property bit, invalid subscriptions were acknowledged, and malformed discovery payloads stayed buffered indefinitely. | Map indications to TCP notifications, validate subscriptions, and discard only the malformed session. See the [DirCon protocol reference](https://github.com/elfrances/wahoo-fitness-tnp). |

## Network capability matrix after the patch

| Equipment | Measurements | Network control |
| --- | --- | --- |
| Bike+ including confirmed Titan G700 | Indoor Bike Data `2AD2` with speed, cadence, whole resistance levels, watts and optional heart rate. Cycling Power `2A63` and Cycling Speed and Cadence `2A5B` share wheel/crank counters. | Request Control, Start/Resume, Stop/Pause, Reset, resistance, ERG and simulation. Target flags `0x200C`. Power range 25–1000 W. Resistance targets use tenths, 0–1000 in steps of 10. |
| Original Bike, FlatIron, read-only bike sources | Same bike measurements as available from the reader | No network control point or target bits. A G700 without a confirmed platform exposes targets only while a supported Bike+ writer is selected. Rediscover after reader selection. |
| Tread (Prism) | Treadmill Data `2ACD` with speed, incline and ramp angle | No trainer targets or cycling services |
| Tread+ (Aurora), Row and other diagnostic-only machines | Local diagnostics | No broadcast under the existing hardware policy |

All broadcasting models offer Device Information, Training Status and the heart-rate relay `2A37`. Heart-rate samples require a live source. Metrics follow the existing one-second publisher and its freshness rules. DirCon takes trainer commands from clients. It does not accept arbitrary sensor injections. The TCP listener also accepts LAN connections, so use a trusted network.

## OpenRadlr integration

[Upstream v0.6.0](https://github.com/Lethonium/OpenRadlr/tree/v0.6.0) documents native Bluetooth. A same-tablet build needs a DirCon TCP client or adapter. The reporter's custom AfferFree implementation was unavailable for testing. The [published FTMS reader](https://github.com/Lethonium/OpenRadlr/blob/v0.6.0/client/public/js/ble/ftms.js#L38-L62) skips two bytes for resistance. A client that needs this value must decode the signed little-endian field when flag bit 5 is set. [OpenRadlr's trainer logic](https://github.com/Lethonium/OpenRadlr/blob/v0.6.0/client/public/js/ble/devices.js#L156-L193) looks for a control point and attempts to take control when present.

1. Open Grupetto, enable **Network / DirCon**, and wait for the network status to show **On · DirCon**. Connect to `127.0.0.1:8081` over binary TCP. No Bluetooth pairing or mDNS lookup is needed for loopback.
2. Discover `1826`, read `2ACC`, and subscribe to `2AD2`. On Titan subscribe to the control point `2AD9` and machine status `2ADA`. Enable notifications with a single byte `01`.
3. For a trainer session with fresh readings, use Request Control and Start/Resume on the same connection before targets. Match the sequenced DirCon write acknowledgement separately from the asynchronous FTMS result `80 <opcode> <result>` on `2AD9`. Either message can arrive first. Only result `01` indicates acceptance. Result `04` can indicate missing or stale samples. Result `05` indicates control is not permitted.
4. Terrain uses opcode `11` with signed wind in 0.001 m/s, signed grade in 0.01%, then rolling and wind resistance coefficients. On disconnect or status `FF`, reacquire control before sending a new target. See [bike control](bike-control.md).

## Read-only check for the reporter

With Grupetto running on the G700 and live readings visible, try the following from a computer connected to that tablet over ADB. Repeat after switching to OpenRadlr. The probe discovers services and subscribes to three bike measurements for four seconds. It sends no trainer writes.

```sh
adb shell 'dumpsys activity services com.spop.poverlay | grep -E "OutboundTransportService|OverlayService|isForeground"'
adb shell '(echo AQEBAAAAAQUCAAARAAAq0gAAEACAAACAX5s0+wEBBQMAABEAACpjAAAQAIAAAIBfmzT7AQEFBAAAEQAAKlsAABAAgAAAgF+bNPsB | base64 -d; sleep 4) | toybox nc -w 2 -q 1 127.0.0.1 8081 | od -t x1'
adb logcat -b crash -d -t 150
```

A successful probe begins with `01 01 01 00`. Look for three `01 05` replies and then repeated `01 06` notifications for `2A D2`, `2A 63`, and `2A 5B`. A refusal occurs before any FTMS command. If the tablet lacks these shell tools, report the tool error separately. For a crash, retain the relevant `com.spop.poverlay` exception and nested `Caused by` lines. Omit unrelated logs and personal data.

## Validation

- The original 818 JVM tests passed on [8a10545e](https://github.com/doudar/grupetto/commit/8a10545e). New checks reproduced the discovery failures, GATT callback and reconnect issues, protocol mismatches, and the blocked sender. With the patch all 832 JVM tests passed. The stalled-reader test previously exceeded four seconds and completed in 0.105 s on the final run.
- Eleven Android checks passed on an API 36 emulator using real sockets, Android GATT objects, synthetic readings and fake equipment. The Titan fixture delivered 220 W, 84 rpm and resistance 40. It accepted a 55-level target, 125 W ERG and +2.50% grade, denied a competing controller and released control on disconnect. Other cases covered heart-rate arrival and loss, passive Bike and Tread, and model-specific G700 readers.
- A separate Android shell client received four rounds of all three measurements while the app was in the background. After reinstalling, a stale Android permission screen initially reopened without a running Grupetto process. Launching Grupetto afresh started its service and listener.
- Both debug APKs built. Android lint reports errors in unchanged `CalibrationCaptureService.kt:36` and `Appearance.kt:26`. The release-visible denial log intentionally uses Android Log because the Timber tree is debug-only.
- No physical motor, G700 firmware, external LAN discovery client or custom OpenRadlr build was exercised. A tablet crash trace and direct client test are still needed to establish the original cause.
