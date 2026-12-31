package com.spop.poverlay.sensor.interfaces

import com.spop.poverlay.util.calculateSpeedFromPelotonV1Power
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** Distinguishes the kind of Peloton hardware backing a [SensorInterface]. */
enum class DeviceType { Bike, Tread, Diagnostics }

interface SensorInterface {
    val diagnosticsOnly: Boolean get() = false
    val bikeControl: com.spop.poverlay.control.BikeControl? get() = null
    /** Whether the selected equipment can advertise FTMS targets, independent of sample freshness. */
    val supportsTrainerTargets: Boolean get() = deviceType == DeviceType.Bike && bikeControl?.supported == true
    val power: Flow<Float>
    /** Display and broadcasts share selected watts; ERG has separate pedal feedback. */
    val displayPower: Flow<com.spop.poverlay.sensor.power.PowerDisplay>
        get() = power.map { com.spop.poverlay.sensor.power.PowerDisplay(it) }
    /** Native watts remain available for comparison when an external meter supplies [power]. */
    val nativePower: Flow<Float> get() = power
    val usesExternalPower: Flow<Boolean> get() = flowOf(false)
    val cadence: Flow<Float>
    val resistance: Flow<Float>
    /** Elapsed-realtime deadline for repeating the last transmitted metrics during a short gap. */
    val holdReadingsUntilMs: Long get() = 0L
    val speed
        get() = power.map(::calculateSpeedFromPelotonV1Power)

    /** Incline (percent grade). Meaningful only for treadmills; bikes report none. */
    val incline: Flow<Float>
        get() = flowOf(0f)

    /** The kind of device backing this interface. Defaults to [DeviceType.Bike]. */
    val deviceType: DeviceType
        get() = DeviceType.Bike

    /**
     * Reactive view of [deviceType]. Fixed interfaces emit their single type. Detection
     * is platform-based and synchronous, so the correct interface is chosen at construction
     * and the type never changes at runtime; this stays a Flow so the overlay can observe
     * it uniformly.
     */
    val deviceTypeFlow: Flow<DeviceType>
        get() = flowOf(deviceType)
}
