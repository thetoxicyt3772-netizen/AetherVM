package com.aethervm.app.core.storage

import android.content.Context
import com.aethervm.app.core.model.AspectRatioPreset
import com.aethervm.app.core.model.AudioBufferProfile
import com.aethervm.app.core.model.BootOrder
import com.aethervm.app.core.model.CutoutMode
import com.aethervm.app.core.model.DiskFormat
import com.aethervm.app.core.model.ExecutionTier
import com.aethervm.app.core.model.FirmwareType
import com.aethervm.app.core.model.FpsCap
import com.aethervm.app.core.model.GpuBackend
import com.aethervm.app.core.model.GuestArchOverride
import com.aethervm.app.core.model.OsPreset
import com.aethervm.app.core.model.PointerMode
import com.aethervm.app.core.model.VmProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Zero-dependency JSON persistence for VM profiles in app-private storage.
 */
class VmRepository(private val context: Context) {

    private val storeFile: File
        get() = File(context.filesDir, "vms.json")

    fun loadAll(): List<VmProfile> = runCatching {
        if (!storeFile.exists()) return emptyList()
        val raw = storeFile.readText()
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                parseProfile(arr.getJSONObject(i))?.let(::add)
            }
        }
    }.getOrDefault(emptyList())

    fun saveAll(profiles: List<VmProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(toJson(it)) }
        val tmp = File(context.filesDir, "vms.json.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(storeFile)) {
            storeFile.writeText(arr.toString(2))
            tmp.delete()
        }
    }

    fun cloneProfile(source: VmProfile): VmProfile = source.copy(
        id = UUID.randomUUID().toString(),
        name = "${source.name} (Copy)",
        diskPath = null, // Phase 2 will copy-on-write snapshot/backing qcow2
        diskFormat = DiskFormat.DISKLESS,
        createdAtMs = System.currentTimeMillis()
    )

    private fun toJson(p: VmProfile): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("preset", p.preset.name)
        put("tier", p.tier.name)
        put("isoUri", p.isoUri ?: JSONObject.NULL)
        put("isoDisplayName", p.isoDisplayName ?: JSONObject.NULL)
        put("driversIsoUri", p.driversIsoUri ?: JSONObject.NULL)
        put("driversIsoDisplayName", p.driversIsoDisplayName ?: JSONObject.NULL)
        put("diskPath", p.diskPath ?: JSONObject.NULL)
        put("diskFormat", p.diskFormat.name)
        put("diskSizeGb", p.diskSizeGb)
        put("ramMb", p.ramMb)
        put("cpuCores", p.cpuCores)
        put("gpuBackend", p.gpuBackend.name)
        put("cutoutMode", p.cutoutMode.name)
        put("aspectRatio", p.aspectRatio.name)
        put("fpsCap", p.fpsCap.name)
        put("enableTpm", p.enableTpm)
        put("enableSecureBoot", p.enableSecureBoot)
        put("keepWifiAwake", p.keepWifiAwake)
        put("enableBackgroundAudio", p.enableBackgroundAudio)
        put("enableGuestAudio", p.enableGuestAudio)
        put("pointerMode", p.pointerMode.name)
        put("audioBufferProfile", p.audioBufferProfile.name)
        put("bootOrder", p.bootOrder.name)
        put("guestArchOverride", p.guestArchOverride.name)
        put("firmwareType", p.firmwareType.name)
        put("createdAtMs", p.createdAtMs)
    }

    private fun parseProfile(obj: JSONObject): VmProfile? = runCatching {
        VmProfile(
            id = obj.getString("id"),
            name = obj.getString("name"),
            preset = enumValueOf<OsPreset>(obj.getString("preset")),
            tier = enumValueOf<ExecutionTier>(obj.getString("tier")),
            isoUri = obj.optStringOrNull("isoUri"),
            isoDisplayName = obj.optStringOrNull("isoDisplayName"),
            driversIsoUri = obj.optStringOrNull("driversIsoUri"),
            driversIsoDisplayName = obj.optStringOrNull("driversIsoDisplayName"),
            diskPath = obj.optStringOrNull("diskPath"),
            diskFormat = enumValueOf<DiskFormat>(obj.getString("diskFormat")),
            diskSizeGb = obj.getInt("diskSizeGb"),
            ramMb = obj.getInt("ramMb"),
            cpuCores = obj.getInt("cpuCores"),
            gpuBackend = enumValueOf<GpuBackend>(obj.getString("gpuBackend")),
            cutoutMode = enumValueOf<CutoutMode>(obj.getString("cutoutMode")),
            aspectRatio = enumValueOf<AspectRatioPreset>(obj.getString("aspectRatio")),
            fpsCap = enumValueOf<FpsCap>(obj.getString("fpsCap")),
            enableTpm = obj.optBoolean("enableTpm", false),
            enableSecureBoot = obj.optBoolean("enableSecureBoot", false),
            keepWifiAwake = obj.optBoolean("keepWifiAwake", true),
            enableBackgroundAudio = obj.optBoolean("enableBackgroundAudio", true),
            enableGuestAudio = obj.optBoolean("enableGuestAudio", true),
            pointerMode = obj.optStringOrNull("pointerMode")?.let {
                runCatching { enumValueOf<PointerMode>(it) }.getOrNull()
            } ?: PointerMode.DIRECT_TOUCH,
            audioBufferProfile = obj.optStringOrNull("audioBufferProfile")?.let {
                runCatching { enumValueOf<AudioBufferProfile>(it) }.getOrNull()
            } ?: AudioBufferProfile.LOW_LATENCY,
            bootOrder = obj.optStringOrNull("bootOrder")?.let {
                runCatching { enumValueOf<BootOrder>(it) }.getOrNull()
            } ?: BootOrder.ISO_FIRST,
            guestArchOverride = obj.optStringOrNull("guestArchOverride")?.let {
                runCatching { enumValueOf<GuestArchOverride>(it) }.getOrNull()
            } ?: GuestArchOverride.AUTO,
            firmwareType = obj.optStringOrNull("firmwareType")?.let {
                runCatching { enumValueOf<FirmwareType>(it) }.getOrNull()
            } ?: FirmwareType.AUTO,
            createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
        )
    }.getOrNull()

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
}
