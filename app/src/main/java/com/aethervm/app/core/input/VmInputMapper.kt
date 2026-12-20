package com.aethervm.app.core.input

/**
 * Pure-Kotlin coordinate mapper, pointer state tracker, and X11 keysym table
 * for RFB / virtio-input forwarding (zero Android framework imports for JVM unit tests).
 */
object VmInputMapper {

    // RFB pointer button masks (RFC 6143 §7.5.5)
    const val BTN_LEFT = 1 shl 0
    const val BTN_MIDDLE = 1 shl 1
    const val BTN_RIGHT = 1 shl 2
    const val BTN_SCROLL_UP = 1 shl 3
    const val BTN_SCROLL_DOWN = 1 shl 4

    // Standard X11 keysyms used by QEMU RFB keyboard events
    const val KEY_BACKSPACE = 0xFF08
    const val KEY_TAB = 0xFF09
    const val KEY_RETURN = 0xFF0D
    const val KEY_ESCAPE = 0xFF1B
    const val KEY_HOME = 0xFF50
    const val KEY_LEFT = 0xFF51
    const val KEY_UP = 0xFF52
    const val KEY_RIGHT = 0xFF53
    const val KEY_DOWN = 0xFF54
    const val KEY_PAGE_UP = 0xFF55
    const val KEY_PAGE_DOWN = 0xFF56
    const val KEY_END = 0xFF57
    const val KEY_INSERT = 0xFF63
    const val KEY_DELETE = 0xFFFF
    const val KEY_F1 = 0xFFBE
    const val KEY_SHIFT_L = 0xFFE1
    const val KEY_CONTROL_L = 0xFFE3
    const val KEY_SUPER_L = 0xFFEB
    const val KEY_ALT_L = 0xFFE9

    // Android KeyEvent.KEYCODE_* integer constants (inlined so tests stay pure JVM)
    private const val AKEY_ENTER = 66
    private const val AKEY_DEL = 67
    private const val AKEY_TAB = 61
    private const val AKEY_SPACE = 62
    private const val AKEY_ESCAPE = 111
    private const val AKEY_FORWARD_DEL = 112
    private const val AKEY_CTRL_LEFT = 113
    private const val AKEY_CTRL_RIGHT = 114
    private const val AKEY_ALT_LEFT = 57
    private const val AKEY_ALT_RIGHT = 58
    private const val AKEY_SHIFT_LEFT = 59
    private const val AKEY_SHIFT_RIGHT = 60
    private const val AKEY_META_LEFT = 117
    private const val AKEY_META_RIGHT = 118
    private const val AKEY_DPAD_UP = 19
    private const val AKEY_DPAD_DOWN = 20
    private const val AKEY_DPAD_LEFT = 21
    private const val AKEY_DPAD_RIGHT = 22
    private const val AKEY_MOVE_HOME = 122
    private const val AKEY_MOVE_END = 123
    private const val AKEY_PAGE_UP = 92
    private const val AKEY_PAGE_DOWN = 93
    private const val AKEY_INSERT = 124
    private const val AKEY_F1 = 131
    private const val AKEY_F12 = 142

    /**
     * Maps a touch point inside the Android SurfaceView onto guest framebuffer coordinates,
     * honoring aspect-ratio letterboxing, pinch-to-zoom scale, and pan offset.
     */
    fun mapViewToGuest(
        viewX: Float,
        viewY: Float,
        viewW: Float,
        viewH: Float,
        guestW: Int,
        guestH: Int,
        aspectW: Int = 0,
        aspectH: Int = 0,
        zoom: Float = 1f,
        panX: Float = 0f,
        panY: Float = 0f
    ): Pair<Int, Int>? {
        if (viewW <= 0f || viewH <= 0f || guestW <= 0 || guestH <= 0) return null
        val viewAspect = viewW / viewH
        val targetAspect = if (aspectW > 0 && aspectH > 0) {
            aspectW.toFloat() / aspectH.toFloat()
        } else {
            guestW.toFloat() / guestH.toFloat()
        }

        val scaleX = (if (targetAspect > viewAspect) 1f else targetAspect / viewAspect) * zoom.coerceIn(1f, 4f)
        val scaleY = (if (targetAspect > viewAspect) viewAspect / targetAspect else 1f) * zoom.coerceIn(1f, 4f)

        // Convert view pixel -> NDC [-1..1] (OpenGL Y flipped vs Android top-down Y)
        val ndcX = (viewX / viewW) * 2f - 1f
        val ndcY = 1f - (viewY / viewH) * 2f

        val quadX = (ndcX - panX) / scaleX
        val quadY = (ndcY - panY) / scaleY

        val u = ((quadX + 1f) * 0.5f).coerceIn(0f, 1f)
        val v = ((1f - quadY) * 0.5f).coerceIn(0f, 1f)

        val gx = (u * (guestW - 1)).toInt().coerceIn(0, guestW - 1)
        val gy = (v * (guestH - 1)).toInt().coerceIn(0, guestH - 1)
        return gx to gy
    }

    /** Maps an Android KeyEvent.keyCode + optional printable unicode char to an X11 keysym. */
    fun mapAndroidKeyToKeysym(keyCode: Int, unicodeChar: Int): Int? {
        if (keyCode in AKEY_F1..AKEY_F12) {
            return KEY_F1 + (keyCode - AKEY_F1)
        }
        return when (keyCode) {
            AKEY_ENTER -> KEY_RETURN
            AKEY_DEL -> KEY_BACKSPACE
            AKEY_TAB -> KEY_TAB
            AKEY_SPACE -> 0x20
            AKEY_ESCAPE -> KEY_ESCAPE
            AKEY_FORWARD_DEL -> KEY_DELETE
            AKEY_CTRL_LEFT, AKEY_CTRL_RIGHT -> KEY_CONTROL_L
            AKEY_ALT_LEFT, AKEY_ALT_RIGHT -> KEY_ALT_L
            AKEY_SHIFT_LEFT, AKEY_SHIFT_RIGHT -> KEY_SHIFT_L
            AKEY_META_LEFT, AKEY_META_RIGHT -> KEY_SUPER_L
            AKEY_DPAD_LEFT -> KEY_LEFT
            AKEY_DPAD_UP -> KEY_UP
            AKEY_DPAD_RIGHT -> KEY_RIGHT
            AKEY_DPAD_DOWN -> KEY_DOWN
            AKEY_MOVE_HOME -> KEY_HOME
            AKEY_MOVE_END -> KEY_END
            AKEY_PAGE_UP -> KEY_PAGE_UP
            AKEY_PAGE_DOWN -> KEY_PAGE_DOWN
            AKEY_INSERT -> KEY_INSERT
            else -> {
                if (unicodeChar in 0x20..0x7E) unicodeChar
                else if (unicodeChar > 0x7E) 0x01000000 or unicodeChar // Unicode keysym
                else null
            }
        }
    }

    /** Clamps a relative trackpad delta to guest screen bounds. */
    fun applyTrackpadDelta(
        currentX: Int,
        currentY: Int,
        dx: Float,
        dy: Float,
        sensitivity: Float,
        guestW: Int,
        guestH: Int
    ): Pair<Int, Int> {
        val maxX = (guestW - 1).coerceAtLeast(0)
        val maxY = (guestH - 1).coerceAtLeast(0)
        val nx = (currentX + (dx * sensitivity)).toInt().coerceIn(0, maxX)
        val ny = (currentY + (dy * sensitivity)).toInt().coerceIn(0, maxY)
        return nx to ny
    }
}
