// Long lines on purpose: each reply is a Russian/English pair kept side by side.
@file:Suppress("MaxLineLength")

package com.friday.ai.core.modes

import com.friday.ai.agent.ActionEnvelope
import com.friday.ai.domain.model.DeviceAction
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * A mode's steps in words, and what undoes the ones that aren't device
 * settings.
 *
 * Reading a mode back ("включу в Spotify грустные песни, «Не беспокоить»,
 * яркость 10 %") is how the owner checks that it was understood; the same
 * text is on the Modes screen.
 */
object ModeSteps {

    /** One step, in the owner's language. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // a phrase per tool, nothing more
    fun describe(e: ActionEnvelope, russian: Boolean): String {
        fun s(key: String) = (e.args[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        fun say(ru: String, en: String) = if (russian) ru else en
        return when (e.tool) {
            "phone_control" -> device(s("target"), s("state"), s("level"), russian)
            "play" -> {
                val query = s("query").orEmpty()
                val app = s("app")?.let { say(" $it میں", " in $it") }.orEmpty()
                say("«$query»$app چلاؤں گی", "play \"$query\"$app")
            }
            "media" -> when (s("action")) {
                "pause", "stop" -> say("موسیقی روک دوں گی", "pause the music")
                "next" -> say("اگلا ٹریک", "next track")
                "previous" -> say("پچھلا ٹریک", "previous track")
                else -> say("موسیقی پھر چلاؤں گی", "resume the music")
            }
            "flashlight" -> when (s("state")) {
                "on" -> say("ٹارچ چالو کروں گی", "turn the flashlight on")
                "off" -> say("ٹارچ بند کروں گی", "turn the flashlight off")
                else -> say("ٹارچ کی حالت بدل دوں گی", "toggle the flashlight")
            }
            "set_alarm" -> {
                val time = "%s:%02d".format(s("hour") ?: "?", s("minute")?.toIntOrNull() ?: 0)
                say("$time پر الارم", "alarm at $time")
            }
            "set_timer" -> {
                val minutes = (s("seconds")?.toIntOrNull() ?: 0) / SECONDS_PER_MINUTE
                say("$minutes منٹ کا ٹائمر", "a $minutes-minute timer")
            }
            "open_app" -> say("${s("name")} کھول رہی ہوں", "open ${s("name")}")
            "weather" -> say("موسم بتاؤں گی", "tell the weather")
            "briefing" -> say("صبح کا خلاصہ", "the morning briefing")
            "read_messages" -> say("نئے پیغام پڑھوں گی", "read new messages")
            "send_message" -> say("${s("contact")} کو لکھوں گی: «${s("text").orEmpty()}»", "message ${s("contact")}: \"${s("text").orEmpty()}\"")
            "call" -> say("${s("contact")} کو کال کروں گی", "call ${s("contact")}")
            "open_settings" -> say("открою настройки «${s("screen")}»", "open ${s("screen")} settings")
            "find_nearby" -> say("قریب تلاش کروں گی: ${s("query")}", "find nearby: ${s("query")}")
            "web_search" -> say("найду в интернете: ${s("question")}", "look up: ${s("question")}")
            "create_note" -> say("заметка «${s("text")}»", "a note \"${s("text")}\"")
            "camera" -> say("کیمرہ کھولوں گی", "open the camera")
            "voice_recorder" -> say("آواز ریکارڈر چالو کروں گی", "start the voice recorder")
            "run_mode" -> say("режим ${s("name")}", "${s("name")} mode")
            else -> e.tool
        }
    }

    private fun device(target: String?, state: String?, level: String?, russian: Boolean): String {
        fun say(ru: String, en: String) = if (russian) ru else en
        val on = state == "on"
        return when (target) {
            "volume" -> when {
                level != null -> say("آواز $level فیصد", "volume $level%")
                state == "off" -> say("آواز بند کروں گی", "mute")
                state == "up" -> say("آواز بڑھاؤں گی", "louder")
                state == "down" -> say("آواز گھٹاؤں گی", "quieter")
                else -> say("آواز چالو کروں گی", "unmute")
            }
            "dnd" -> if (on) say("«ڈسٹرب نہ کریں»", "Do Not Disturb") else say("«ڈسٹرب نہ کریں» بند کروں گی", "Do Not Disturb off")
            "ringer" -> when (state) {
                "silent", "off" -> say("مکمل خاموش", "fully silent")
                "vibrate" -> say("صرف وائبریشن", "vibrate only")
                else -> say("گھنٹی کی آواز چالو", "ringer on")
            }
            "brightness" -> when {
                level != null -> say("روشنی $level فیصد", "brightness $level%")
                state == "auto" -> say("خودکار روشنی", "auto-brightness")
                state == "up" -> say("روشنی بڑھاؤں گی", "brighter")
                else -> say("روشنی گھٹاؤں گی", "dimmer")
            }
            "wifi" -> if (on) say("Wi-Fi چالو کروں گی", "Wi-Fi on") else say("Wi-Fi بند کروں گی", "Wi-Fi off")
            "bluetooth" -> if (on) say("Bluetooth چالو کروں گی", "Bluetooth on") else say("Bluetooth بند کروں گی", "Bluetooth off")
            else -> say("فون کی سیٹنگ", "a phone setting")
        }
    }

    /** تمام اقدامات ایک جملے میں: "Spotify میں «…» چلاؤں گی، «ڈسٹرب نہ کریں»، روشنی 10 فیصد"۔ */
    fun summary(steps: List<ActionEnvelope>, russian: Boolean): String =
        steps.joinToString(", ") { describe(it, russian) }

    /**
     * What undoes [step], when it isn't a device setting (those report their
     * own undo): music started by a mode is paused when it ends, a flashlight
     * it turned on is turned off. Null when there is nothing sensible to undo
     * (a message sent, an alarm set).
     */
    fun undoOf(step: ActionEnvelope): ActionEnvelope? {
        fun s(key: String) = (step.args[key] as? JsonPrimitive)?.contentOrNull
        return when {
            step.tool == "play" && s("kind") != "video" -> envelope("media") { put("action", "pause") }
            step.tool == "media" && s("action") == "play" -> envelope("media") { put("action", "pause") }
            step.tool == "flashlight" && s("state") == "on" -> envelope("flashlight") { put("state", "off") }
            else -> null
        }
    }

    /**
     * The step that would do [command] again, for the commands a correction
     * can put into a mode; null for the rest.
     */
    fun envelopeOf(command: com.friday.ai.domain.model.CommandResult): ActionEnvelope? = when (command) {
        is com.friday.ai.domain.model.CommandResult.PlayMedia -> envelope("play") {
            put("query", command.query)
            put("kind", command.kind.name.lowercase())
            command.appHint?.let { put("app", it) }
        }
        is com.friday.ai.domain.model.CommandResult.DeviceControl -> deviceEnvelope(command.action, command.level)
        is com.friday.ai.domain.model.CommandResult.MediaControl ->
            envelope("media") { put("action", command.action.name.lowercase()) }
        is com.friday.ai.domain.model.CommandResult.Flashlight ->
            envelope("flashlight") { put("state", if (command.on) "on" else "off") }
        is com.friday.ai.domain.model.CommandResult.OpenApp -> envelope("open_app") { put("name", command.appName) }
        else -> null
    }

    /** Whether [b] does the same kind of thing as [a], so a correction replaces rather than adds. */
    fun sameKind(a: ActionEnvelope, b: ActionEnvelope): Boolean {
        if (a.tool != b.tool) return false
        if (a.tool != "phone_control") return true
        return (a.args["target"] as? JsonPrimitive)?.contentOrNull == (b.args["target"] as? JsonPrimitive)?.contentOrNull
    }

    /** The phone_control v2 envelope for a device action, as stored in a mode's undo list. */
    @Suppress("CyclomaticComplexMethod") // a mapping table
    fun deviceEnvelope(action: DeviceAction, level: Int?): ActionEnvelope {
        val (target, state) = when (action) {
            DeviceAction.VOLUME_UP -> "volume" to "up"
            DeviceAction.VOLUME_DOWN -> "volume" to "down"
            DeviceAction.VOLUME_SET -> "volume" to null
            DeviceAction.MUTE -> "volume" to "off"
            DeviceAction.UNMUTE -> "volume" to "on"
            DeviceAction.DND_ON -> "dnd" to "on"
            DeviceAction.DND_OFF -> "dnd" to "off"
            DeviceAction.RINGER_NORMAL -> "ringer" to "normal"
            DeviceAction.RINGER_VIBRATE -> "ringer" to "vibrate"
            DeviceAction.RINGER_SILENT -> "ringer" to "silent"
            DeviceAction.BRIGHTNESS_SET -> "brightness" to null
            DeviceAction.BRIGHTNESS_UP -> "brightness" to "up"
            DeviceAction.BRIGHTNESS_DOWN -> "brightness" to "down"
            DeviceAction.BRIGHTNESS_AUTO -> "brightness" to "auto"
            DeviceAction.WIFI_ON -> "wifi" to "on"
            DeviceAction.WIFI_OFF -> "wifi" to "off"
            DeviceAction.BLUETOOTH_ON -> "bluetooth" to "on"
            DeviceAction.BLUETOOTH_OFF -> "bluetooth" to "off"
            DeviceAction.OPEN_WIFI_PANEL -> "wifi" to null
            DeviceAction.OPEN_BLUETOOTH_PANEL -> "bluetooth" to null
        }
        return envelope("phone_control") {
            put("target", target)
            state?.let { put("state", it) }
            level?.let { put("level", it) }
        }
    }

    private fun envelope(tool: String, args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        ActionEnvelope(tool, buildJsonObject(args))

    private const val SECONDS_PER_MINUTE = 60
}
