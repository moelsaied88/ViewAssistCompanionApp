package com.msp1974.vacompanion.wyoming

import android.os.Process
import android.os.SystemClock
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.device.DeviceManager
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import javax.inject.Inject

class WyomingCapabilitiesBuilder @Inject constructor(deviceManager: DeviceManager) {

    val config = deviceManager.config
    val deviceInfo = deviceManager.deviceInfo

    @OptIn(ExperimentalSerializationApi::class)
    fun buildInfo(): JsonObject {
        val baseCapabilities = deviceInfo.getJson()
        val availableWakeSounds = config.availableWakeSounds
        val availableAlarms = config.availableAlarms

        return buildJsonObject {
            baseCapabilities.forEach { (key, value) -> put(key, value) }
            put("app_build", buildJsonObject {
                put("version_code", BuildConfig.VERSION_CODE)
                put("built_at_ms", BuildConfig.BUILD_TIME)
                put("started_at_ms", processStartedAtMs)
                put("wave_to_stop", config.waveToStop)
                if (BuildConfig.SOURCE_COMMIT.isNotEmpty()) put("commit", BuildConfig.SOURCE_COMMIT)
                if (BuildConfig.TEST_BUILD && BuildConfig.JARVIS_RUN.isNotEmpty()) {
                    put("release", BuildConfig.JARVIS_RUN)
                }
            })
            putJsonArray("wake_sounds") {
                availableWakeSounds.forEach { sound ->
                    add(buildJsonObject {
                        put("id", sound.id)
                        put("name", sound.name)
                    })
                }
            }
            putJsonArray("alarms") {
                availableAlarms.forEach { alarm ->
                    add(buildJsonObject {
                        put("id", alarm.id)
                        put("name", alarm.name)
                    })
                }
            }
        }
    }

    internal companion object {
        // Keep this stable across Wyoming reconnects, including wall clock adjustments.
        val processStartedAtMs = System.currentTimeMillis() -
            (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
    }
}
