package com.aethervm.app.ui.console

import android.annotation.SuppressLint
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Mouse
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PictureInPictureAlt
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aethervm.app.core.display.VmSurfaceController
import com.aethervm.app.core.engine.NativeBridge
import com.aethervm.app.core.input.VmInputMapper
import com.aethervm.app.core.model.AspectRatioPreset
import com.aethervm.app.core.model.CutoutMode
import com.aethervm.app.core.model.FpsCap
import com.aethervm.app.core.model.PointerMode
import com.aethervm.app.core.model.VmProfile
import com.aethervm.app.core.model.VmRunState
import com.aethervm.app.core.model.VmTelemetry
import com.aethervm.app.core.service.VmNotificationHelper
import com.aethervm.app.ui.theme.AetherColors
import java.io.File
import java.util.Locale

/**
 * Full-screen live VM display console with vsync-paced GLES3/software SurfaceView,
 * direct touch & relative trackpad input, pinch-to-zoom, hardware keyboard/mouse capture,
 * collapsible live FPS/GPU HUD, translucent modifier keyboard, and snapshot restore.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun VmSessionScreen(
    profile: VmProfile?,
    telemetry: VmTelemetry,
    maxRefreshHz: Float,
    cutoutMode: CutoutMode,
    snapshots: List<File>,
    onBack: () -> Unit,
    onToggleCutout: () -> Unit,
    onTogglePause: () -> Unit,
    onSaveState: () -> Unit,
    onRestoreSnapshot: (File) -> Unit,
    onToggleMute: () -> Unit,
    onEnterPip: () -> Unit,
    onOpenLogs: () -> Unit,
    onForceStop: () -> Unit
) {
    val surfaceController = remember { VmSurfaceController() }
    var hudExpanded by remember { mutableStateOf(true) }
    var showKeyboard by remember { mutableStateOf(false) }
    var capturePointer by remember { mutableStateOf(false) }
    var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }
    var pointerMode by remember { mutableStateOf(profile?.pointerMode ?: PointerMode.DIRECT_TOUCH) }
    var aspectRatio by remember { mutableStateOf(profile?.aspectRatio ?: AspectRatioPreset.NATIVE) }
    var fpsCap by remember { mutableStateOf(profile?.fpsCap ?: FpsCap.AUTO) }

    var zoom by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }

    var trackpadX by remember { mutableIntStateOf(640) }
    var trackpadY by remember { mutableIntStateOf(360) }
    var lastTouchX by remember { mutableFloatStateOf(0f) }
    var lastTouchY by remember { mutableFloatStateOf(0f) }
    var lastScrollY by remember { mutableFloatStateOf(0f) }

    val latestTelemetry by rememberUpdatedState(telemetry)
    val latestPointerMode by rememberUpdatedState(pointerMode)
    val latestAspectRatio by rememberUpdatedState(aspectRatio)
    val latestMaxRefreshHz by rememberUpdatedState(maxRefreshHz)

    LaunchedEffect(fpsCap, maxRefreshHz) {
        surfaceController.setFpsCap(fpsCap, maxRefreshHz)
    }

    LaunchedEffect(zoom, panX, panY, aspectRatio) {
        surfaceController.setViewportTransform(zoom, panX, panY, aspectRatio)
    }

    LaunchedEffect(capturePointer, surfaceViewRef) {
        val view = surfaceViewRef ?: return@LaunchedEffect
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            if (capturePointer) {
                view.requestFocus()
                view.requestPointerCapture()
            } else if (view.hasPointerCapture()) {
                view.releasePointerCapture()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { surfaceController.release() }
    }

    val isPaused = telemetry.state == VmRunState.PAUSED
    val isActive = telemetry.state == VmRunState.RUNNING ||
        telemetry.state == VmRunState.STARTING ||
        telemetry.state == VmRunState.PAUSED ||
        telemetry.state == VmRunState.SAVING

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AetherColors.AmoledBlack)
            .then(if (cutoutMode == CutoutMode.SAFE_AREA) Modifier.safeDrawingPadding() else Modifier)
    ) {
        // Real live guest framebuffer SurfaceView (GLES 3.x dirty-rect + safe software fallback)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    surfaceViewRef = this
                    isFocusable = true
                    isFocusableInTouchMode = true
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            surfaceController.attachSurface(holder.surface, width, height, latestMaxRefreshHz)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                            surfaceController.attachSurface(holder.surface, w, h, latestMaxRefreshHz)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            surfaceController.detach()
                        }
                    })

                    val scaleDetector = ScaleGestureDetector(
                        ctx,
                        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                            override fun onScale(detector: ScaleGestureDetector): Boolean {
                                zoom = (zoom * detector.scaleFactor).coerceIn(1f, 4f)
                                if (zoom <= 1.02f) {
                                    zoom = 1f
                                    panX = 0f
                                    panY = 0f
                                }
                                return true
                            }
                        }
                    )

                    setOnTouchListener { v, event ->
                        scaleDetector.onTouchEvent(event)
                        val gw = latestTelemetry.guestWidth.takeIf { it > 0 } ?: 1280
                        val gh = latestTelemetry.guestHeight.takeIf { it > 0 } ?: 720
                        val activeAspect = latestAspectRatio

                        if (event.pointerCount >= 2 && !scaleDetector.isInProgress) {
                            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                                val avgY = (event.getY(0) + event.getY(1)) * 0.5f
                                val dy = avgY - lastScrollY
                                if (kotlin.math.abs(dy) > 12f) {
                                    val scrollBtn = if (dy < 0f) VmInputMapper.BTN_SCROLL_DOWN else VmInputMapper.BTN_SCROLL_UP
                                    NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, scrollBtn)
                                    NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, 0)
                                    lastScrollY = avgY
                                }
                            } else {
                                lastScrollY = (event.getY(0) + event.getY(1)) * 0.5f
                            }
                            return@setOnTouchListener true
                        }

                        when (latestPointerMode) {
                            PointerMode.DIRECT_TOUCH -> {
                                val pt = VmInputMapper.mapViewToGuest(
                                    viewX = event.x,
                                    viewY = event.y,
                                    viewW = v.width.toFloat(),
                                    viewH = v.height.toFloat(),
                                    guestW = gw,
                                    guestH = gh,
                                    aspectW = activeAspect.ratioWidth,
                                    aspectH = activeAspect.ratioHeight,
                                    zoom = zoom,
                                    panX = panX,
                                    panY = panY
                                ) ?: return@setOnTouchListener true
                                trackpadX = pt.first
                                trackpadY = pt.second
                                when (event.actionMasked) {
                                    MotionEvent.ACTION_DOWN,
                                    MotionEvent.ACTION_MOVE -> {
                                        NativeBridge.safeSendPointerEvent(pt.first, pt.second, VmInputMapper.BTN_LEFT)
                                    }
                                    MotionEvent.ACTION_UP,
                                    MotionEvent.ACTION_CANCEL -> {
                                        NativeBridge.safeSendPointerEvent(pt.first, pt.second, 0)
                                    }
                                }
                            }
                            PointerMode.TRACKPAD -> {
                                when (event.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        lastTouchX = event.x
                                        lastTouchY = event.y
                                    }
                                    MotionEvent.ACTION_MOVE -> {
                                        val dx = event.x - lastTouchX
                                        val dy = event.y - lastTouchY
                                        lastTouchX = event.x
                                        lastTouchY = event.y
                                        val next = VmInputMapper.applyTrackpadDelta(
                                            trackpadX, trackpadY, dx, dy, sensitivity = 1.2f, guestW = gw, guestH = gh
                                        )
                                        trackpadX = next.first
                                        trackpadY = next.second
                                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, 0)
                                    }
                                }
                            }
                        }
                        true
                    }

                    // Bluetooth / USB mouse hover & scroll wheel support
                    setOnGenericMotionListener { v, event ->
                        val gw = latestTelemetry.guestWidth.takeIf { it > 0 } ?: 1280
                        val gh = latestTelemetry.guestHeight.takeIf { it > 0 } ?: 720
                        val activeAspect = latestAspectRatio
                        when (event.actionMasked) {
                            MotionEvent.ACTION_HOVER_MOVE -> {
                                val pt = VmInputMapper.mapViewToGuest(
                                    event.x, event.y, v.width.toFloat(), v.height.toFloat(),
                                    gw, gh, activeAspect.ratioWidth, activeAspect.ratioHeight, zoom, panX, panY
                                ) ?: return@setOnGenericMotionListener false
                                trackpadX = pt.first
                                trackpadY = pt.second
                                NativeBridge.safeSendPointerEvent(pt.first, pt.second, event.buttonState and 0x7)
                                true
                            }
                            MotionEvent.ACTION_SCROLL -> {
                                val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                                if (vScroll != 0f) {
                                    val btn = if (vScroll > 0f) VmInputMapper.BTN_SCROLL_UP else VmInputMapper.BTN_SCROLL_DOWN
                                    NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, btn)
                                    NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, 0)
                                }
                                true
                            }
                            else -> false
                        }
                    }

                    // Exclusive USB / Bluetooth captured pointer deltas (API 26+)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        setOnCapturedPointerListener { _, event ->
                            val gw = latestTelemetry.guestWidth.takeIf { it > 0 } ?: 1280
                            val gh = latestTelemetry.guestHeight.takeIf { it > 0 } ?: 720
                            val next = VmInputMapper.applyTrackpadDelta(
                                trackpadX, trackpadY, event.x, event.y, sensitivity = 1.0f, guestW = gw, guestH = gh
                            )
                            trackpadX = next.first
                            trackpadY = next.second
                            val mask = event.buttonState and 0x7
                            NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, mask)
                            true
                        }
                    }

                    // Bluetooth / USB hardware keyboard forwarding
                    setOnKeyListener { _, keyCode, event ->
                        val keysym = VmInputMapper.mapAndroidKeyToKeysym(keyCode, event.unicodeChar)
                            ?: return@setOnKeyListener false
                        when (event.action) {
                            KeyEvent.ACTION_DOWN -> {
                                NativeBridge.safeSendKeyEvent(keysym, true)
                                true
                            }
                            KeyEvent.ACTION_UP -> {
                                NativeBridge.safeSendKeyEvent(keysym, false)
                                true
                            }
                            else -> false
                        }
                    }
                }
            }
        )

        // Subtle status pill while waiting for first RFB frame
        if (telemetry.guestWidth == 0 || telemetry.state != VmRunState.RUNNING) {
            Surface(
                color = Color(0xFF0A0E14).copy(alpha = 0.80f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, AetherColors.GlassBorder),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = when (telemetry.state) {
                            VmRunState.STARTING -> "Booting EDK2 / AAVMF UEFI…"
                            VmRunState.RUNNING -> "Waiting for guest framebuffer…"
                            VmRunState.PAUSED -> "VM Paused"
                            VmRunState.SAVING -> "Saving VM State…"
                            VmRunState.ERROR -> "Boot Error"
                            VmRunState.STOPPED -> "VM Stopped"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (telemetry.state == VmRunState.ERROR) AetherColors.AccentRose else AetherColors.AccentCyan
                    )
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = telemetry.lastError ?: telemetry.lastSerialLine ?: "Open Serial Logs to inspect boot progress.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = AetherColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Top collapsible real telemetry & control HUD
        Surface(
            color = Color(0xFF0A0E14).copy(alpha = 0.78f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, AetherColors.GlassBorder),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        IconButton(onClick = onBack, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherColors.TextPrimary)
                        }
                        Column {
                            Text(
                                text = telemetry.activeVmName ?: profile?.name ?: "AetherVM",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "HOST %.1f • GUEST %.1f FPS • %.1fms (±%.1fms) • %dx%d • %s",
                                    telemetry.hostRenderFps,
                                    telemetry.guestCommitFps,
                                    telemetry.frameTimeMs,
                                    telemetry.frameJitterMs,
                                    telemetry.guestWidth,
                                    telemetry.guestHeight,
                                    VmNotificationHelper.formatUptime(telemetry.uptimeSec)
                                ),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                color = AetherColors.AccentCyan,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showKeyboard = !showKeyboard }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                Icons.Outlined.Keyboard,
                                contentDescription = "Toggle on-screen keyboard",
                                tint = if (showKeyboard) AetherColors.AccentCyan else AetherColors.TextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(onClick = { hudExpanded = !hudExpanded }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                Icons.Outlined.Tune,
                                contentDescription = "Toggle HUD",
                                tint = if (hudExpanded) AetherColors.AccentCyan else AetherColors.TextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                if (hudExpanded) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = String.format(
                            Locale.US,
                            "CPU %.1f%%  •  RAM %d MB  •  %s  •  Audio: %s%s",
                            telemetry.hostCpuPercent,
                            telemetry.guestRamUsedMb,
                            telemetry.displayBackend.label,
                            telemetry.audioBackendLabel,
                            telemetry.renderFallbackReason?.let { "  •  $it" } ?: ""
                        ),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = if (telemetry.renderFallbackReason != null) AetherColors.AccentAmber else AetherColors.TextMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.size(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        HudChip(
                            label = if (isPaused) "Resume" else "Pause",
                            accent = AetherColors.AccentAmber,
                            enabled = isActive,
                            icon = {
                                Icon(
                                    if (isPaused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            onClick = onTogglePause
                        )
                        HudChip(
                            label = "Save",
                            accent = AetherColors.AccentCyan,
                            enabled = isActive,
                            icon = { Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            onClick = onSaveState
                        )
                        if (snapshots.isNotEmpty() && !isActive) {
                            HudChip(
                                label = "Restore (${snapshots.size})",
                                accent = AetherColors.AccentEmerald,
                                icon = { Icon(Icons.Outlined.Restore, contentDescription = null, modifier = Modifier.size(14.dp)) },
                                onClick = { onRestoreSnapshot(snapshots.first()) }
                            )
                        }
                        HudChip(
                            label = fpsCap.label,
                            accent = AetherColors.AccentCyan,
                            onClick = {
                                val all = FpsCap.entries
                                fpsCap = all[(all.indexOf(fpsCap) + 1) % all.size]
                            }
                        )
                        HudChip(
                            label = aspectRatio.label,
                            accent = AetherColors.TextPrimary,
                            onClick = {
                                val all = AspectRatioPreset.entries
                                aspectRatio = all[(all.indexOf(aspectRatio) + 1) % all.size]
                            }
                        )
                        HudChip(
                            label = cutoutMode.label,
                            accent = AetherColors.TextPrimary,
                            icon = { Icon(Icons.Outlined.Smartphone, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            onClick = onToggleCutout
                        )
                        HudChip(
                            label = pointerMode.label,
                            accent = AetherColors.AccentViolet,
                            icon = { Icon(Icons.Outlined.Mouse, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            onClick = {
                                pointerMode = if (pointerMode == PointerMode.DIRECT_TOUCH) {
                                    PointerMode.TRACKPAD
                                } else {
                                    PointerMode.DIRECT_TOUCH
                                }
                            }
                        )
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            HudChip(
                                label = if (capturePointer) "Release Mouse" else "Capture Mouse",
                                accent = if (capturePointer) AetherColors.AccentEmerald else AetherColors.TextSecondary,
                                onClick = { capturePointer = !capturePointer }
                            )
                        }
                        HudChip(
                            label = if (telemetry.audioMuted) "Muted" else "Audio",
                            accent = if (telemetry.audioMuted) AetherColors.AccentAmber else AetherColors.AccentEmerald,
                            icon = {
                                Icon(
                                    if (telemetry.audioMuted) Icons.Outlined.VolumeOff else Icons.Outlined.VolumeUp,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp)
                                )
                            },
                            onClick = onToggleMute
                        )
                        HudChip(
                            label = "PiP",
                            accent = AetherColors.AccentCyan,
                            enabled = isActive,
                            icon = { Icon(Icons.Outlined.PictureInPictureAlt, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            onClick = onEnterPip
                        )
                        HudChip(
                            label = "Logs (${telemetry.serialLogCount})",
                            accent = AetherColors.TextPrimary,
                            icon = { Icon(Icons.Outlined.Terminal, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            onClick = onOpenLogs
                        )
                        HudChip(
                            label = "Stop",
                            accent = AetherColors.AccentRose,
                            enabled = isActive,
                            icon = { Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(14.dp)) },
                            onClick = onForceStop
                        )
                    }
                }
            }
        }

        // Bottom trackpad mouse buttons + collapsible translucent keyboard
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (pointerMode == PointerMode.TRACKPAD) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TrackpadButton("Left Click", Modifier.weight(1f)) {
                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, VmInputMapper.BTN_LEFT)
                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, 0)
                    }
                    TrackpadButton("Middle", Modifier.weight(0.8f)) {
                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, VmInputMapper.BTN_MIDDLE)
                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, 0)
                    }
                    TrackpadButton("Right Click", Modifier.weight(1f)) {
                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, VmInputMapper.BTN_RIGHT)
                        NativeBridge.safeSendPointerEvent(trackpadX, trackpadY, 0)
                    }
                }
            }

            if (showKeyboard) {
                OnScreenKeyboardBar(
                    onSendKey = { keysym, down -> NativeBridge.safeSendKeyEvent(keysym, down) }
                )
            }
        }
    }
}

@Composable
private fun HudChip(
    label: String,
    accent: Color,
    enabled: Boolean = true,
    icon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (enabled) accent.copy(alpha = 0.45f) else AetherColors.GlassBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = accent.copy(alpha = 0.12f),
            contentColor = accent
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    ) {
        if (icon != null) {
            icon()
            Spacer(Modifier.size(4.dp))
        }
        Text(text = label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    }
}

@Composable
private fun TrackpadButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF0E131B).copy(alpha = 0.85f),
            contentColor = AetherColors.TextPrimary
        ),
        contentPadding = PaddingValues(vertical = 8.dp)
    ) {
        Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    }
}

/**
 * Compact PiP mini-window displaying live VM status and host FPS without black-screening.
 */
@Composable
fun VmPipView(telemetry: VmTelemetry, maxRefreshHz: Float = 60f) {
    val controller = remember { VmSurfaceController() }
    DisposableEffect(Unit) { onDispose { controller.release() } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AetherColors.AmoledBlack)
    ) {
        if (telemetry.guestWidth > 0) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                controller.attachSurface(holder.surface, width, height, maxRefreshHz)
                            }
                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                                controller.attachSurface(holder.surface, w, h, maxRefreshHz)
                            }
                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                controller.detach()
                            }
                        })
                    }
                }
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = telemetry.activeVmName ?: "AetherVM",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${telemetry.state.name} • ${VmNotificationHelper.formatUptime(telemetry.uptimeSec)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = AetherColors.AccentCyan
                )
            }
        }
    }
}
