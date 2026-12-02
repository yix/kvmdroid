package be.oo2.kvmdroid

import android.content.Context
import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.json.JSONObject

/** Android key events → USB HID usages (positional, like a USB keyboard). */
object KeyMap {
    // Linux usbkbd usb_kbd_keycode[]: HID usage → evdev code, inverted below.
    private val hidToEvdev = mapOf(
        0x04 to 30, 0x05 to 48, 0x06 to 46, 0x07 to 32, 0x08 to 18, 0x09 to 33, 0x0A to 34, 0x0B to 35,
        0x0C to 23, 0x0D to 36, 0x0E to 37, 0x0F to 38, 0x10 to 50, 0x11 to 49, 0x12 to 24, 0x13 to 25,
        0x14 to 16, 0x15 to 19, 0x16 to 31, 0x17 to 20, 0x18 to 22, 0x19 to 47, 0x1A to 17, 0x1B to 45,
        0x1C to 21, 0x1D to 44, 0x1E to 2, 0x1F to 3, 0x20 to 4, 0x21 to 5, 0x22 to 6, 0x23 to 7,
        0x24 to 8, 0x25 to 9, 0x26 to 10, 0x27 to 11, 0x28 to 28, 0x29 to 1, 0x2A to 14, 0x2B to 15,
        0x2C to 57, 0x2D to 12, 0x2E to 13, 0x2F to 26, 0x30 to 27, 0x31 to 43, 0x33 to 39, 0x34 to 40,
        0x35 to 41, 0x36 to 51, 0x37 to 52, 0x38 to 53, 0x39 to 58, 0x3A to 59, 0x3B to 60, 0x3C to 61,
        0x3D to 62, 0x3E to 63, 0x3F to 64, 0x40 to 65, 0x41 to 66, 0x42 to 67, 0x43 to 68, 0x44 to 87,
        0x45 to 88, 0x46 to 99, 0x47 to 70, 0x48 to 119, 0x49 to 110, 0x4A to 102, 0x4B to 104, 0x4C to 111,
        0x4D to 107, 0x4E to 109, 0x4F to 106, 0x50 to 105, 0x51 to 108, 0x52 to 103, 0x53 to 69, 0x54 to 98,
        0x55 to 55, 0x56 to 74, 0x57 to 78, 0x58 to 96, 0x59 to 79, 0x5A to 80, 0x5B to 81, 0x5C to 75,
        0x5D to 76, 0x5E to 77, 0x5F to 71, 0x60 to 72, 0x61 to 73, 0x62 to 82, 0x63 to 83, 0x64 to 86,
        0x65 to 127, 0x68 to 183, 0x69 to 184, 0x6A to 185, 0x6B to 186, 0x6C to 187, 0x6D to 188,
        0x6E to 189, 0x6F to 190, 0x70 to 191, 0x71 to 192, 0x72 to 193, 0x73 to 194, 0x87 to 89,
        0x88 to 93, 0x89 to 124, 0x8A to 92, 0x8B to 94, 0x90 to 122, 0x91 to 123,
        0xE0 to 29, 0xE1 to 42, 0xE2 to 56, 0xE3 to 125, 0xE4 to 97, 0xE5 to 54, 0xE6 to 100, 0xE7 to 126,
    )
    private val evdevToHid = hidToEvdev.entries.associate { (h, e) -> e to h }

    private val keycodeToHid: Map<Int, Int> = buildMap {
        for (i in 0..25) put(KeyEvent.KEYCODE_A + i, 0x04 + i)
        for (i in 1..9) put(KeyEvent.KEYCODE_1 + i - 1, 0x1E + i - 1)
        put(KeyEvent.KEYCODE_0, 0x27)
        for (i in 0..11) put(KeyEvent.KEYCODE_F1 + i, 0x3A + i)
        putAll(
            mapOf(
                KeyEvent.KEYCODE_ENTER to 0x28, KeyEvent.KEYCODE_ESCAPE to 0x29, KeyEvent.KEYCODE_DEL to 0x2A,
                KeyEvent.KEYCODE_TAB to 0x2B, KeyEvent.KEYCODE_SPACE to 0x2C, KeyEvent.KEYCODE_MINUS to 0x2D,
                KeyEvent.KEYCODE_EQUALS to 0x2E, KeyEvent.KEYCODE_LEFT_BRACKET to 0x2F,
                KeyEvent.KEYCODE_RIGHT_BRACKET to 0x30, KeyEvent.KEYCODE_BACKSLASH to 0x31,
                KeyEvent.KEYCODE_SEMICOLON to 0x33, KeyEvent.KEYCODE_APOSTROPHE to 0x34,
                KeyEvent.KEYCODE_GRAVE to 0x35, KeyEvent.KEYCODE_COMMA to 0x36, KeyEvent.KEYCODE_PERIOD to 0x37,
                KeyEvent.KEYCODE_SLASH to 0x38, KeyEvent.KEYCODE_CAPS_LOCK to 0x39,
                KeyEvent.KEYCODE_SYSRQ to 0x46, KeyEvent.KEYCODE_SCROLL_LOCK to 0x47, KeyEvent.KEYCODE_BREAK to 0x48,
                KeyEvent.KEYCODE_INSERT to 0x49, KeyEvent.KEYCODE_MOVE_HOME to 0x4A, KeyEvent.KEYCODE_PAGE_UP to 0x4B,
                KeyEvent.KEYCODE_FORWARD_DEL to 0x4C, KeyEvent.KEYCODE_MOVE_END to 0x4D,
                KeyEvent.KEYCODE_PAGE_DOWN to 0x4E, KeyEvent.KEYCODE_DPAD_RIGHT to 0x4F,
                KeyEvent.KEYCODE_DPAD_LEFT to 0x50, KeyEvent.KEYCODE_DPAD_DOWN to 0x51, KeyEvent.KEYCODE_DPAD_UP to 0x52,
                KeyEvent.KEYCODE_NUMPAD_ENTER to 0x58, KeyEvent.KEYCODE_MENU to 0x65,
                KeyEvent.KEYCODE_CTRL_LEFT to 0xE0, KeyEvent.KEYCODE_SHIFT_LEFT to 0xE1, KeyEvent.KEYCODE_ALT_LEFT to 0xE2,
                KeyEvent.KEYCODE_META_LEFT to 0xE3, KeyEvent.KEYCODE_CTRL_RIGHT to 0xE4,
                KeyEvent.KEYCODE_SHIFT_RIGHT to 0xE5, KeyEvent.KEYCODE_ALT_RIGHT to 0xE6, KeyEvent.KEYCODE_META_RIGHT to 0xE7,
            )
        )
    }

    /** Keys that must stay with the phone (volume, back, power…). */
    /** Mac target: the phone keyboard's Ctrl acts as ⌘ (and Meta as ⌃), so Ctrl+C copies as it does on a PC. */
    fun swapCtrlCmd(usage: Int) = when (usage) {
        0xE0 -> 0xE3; 0xE3 -> 0xE0; 0xE4 -> 0xE7; 0xE7 -> 0xE4
        else -> usage
    }

    fun isLocal(keyCode: Int) = keyCode in setOf(
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_CAMERA,
        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    )

    /** Physical keyboards report evdev scan codes; IME/virtual events only have a key code. */
    fun usage(e: KeyEvent): Int? =
        if (e.scanCode != 0 && e.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) evdevToHid[e.scanCode] ?: keycodeToHid[e.keyCode]
        else keycodeToHid[e.keyCode]
}

data class Stroke(val key: Int, val mods: Int)

/** Character → keystrokes for the remote OS layout (KeyboardLayouts.json, design §7). */
class KeyboardLayouts(json: String) {
    private val root = JSONObject(json)

    /** (code, name) of non-alias layouts, sorted by name. */
    val choices: List<Pair<String, String>> = root.keys().asSequence()
        .filter { !root.getJSONObject(it).has("alias") }
        .map { it to root.getJSONObject(it).getString("name") }
        .sortedBy { it.second }.toList()

    fun name(code: String?) = root.optJSONObject(normalize(code))?.optString("name") ?: "English (US)"

    private fun normalize(code: String?) = (code ?: "").replace('_', '-').let { if (root.has(it)) it else "en-US" }

    fun strokes(text: String, code: String?, extraMods: Int = 0): List<Stroke> {
        val chars = root.getJSONObject(normalize(code)).getJSONObject("chars")
        val out = ArrayList<Stroke>()
        val t = text.replace("\r\n", "\n").replace('\r', '\n')
        var i = 0
        while (i < t.length) {
            val cp = t.codePointAt(i)
            i += Character.charCount(cp)
            val s = chars.optJSONObject(String(Character.toChars(cp))) ?: continue // unsupported: skipped
            s.optJSONObject("acc")?.let { out += Stroke(it.getInt("k"), mods(it) or extraMods) }
            out += Stroke(s.getInt("k"), mods(s) or extraMods)
            if (s.optInt("d") == 1) out += Stroke(0x2C, extraMods)
        }
        return out
    }

    private fun mods(o: JSONObject) = (if (o.optInt("s") == 1) 0x02 else 0) or (if (o.optInt("a") == 1) 0x40 else 0)

    companion object {
        @Volatile private var cached: KeyboardLayouts? = null
        fun get(ctx: Context) = cached ?: synchronized(this) {
            cached ?: KeyboardLayouts(ctx.assets.open("KeyboardLayouts.json").bufferedReader().readText()).also { cached = it }
        }
    }
}
