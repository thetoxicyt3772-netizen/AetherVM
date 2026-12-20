package com.aethervm.app.core.engine

import android.view.Surface
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmTelemetry
import kotlinx.coroutines.flow.StateFlow

/**
 * Unified runtime contract implemented by every virtualization/container backend:
 *  - Phase 2: QemuVmEngine (Tier 2 non-root MTTCG + optional Root KVM)
 *  - Phase 4: AvfVmEngine (Tier 1 AVF) & ProotNativeEngine (Tier 3 native app mode)
 */
interface VmEngine {

    val supportedTier: ExecutionTier
    val telemetry: StateFlow<VmTelemetry>

    /** Prepare and start the guest using an already-opened SAF FD when booting raw ISO media. */
    suspend fun start(
        profile: VmProfile,
        isoFileDescriptor: Int?,
        driversIsoFileDescriptor: Int? = null,
        incomingSnapshotPath: String? = null
    ): Result<Unit>

    suspend fun pause(): Result<Unit>
    suspend fun resume(): Result<Unit>
    suspend fun saveState(snapshotName: String): Result<Unit>
    suspend fun stop(force: Boolean = false): Result<Unit>

    /** Attach or detach the native SurfaceView buffer (safe across orientation/PiP changes). */
    fun attachSurface(surface: Surface?, width: Int, height: Int, refreshRateHz: Float)

    /** Send a single key press/release event or pointer delta (implemented in Phase 3). */
    fun setAudioMuted(muted: Boolean)
}
