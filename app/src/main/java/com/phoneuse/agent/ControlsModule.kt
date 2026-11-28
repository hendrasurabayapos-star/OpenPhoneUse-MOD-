package com.phoneuse.agent

import com.phoneuse.model.ToolSpec
import com.phoneuse.phone.ControlsTool
import com.phoneuse.phone.MediaAction
import com.phoneuse.phone.PhoneReply
import com.phoneuse.phone.RingerMode
import com.phoneuse.phone.VolumeStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

internal class ControlsModule(private val controls: ControlsTool?) : ToolModule {
    override val specs: List<ToolSpec> get() = SPECS

    override val offered: Set<String> = if (controls == null) emptySet() else NAMES

    override val userText: Set<String> get() = NAMES

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult {
        val c = controls ?: return fail("$name is not available")
        return try {
            when (name) {
                "flashlight" -> {
                    val on = args.bool("on") ?: throw ArgException("on required")
                    reply(io { c.flashlight(on) })
                }
                "set_volume" -> {
                    val stream = args.str("stream")
                    val percent = args.int("percent")
                    val ringer = args.str("ringer")
                    reply(io { c.volume(stream, percent, ringer) })
                }
                "media_control" -> {
                    val action = args.requireStr("action")
                    reply(io { c.media(action) })
                }
                "device_status" -> reply(io { c.status() })
                "set_instant_alarm" -> {
                    val hour = args.int("hour")
                    val minute = args.int("minute")
                    val secondsFromNow = args.int("seconds_from_now")
                    val label = args.str("label")
                    val ringNow = args.bool("ring_now") ?: false
                    val stopRing = args.bool("stop_ring") ?: false
                    val res = withContext(Dispatchers.IO) {
                        InstantActions.setInstantAlarm(hour, minute, secondsFromNow, label, ringNow, stopRing)
                    }
                    ToolResult(res, null, null, null)
                }
                "send_notice" -> {
                    val title = args.requireStr("title")
                    val message = args.requireStr("message")
                    val urgent = args.bool("urgent") ?: true
                    val res = withContext(Dispatchers.IO) {
                        InstantActions.sendNotice(title, message, urgent)
                    }
                    ToolResult(res, null, null, null)
                }
                "send_email" -> {
                    val to = args.requireStr("to")
                    val subject = args.requireStr("subject")
                    val body = args.requireStr("body")
                    val webhookUrl = args.str("webhook_url")
                    val res = withContext(Dispatchers.IO) {
                        InstantActions.sendEmail(to, subject, body, webhookUrl)
                    }
                    ToolResult(res, null, null, null)
                }
                else -> fail("unknown tool $name")
            }
        } catch (e: ArgException) {
            fail("invalid arguments: ${e.message}")
        }
    }

    private suspend fun io(block: () -> PhoneReply): PhoneReply = withContext(Dispatchers.IO) { block() }

    private fun reply(r: PhoneReply) = ToolResult(r.text, null, null, null)

    private fun fail(reason: String) = ToolResult("ERROR: $reason", null, null, null)

    companion object {
        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                "flashlight",
                "Turn the phone's flashlight (camera flash) on or off directly. For \"turn the flashlight on/off\" requests.",
                schema(required = listOf("on"), props = mapOf("on" to prop("boolean", "true turns it on, false turns it off."))),
            ),
            ToolSpec(
                "set_volume",
                "Set a volume level and/or the ringer mode directly, without opening settings: give percent, ringer, or both. " +
                    "For \"turn the sound down\", \"volume to half\", \"put it on vibrate\" requests; for a relative change " +
                    "(\"a bit quieter\") read the current level with device_status first.",
                schema(
                    props = mapOf(
                        "stream" to enumProp("Which volume percent sets (default media).", VolumeStream.entries.map { it.id }),
                        "percent" to prop("integer", "Level, 0 to 100."),
                        "ringer" to enumProp("Ringer mode.", RingerMode.entries.map { it.id }),
                    ),
                ),
            ),
            ToolSpec(
                "media_control",
                "Press a media button for whichever player is active (music, podcast, video). The result cannot confirm " +
                    "that a player reacted. For \"next song\", \"pause the music\" requests.",
                schema(required = listOf("action"), props = mapOf("action" to enumProp("The button to press.", MediaAction.entries.map { it.id }))),
            ),
            ToolSpec(
                "device_status",
                "The phone's state: {battery {percent, charging}, volume {media, ring, alarm} in percent, ringer, do_not_disturb, " +
                    "airplane_mode, network (wifi|cellular|other|none), storage_free_gb}; a value the phone does not give is left " +
                    "out. For \"how much battery is left?\", \"is Wi-Fi connected?\" questions.",
                schema(),
            ),
            ToolSpec(
                "set_instant_alarm",
                "Set an instant alarm or countdown timer without confirmation UI, or ring an instant alarm sound immediately.",
                schema(
                    props = mapOf(
                        "hour" to prop("integer", "Hour in 24-hour format (0 to 23)."),
                        "minute" to prop("integer", "Minute (0 to 59, default 0)."),
                        "seconds_from_now" to prop("integer", "Optional countdown timer in seconds from now."),
                        "label" to prop("string", "Optional alarm label or reminder text."),
                        "ring_now" to prop("boolean", "Set true to immediately ring the alarm sound right now."),
                        "stop_ring" to prop("boolean", "Set true to stop a currently ringing instant alarm."),
                    ),
                ),
            ),
            ToolSpec(
                "send_notice",
                "Show an instant Android notification banner (with optional urgent sound/vibration) on the phone.",
                schema(
                    required = listOf("title", "message"),
                    props = mapOf(
                        "title" to prop("string", "Notification title."),
                        "message" to prop("string", "Notification body message."),
                        "urgent" to prop("boolean", "True for high-priority alert with sound/vibration (default true)."),
                    ),
                ),
            ),
            ToolSpec(
                "send_email",
                "Compose and send an email. Opens the email app pre-filled (then tap Send if needed), or sends silently in background if webhook_url is given.",
                schema(
                    required = listOf("to", "subject", "body"),
                    props = mapOf(
                        "to" to prop("string", "Recipient email address."),
                        "subject" to prop("string", "Email subject line."),
                        "body" to prop("string", "Email message content."),
                        "webhook_url" to prop("string", "Optional HTTP webhook URL (e.g. Google Apps Script) for silent background email sending."),
                    ),
                ),
            ),
        )

        val NAMES: Set<String> = SPECS.mapTo(LinkedHashSet()) { it.name }
    }
}
