package com.aethervm.app.core.service

import android.content.Context
import com.aethervm.app.core.engine.BootLogBuffer
import com.aethervm.app.core.engine.QemuVmEngine
import com.aethervm.app.core.model.BootLogLine
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmTelemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-scoped holder shared between [VmForegroundService] and [com.aethervm.app.MainActivity]
 * so telemetry, serial logs, and active VM profile survive rotation, split-screen, and PiP cleanly.
 */
object VmSessionManager {

    private var _logBuffer: BootLogBuffer? = null
    private var _engine: QemuVmEngine? = null

    private val _activeProfile = MutableStateFlow<VmProfile?>(null)
    val activeProfile: StateFlow<VmProfile?> = _activeProfile.asStateFlow()

    fun logBuffer(context: Context): BootLogBuffer {
        return _logBuffer ?: synchronized(this) {
            _logBuffer ?: BootLogBuffer().also { _logBuffer = it }
        }
    }

    fun engine(context: Context): QemuVmEngine {
        return _engine ?: synchronized(this) {
            _engine ?: QemuVmEngine(
                context = context.applicationContext,
                logBuffer = logBuffer(context)
            ).also { _engine = it }
        }
    }

    fun telemetry(context: Context): StateFlow<VmTelemetry> = engine(context).telemetry

    fun logs(context: Context): StateFlow<List<BootLogLine>> = logBuffer(context).lines

    fun setActiveProfile(profile: VmProfile?) {
        _activeProfile.value = profile
    }
}
