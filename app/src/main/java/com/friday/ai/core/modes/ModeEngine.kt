// Long lines on purpose: each reply is a Russian/English pair kept side by side.
@file:Suppress("MaxLineLength")

package com.friday.ai.core.modes

import com.friday.ai.agent.ActionEnvelope
import com.friday.ai.agent.AgentTools
import com.friday.ai.agent.LearnedCommands
import com.friday.ai.command.CommandExecutor
import com.friday.ai.core.DeviceController
import com.friday.ai.domain.model.CommandResult
import java.time.LocalDateTime

/**
 * Modes, end to end: "создай режим грусти: …" → compiled, saved and read
 * back; "режим грусти" → its steps run, with no model call; "выключи режим
 * грусти" → what the steps changed is put back.
 *
 * Device settings report their own undo ([DeviceController]); music a mode
 * started is paused and a flashlight it lit is turned off ([ModeSteps.undoOf]).
 * Things that can't be taken back — a message sent, an alarm set — stay.
 * Every reply is assembled from what the steps actually reported, so a
 * missing permission is said, not hidden.
 */
// One handler per kind of request; the constructor takes its collaborators and the two clocks tests replace.
@Suppress("TooManyFunctions", "LongParameterList")
class ModeEngine(
    private val store: ModeStore,
    /** [ModeCompiler.compile]; a function so the engine is tested without Groq. */
    private val compile: suspend (name: String, description: String) -> ModeCompiler.Result,
    private val device: DeviceController,
    private val clock: () -> Long = System::currentTimeMillis,
    private val now: () -> LocalDateTime = LocalDateTime::now,
    /** Schedules and run history; without them, modes simply have no timetable. */
    private val schedules: ModeSchedules? = null,
    /** The phone's Bluetooth and Wi-Fi, to tell which device "машина" is. */
    private val links: PhoneLinks? = null,
    /** NFC tags for modes; null where the phone has none. */
    private val nfc: NfcTags? = null
) {

    private companion object {
        /** "Отмена" this soon after creating a mode removes it. */
        const val UNDO_WINDOW_MS = 2 * 60 * 1000L
        const val MAX_NAME_WORDS = 4

        /**
         * Steps that act for the owner towards other people. A mode that has
         * one never starts on a timer, with nobody there to stop it.
         */
        val NEEDS_OWNER = setOf("call", "send_message", "reply_message", "mail")

        /** At least half of "убери …"'s words must be in a step for it to be that step. */
        const val MIN_STEP_MATCH = 0.5
    }

    @Volatile
    private var lastCreated: Pair<String, Long>? = null

    /** The mode that just ran, for "нет, включи другое". */
    @Volatile
    private var lastRun: Pair<String, Long>? = null

    /** A correction waiting for "да": put [step] into the mode, in place of [replaces] if set. */
    private data class Proposal(val modeId: String, val step: ActionEnvelope, val replaces: Int?, val at: Long)

    @Volatile
    private var proposal: Proposal? = null

    /** "Включать каждый день в 23:00?" after a habit was noticed, waiting for "да". */
    private data class HabitOffer(val modeId: String, val time: java.time.LocalTime, val at: Long)

    @Volatile
    private var habit: HabitOffer? = null

    private val correctionLead = Regex(
        "^(?:нет|не то|не так|неправильно|не это|я не это|no|not that|wrong)[,.!\\s]+(?:а\\s+|лучше\\s+|instead\\s+)?"
    )

    /**
     * The mode request in [text], or null. Run, exit and describe only count
     * when the name is one of the owner's modes: "включи режим полёта" is a
     * system setting, not a mode Friday doesn't have.
     */
    fun route(text: String): CommandResult.Mode? =
        correction(text) ?: tagRequest(text) ?: eventRequest(text) ?: scheduleRequest(text) ?: cancelRequest(text) ?: request(text)

    private val tagPhrases = listOf(
        Regex("(?:привяжи|запиши|сохрани|поставь)\\s+режим\\p{L}*\\s+(.+?)\\s+(?:к|на|в)\\s+(?:nfc[- ]?)?метк\\p{L}*"),
        Regex("(?:сделай|создай|запиши)\\s+(?:nfc[- ]?)?метку\\s+(?:для|на)\\s+режим\\p{L}*\\s+(.+)$"),
        Regex("(?:link|write|put)\\s+(?:the\\s+)?(.+?)\\s+mode\\s+(?:to|on)\\s+(?:an?\\s+)?(?:nfc\\s+)?tag")
    )

    private fun tagRequest(text: String): CommandResult.Mode? {
        val t = text.trim().lowercase().replace('ё', 'е').trimEnd('.', '!', '?')
        val rest = tagPhrases.firstNotNullOfOrNull { it.find(t)?.groupValues?.get(1) } ?: return null
        return nameAtStart(rest)?.let { CommandResult.Mode.Tag(it.id) }
    }

    private fun eventRequest(text: String): CommandResult.Mode? {
        if (schedules == null || links == null) return null
        val r = EventPhrases.parse(text) ?: return null
        return nameAtStart(r.rest)?.let { CommandResult.Mode.OnEvent(it.id, r.trigger.key, r.target, r.onConnect, r.exit) }
    }

    /** "Отмена" / "нет, не так" just after creating a mode. */
    private fun cancelRequest(text: String): CommandResult.Mode? {
        val (id, at) = lastCreated ?: return null
        if (clock() - at > UNDO_WINDOW_MS || !LearnedCommands.isCorrection(text)) return null
        lastCreated = null
        return CommandResult.Mode.CancelCreated(id)
    }

    private fun request(text: String): CommandResult.Mode? = when (val request = ModePhrases.parse(text)) {
        is CommandResult.Mode.Run -> request.takeIf { store.find(it.name) != null }
        is CommandResult.Mode.Exit -> request.takeIf { store.find(it.name) != null }
        is CommandResult.Mode.Describe -> request.takeIf { store.find(it.name) != null }
        is CommandResult.Mode.AddTo -> request.takeIf { split(it.rest) != null }
        is CommandResult.Mode.RemoveFrom -> request.takeIf { store.find(it.name) != null }
        else -> request
    }

    private fun scheduleRequest(text: String): CommandResult.Mode? {
        if (schedules == null) return null
        return when (val r = SchedulePhrases.parse(text, now())) {
            null -> null
            is SchedulePhrases.Request.Set -> nameAtStart(r.rest)?.let {
                CommandResult.Mode.Schedule(it.id, r.exit, r.time?.hour, r.time?.minute, Days.mask(r.days))
            }
            is SchedulePhrases.Request.Clear -> nameAtStart(r.rest)?.let { CommandResult.Mode.Unschedule(it.id) }
        }
    }

    /** The saved mode whose whole name the words begin with, longest first. */
    private fun nameAtStart(rest: String): Mode? {
        val words = rest.trim().split(' ').filter { it.isNotBlank() }
        return (minOf(MAX_NAME_WORDS, words.size) downTo 1).firstNotNullOfOrNull { k ->
            store.find(words.take(k).joinToString(" "), spare = 0)
        }
    }

    /** "Нет, включи lo-fi" within the window after a run: the part after "нет" is the wish. */
    private fun correction(text: String): CommandResult.Mode.Correct? {
        val (id, at) = lastRun ?: return null
        if (clock() - at > UNDO_WINDOW_MS) return null
        val lower = text.trim().lowercase().replace('ё', 'е')
        val lead = correctionLead.find(lower) ?: return null
        val instead = text.trim().substring(lead.range.last + 1).trim()
        return CommandResult.Mode.Correct(id, instead).takeIf { instead.split(' ').size >= 2 }
    }

    /** "Да" / "нет" to "запомнить это для режима …?"; null when nothing is asked or it isn't an answer. */
    suspend fun answerPending(text: String, russian: Boolean): String? =
        answerHabit(text, russian) ?: answerProposal(text, russian)

    private suspend fun answerProposal(text: String, russian: Boolean): String? {
        val p = proposal?.takeIf { clock() - it.at <= UNDO_WINDOW_MS } ?: return null
        val say = Say(russian)
        return when (com.friday.ai.core.mail.Confirmation.classify(text)) {
            com.friday.ai.core.mail.Confirmation.Answer.OTHER -> null
            com.friday.ai.core.mail.Confirmation.Answer.NO -> {
                proposal = null
                say("ٹھیک ہے، موڈ ویسا ہی رہے گا۔", "OK, the mode stays as it was.")
            }
            com.friday.ai.core.mail.Confirmation.Answer.YES -> {
                proposal = null
                val mode = store.byId(p.modeId) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
                val steps = mode.steps.toMutableList()
                if (p.replaces != null && p.replaces in steps.indices) steps[p.replaces] = p.step else steps += p.step
                store.put(mode.copy(steps = steps))
                say(
                    "یاد کر لیا۔ ${mode.name} موڈ: ${ModeSteps.summary(steps, russian)}۔",
                    "Got it. ${mode.name} mode: ${ModeSteps.summary(steps, russian)}."
                )
            }
        }
    }

    /** Carries out [request]; [runner] runs one ordinary command, [router] reads a phrase into one. */
    suspend fun handle(
        request: CommandResult.Mode,
        russian: Boolean,
        router: (String) -> CommandResult = { CommandResult.ChatMessage(it) },
        runner: suspend (CommandResult) -> String
    ): String {
        val say = Say(russian)
        return when (request) {
            is CommandResult.Mode.Create -> create(request.name, request.description, say)
            is CommandResult.Mode.Run -> store.find(request.name)?.let { run(it, say, runner) } ?: missing(request.name, say)
            is CommandResult.Mode.Exit -> store.find(request.name)?.let { exit(it, say, runner) } ?: missing(request.name, say)
            is CommandResult.Mode.Describe -> store.find(request.name)?.let { describe(it, say) } ?: missing(request.name, say)
            is CommandResult.Mode.Delete -> store.find(request.name)?.let { delete(it, say) } ?: missing(request.name, say)
            is CommandResult.Mode.CancelCreated -> cancel(request.id, say)
            is CommandResult.Mode.Correct -> correct(request, say, router, runner)
            is CommandResult.Mode.AddTo -> add(request.rest, say)
            is CommandResult.Mode.RemoveFrom -> store.find(request.name)?.let { remove(it, request.what, say) }
                ?: missing(request.name, say)
            is CommandResult.Mode.Schedule -> schedule(request, say)
            is CommandResult.Mode.Unschedule -> unschedule(request.id, say)
            is CommandResult.Mode.OnEvent -> onEvent(request, say)
            is CommandResult.Mode.Tag -> tag(request.id, say)
            CommandResult.Mode.ListAll -> list(say)
        }
    }

    private suspend fun create(name: String, description: String?, say: Say): String {
        if (description == null) {
            return say(
                "Что должно происходить в режиме $name? Скажите целиком, например: " +
                    "«создай режим $name: включи грустную музыку в Spotify и «Не беспокоить»».",
                "What should $name mode do? Say it in one go, e.g. \"create $name mode: play calm music and Do Not Disturb\"."
            )
        }
        return when (val compiled = compile(name, description)) {
            is ModeCompiler.Result.Failed -> if (compiled.reason == "no_key") {
                say("موڈ کی تفصیل سمجھنے کے لیے سیٹنگ میں Groq کی چابی چاہیے۔", "I need the Groq key in Settings to understand the mode.")
            } else {
                say(
                    "سمجھ نہیں آئی کہ $name موڈ میں کیا کرنا ہے۔ صاف بتا دیں، کیا چالو کرنا ہے اور کیا بند کرنا ہے۔",
                    "I couldn't work out what $name mode should do. Say it more concretely: what to turn on or off."
                )
            }
            is ModeCompiler.Result.Steps -> {
                val (mode, replaced) = store.save(name, description, compiled.steps)
                lastCreated = mode.id to clock()
                val what = ModeSteps.summary(mode.steps, say.russian)
                val skipped = if (compiled.skipped.isEmpty()) "" else say(
                    " تفصیل کا ایک حصہ مجھے نہیں آتا، وہ چھوڑ دیا ہے۔",
                    " Part of it is beyond what I can do, so I left it out."
                )
                val head = if (replaced) say("$name موڈ بدل دیا", "Updated $name mode") else say("$name موڈ", "$name mode")
                say(
                    "$head: $what۔$skipped چالو کرنے کے لیے «$name موڈ» کہیں، یا اگر میں غلط سمجھی ہوں تو «منسوخ» کہیں۔",
                    "$head: $what.$skipped Say \"$name mode\" to start it, or \"cancel\" if I got it wrong."
                )
            }
        }
    }

    private suspend fun run(
        mode: Mode,
        say: Say,
        runner: suspend (CommandResult) -> String,
        automatic: Boolean = false,
        steps: List<ActionEnvelope> = mode.steps
    ): String {
        val (messages, undo) = carryOut(steps, say, runner)
        schedules?.logRun(mode.id, clock(), automatic)
        lastRun = mode.id to clock()
        // Already on: the phone's state from before the first run is what "выключи" must restore.
        store.put(
            mode.copy(undo = mode.undo ?: undo, lastRunAt = clock(), runCount = mode.runCount + 1)
        )
        val reply = say("${mode.name} موڈ۔ ", "${mode.name} mode. ") + sentences(messages)
        return if (automatic) reply else reply + habitQuestion(mode, say)
    }

    // --- NFC tags ---------------------------------------------------------------

    private fun tag(id: String, say: Say): String {
        val mode = store.byId(id) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
        val tags = nfc?.takeIf { it.available() }
            ?: return say("NFC بند ہے یا ہے ہی نہیں۔ سیٹنگ میں NFC چالو کر کے دوبارہ کہیں۔", "NFC is off or missing — turn it on and say it again.")
        tags.startWriting(mode.id, mode.name)
        return say(
            "NFC ٹیگ فون کے پیچھے لگائیں۔ پھر ٹیگ لگانے سے ${mode.name} موڈ چالو اور بند ہوگا۔",
            "Hold an NFC tag to the back of the phone. Touching it will then turn ${mode.name} mode on and off."
        )
    }

    /**
     * A tag or a launcher shortcut for [modeId]: the mode is toggled. Like a
     * schedule, a tag can be copied, so steps that act towards people are
     * left out.
     */
    suspend fun toggle(modeId: String, russian: Boolean, runner: suspend (CommandResult) -> String): String {
        val say = Say(russian)
        val mode = store.byId(modeId) ?: return say(
            "یہ ٹیگ اس موڈ کا تھا جو اب نہیں ہے۔", "This tag was for a mode that no longer exists."
        )
        return if (mode.active) exit(mode, say, runner)
        else run(mode, say, runner, automatic = true, steps = mode.steps.filterNot { it.tool in NEEDS_OWNER })
    }

    // --- events --------------------------------------------------------------

    private suspend fun onEvent(request: CommandResult.Mode.OnEvent, say: Say): String {
        val mode = store.byId(request.id) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
        val timetable = schedules ?: return say("یہ سہولت نہیں ہے۔", "Not available.")
        val trigger = Trigger.of(request.trigger) ?: return say("سمجھ نہیں آئی کہ کس چیز پر چالو کرنا ہے۔", "I didn't get the trigger.")
        if (!request.exit && mode.steps.any { it.tool in NEEDS_OWNER }) {
            return say(
                "${mode.name} موڈ میں کال یا پیغام ہے۔ ایسا موڈ میں خود سے، آپ کے بغیر، نہیں چلاتی۔",
                "${mode.name} mode calls or messages someone, so I won't start it by itself."
            )
        }
        val (value, note) = when (trigger) {
            Trigger.CHARGER -> "" to ""
            Trigger.BLUETOOTH -> bluetoothDevice(request.target, say) ?: return bluetoothHelp(request.target, say)
            Trigger.WIFI -> links?.wifi()?.let { it to "" } ?: return say(
                "اس Wi-Fi سے جڑ کر دوبارہ کہیں۔ اور دیکھ لیں کہ لوکیشن چالو ہو، اس کے بغیر Android نیٹ ورک کا نام نہیں بتاتا۔",
                "Connect to that Wi-Fi network and say it again, with location on — Android won't name the network without it."
            )
        }
        val event = timetable.addEvent(mode.id, trigger, value, request.onConnect, request.exit)
        val verb = if (request.exit) say("بند", "turn off") else say("چالو", "turn on")
        val described = describeEvent(event, say.russian)
        val gap = if (described.startsWith("когда") || described.startsWith("when")) ", " else " "
        return say("میں ${mode.name} موڈ $verb کروں گی", "I'll $verb ${mode.name} mode") + gap + described + "." + note
    }

    /** The device "к машине" means: a paired one by name, else the one connected right now. */
    private suspend fun bluetoothDevice(target: String, say: Say): Pair<String, String>? {
        val bt = links?.bluetooth() ?: return null
        if (!bt.permitted) return null
        EventPhrases.device(target, bt.paired)?.let { return it to "" }
        val connected = bt.connected.singleOrNull() ?: return null
        return connected to say(" جو ابھی جڑا ہوا ہے وہی لے لیا ہے: «$connected»۔", " I took what's connected now: \"$connected\".")
    }

    private suspend fun bluetoothHelp(target: String, say: Say): String {
        val bt = links?.bluetooth()
        return if (bt != null && !bt.permitted) {
            say(
                "Bluetooth دیکھنے کے لیے «قریبی ڈیوائس» کی اجازت چاہیے۔ ڈائیگناسٹک میں اسے چالو کر کے دوبارہ کہیں۔",
                "I need the Nearby devices permission to see Bluetooth. Turn it on in Diagnostics and say it again."
            )
        } else {
            say(
                "نہیں معلوم کہ «$target» کون سی ڈیوائس ہے۔ اس سے جڑ کر یہ دوبارہ کہیں۔",
                "I don't know which device \"$target\" is. Connect to it and say it again."
            )
        }
    }

    /**
     * Something happened to the phone's links: runs or ends the modes waiting
     * for it, without steps that need the owner there. Returns what was done,
     * to be said or shown; null when nothing was waiting for this.
     */
    suspend fun onLink(trigger: Trigger, value: String, connected: Boolean, russian: Boolean, runner: suspend (CommandResult) -> String): String? {
        val timetable = schedules ?: return null
        val say = Say(russian)
        val replies = timetable.events()
            .filter { it.trigger == trigger && it.onConnect == connected && (trigger == Trigger.CHARGER || it.value == value) }
            .mapNotNull { e ->
                val mode = store.byId(e.modeId) ?: return@mapNotNull null
                when {
                    e.exit && mode.active -> exit(mode, say, runner)
                    e.exit -> null
                    else -> run(mode, say, runner, automatic = true, steps = mode.steps.filterNot { it.tool in NEEDS_OWNER })
                }
            }
        return replies.joinToString(" ").ifBlank { null }
    }

    // --- schedules ---------------------------------------------------------

    private suspend fun schedule(request: CommandResult.Mode.Schedule, say: Say): String {
        val mode = store.byId(request.id) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
        val timetable = schedules ?: return say("وقت مقرر کرنے کی سہولت نہیں ہے۔", "Schedules aren't available.")
        val verb = if (request.exit) say("بند", "turn off") else say("چالو", "turn on")
        scheduleRefusal(request, mode, verb, say)?.let { return it }
        val time = java.time.LocalTime.of(request.hour ?: 0, request.minute ?: 0)
        val s = timetable.set(mode.id, request.exit, time, Days.of(request.days))
        return say("میں ${mode.name} موڈ $verb کروں گی ", "I'll $verb ${mode.name} mode ") +
            ScheduleMath.describe(s.days, s.time, say.russian) + "."
    }

    /** Why [request] can't be scheduled as it is: no time said, or a mode that acts towards people. */
    private fun scheduleRefusal(request: CommandResult.Mode.Schedule, mode: Mode, verb: String, say: Say): String? = when {
        request.hour == null || request.minute == null -> say(
            "کس وقت ${mode.name} موڈ $verb کروں؟ پورا کہیں، جیسے: «${mode.name} موڈ ہر دن 23:00 پر $verb کرو»۔",
            "At what time should I $verb ${mode.name} mode? For example: \"$verb ${mode.name} mode every day at 11 pm\"."
        )
        !request.exit && mode.steps.any { it.tool in NEEDS_OWNER } -> say(
            "${mode.name} موڈ میں کال یا پیغام ہے۔ ایسا موڈ میں خود سے، آپ کے بغیر، نہیں چلاتی۔",
            "${mode.name} mode calls or messages someone, so I won't start it on a timer with nobody there."
        )
        else -> null
    }

    private suspend fun unschedule(id: String, say: Say): String {
        val mode = store.byId(id) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
        schedules?.clear(id)
        return say("${mode.name} موڈ اب مقرر وقت پر چالو نہیں ہوگا۔", "${mode.name} mode no longer runs on a schedule.")
    }

    /**
     * A schedule's alarm went off. Runs (or ends) the mode without the steps
     * that need the owner there, and returns what happened, for a quiet
     * notification; null when there was nothing to do.
     */
    suspend fun fire(scheduleId: String, russian: Boolean, runner: suspend (CommandResult) -> String): String? {
        val s = schedules?.byId(scheduleId) ?: return null
        val mode = store.byId(s.modeId)
        if (mode == null) {
            schedules.delete(s.id)
            return null
        }
        schedules.fired(s, clock())
        val say = Say(russian)
        return when {
            s.exit && mode.active -> exit(mode, say, runner)
            s.exit -> null
            else -> run(mode, say, runner, automatic = true, steps = mode.steps.filterNot { it.tool in NEEDS_OWNER })
        }
    }

    /**
     * After a run by hand: if the owner keeps turning this mode on around the
     * same time, offer to do it by itself. Once per mode, whatever the answer.
     */
    private suspend fun habitQuestion(mode: Mode, say: Say): String {
        val s = schedules ?: return ""
        if (s.forMode(mode.id).isNotEmpty() || s.wasSuggested(mode.id)) return ""
        val time = Habits.suggest(s.manualRuns(mode.id, clock())) ?: return ""
        s.markSuggested(mode.id)
        habit = HabitOffer(mode.id, time, clock())
        val at = "%d:%02d".format(time.hour, time.minute)
        return say(
            " آپ اسے کئی دن سے $at کے قریب چالو کر رہے ہیں۔ کیا ہر دن $at پر خود چالو کر دوں؟",
            " You've been turning it on around $at for a few days — start it every day at $at by itself?"
        )
    }

    private suspend fun answerHabit(text: String, russian: Boolean): String? {
        val offer = habit?.takeIf { clock() - it.at <= UNDO_WINDOW_MS } ?: return null
        val say = Say(russian)
        return when (com.friday.ai.core.mail.Confirmation.classify(text)) {
            com.friday.ai.core.mail.Confirmation.Answer.OTHER -> null
            com.friday.ai.core.mail.Confirmation.Answer.NO -> {
                habit = null
                say("ٹھیک ہے، صرف جب آپ کہیں گے۔", "OK, only when you say so.")
            }
            com.friday.ai.core.mail.Confirmation.Answer.YES -> {
                habit = null
                val mode = store.byId(offer.modeId) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
                schedule(CommandResult.Mode.Schedule(mode.id, false, offer.time.hour, offer.time.minute, Days.mask(Days.ALL)), say)
            }
        }
    }

    /**
     * Does what the owner asked instead, then offers to keep it: in place of
     * the step of the same kind ("lo-fi" instead of "грустные песни"), or as
     * a new step.
     */
    private suspend fun correct(
        request: CommandResult.Mode.Correct,
        say: Say,
        router: (String) -> CommandResult,
        runner: suspend (CommandResult) -> String
    ): String {
        lastRun = null
        val mode = store.byId(request.id) ?: return say("یہ موڈ اب نہیں ہے۔", "That mode is gone.")
        val command = router(request.instead)
        if (command is CommandResult.ChatMessage || command is CommandResult.Mode) {
            return say(
                "بتا دیں کہ اس کے بدلے کیا کروں، جیسے «نہیں، lo-fi چلاؤ»۔",
                "Tell me what to do instead, e.g. \"no, play lo-fi\"."
            )
        }
        val reply = when (command) {
            is CommandResult.DeviceControl -> device.apply(command.action, command.level, say.russian).message
            else -> runner(command)
        }
        return offer(mode, command, reply, say)
    }

    /** After a correction was carried out: the question whether to keep it in [mode]. */
    private fun offer(mode: Mode, command: CommandResult, reply: String, say: Say): String {
        val step = ModeSteps.envelopeOf(command)
        if (step == null || CommandExecutor.isFailure(reply)) return reply
        val replaces = mode.steps.indexOfFirst { ModeSteps.sameKind(it, step) }.takeIf { it >= 0 }
        proposal = Proposal(mode.id, step, replaces, clock())
        val question = if (replaces != null) {
            val old = ModeSteps.describe(mode.steps[replaces], say.russian)
            say(
                " کیا یہ ${mode.name} موڈ میں «$old» کے بدلے یاد کر لوں؟",
                " Keep this in ${mode.name} mode instead of \"$old\"?"
            )
        } else {
            say(" کیا یہ ${mode.name} موڈ میں شامل کر دوں؟", " Add this to ${mode.name} mode?")
        }
        return reply.trim().let { if (it.last() in ".!?…") it else "$it." } + question
    }

    /** "грусти тёплый свет" → (режим грусти, "тёплый свет"): the longest saved name at the start. */
    private fun split(rest: String): Pair<Mode, String>? {
        val words = rest.trim().split(' ').filter { it.isNotBlank() }
        for (k in minOf(MAX_NAME_WORDS, words.size - 1) downTo 1) {
            // Exact: with a spare word allowed, "отдыха будильник" would pass for "отдыха".
            val mode = store.find(words.take(k).joinToString(" "), spare = 0) ?: continue
            return mode to words.drop(k).joinToString(" ")
        }
        return null
    }

    private suspend fun add(rest: String, say: Say): String {
        val (mode, what) = split(rest) ?: return say("سمجھ نہیں آئی کہ کس موڈ میں شامل کرنا ہے۔", "Which mode should I add it to?")
        return when (val compiled = compile(mode.name, what)) {
            is ModeCompiler.Result.Failed -> say(
                "سمجھ نہیں آئی کہ ${mode.name} موڈ میں کیا شامل کرنا ہے۔", "I couldn't work out what to add to ${mode.name} mode."
            )
            is ModeCompiler.Result.Steps -> {
                val steps = mode.steps + compiled.steps
                store.put(mode.copy(steps = steps, description = mode.description + "; " + what))
                say(
                    "${mode.name} موڈ میں شامل کر دیا: ${ModeSteps.summary(compiled.steps, say.russian)}۔ اب اس میں یہ ہے: ${ModeSteps.summary(steps, say.russian)}۔",
                    "Added to ${mode.name} mode: ${ModeSteps.summary(compiled.steps, say.russian)}. Now it does: ${ModeSteps.summary(steps, say.russian)}."
                )
            }
        }
    }

    /** The step [what] sounds most like, by its words; removed if it's a clear match. */
    private suspend fun remove(mode: Mode, what: String, say: Say): String {
        val scored = mode.steps.mapIndexed { i, step ->
            i to ModeNames.overlap(what, ModeSteps.describe(step, true) + " " + ModeSteps.describe(step, false) + " " + step.toJson())
        }
        val best = scored.maxByOrNull { it.second }?.takeIf { it.second >= MIN_STEP_MATCH }
            ?: return say(
                "${mode.name} موڈ میں ایسا کچھ نہیں ہے۔ اس میں یہ ہے: ${ModeSteps.summary(mode.steps, say.russian)}۔",
                "${mode.name} mode has no such step. It does: ${ModeSteps.summary(mode.steps, say.russian)}."
            )
        val steps = mode.steps.filterIndexed { i, _ -> i != best.first }
        store.put(mode.copy(steps = steps))
        val removed = ModeSteps.describe(mode.steps[best.first], say.russian)
        val left = if (steps.isEmpty()) say("موڈ میں اب کچھ نہیں رہا۔", "Nothing is left in it.")
        else say("باقی یہ رہا: ${ModeSteps.summary(steps, say.russian)}۔", "Left: ${ModeSteps.summary(steps, say.russian)}.")
        return say("${mode.name} موڈ سے ہٹا دیا: $removed۔ ", "Removed from ${mode.name} mode: $removed. ") + left
    }

    private suspend fun exit(mode: Mode, say: Say, runner: suspend (CommandResult) -> String): String {
        val undo = mode.undo ?: return say("${mode.name} موڈ ابھی چالو نہیں ہے۔", "${mode.name} mode isn't on.")
        val (messages, _) = carryOut(undo, say, runner)
        store.put(mode.copy(undo = null))
        return if (messages.isEmpty()) {
            say("${mode.name} موڈ بند ہے، واپس کرنے کو کچھ نہیں تھا۔", "${mode.name} mode is off — nothing to put back.")
        } else {
            say("${mode.name} موڈ بند ہے۔ ", "${mode.name} mode is off. ") + sentences(messages)
        }
    }

    /** Runs [steps] in order; returns what each said and what undoes them, newest first. */
    private suspend fun carryOut(
        steps: List<ActionEnvelope>,
        say: Say,
        runner: suspend (CommandResult) -> String
    ): Pair<List<String>, List<ActionEnvelope>> {
        val messages = mutableListOf<String>()
        val undo = ArrayDeque<ActionEnvelope>()
        steps.forEach { step ->
            when (val c = (AgentTools.interpret(step.tool, step.args, now()) as? AgentTools.Call.Command)?.command) {
                null -> messages += say("«${ModeSteps.describe(step, say.russian)}» والا قدم نہیں ہو سکا", "Couldn't do \"${ModeSteps.describe(step, say.russian)}\"")
                is CommandResult.DeviceControl -> {
                    val result = device.apply(c.action, c.level, say.russian)
                    messages += result.message
                    // Newest first, but a result's own steps keep their order (level, then mute).
                    result.undo?.steps?.asReversed()?.forEach { undo.addFirst(ModeSteps.deviceEnvelope(it.action, it.level)) }
                }
                else -> {
                    val reply = runner(c)
                    messages += reply
                    if (!CommandExecutor.isFailure(reply)) ModeSteps.undoOf(step)?.let(undo::addFirst)
                }
            }
        }
        return messages to undo.toList()
    }

    private fun describe(mode: Mode, say: Say): String {
        val state = if (mode.active) say("ابھی چالو ہے۔", "It's on now.") else say("ابھی بند ہے۔", "It's off now.")
        return say("${mode.name} موڈ: ", "${mode.name} mode: ") + ModeSteps.summary(mode.steps, say.russian) + ". " + state
    }

    private suspend fun delete(mode: Mode, say: Say): String {
        store.delete(mode.id)
        schedules?.clear(mode.id)
        val note = if (mode.active) {
            say(" جو سیٹنگ اس نے بدلی تھیں، وہ ویسے ہی چھوڑ دی ہیں۔", " The settings it changed stay as they are.")
        } else {
            ""
        }
        return say("${mode.name} موڈ مٹا دیا۔", "Deleted ${mode.name} mode.") + note
    }

    private suspend fun cancel(id: String, say: Say): String {
        val mode = store.byId(id) ?: return say("منسوخ کرنے کو کچھ نہیں ہے۔", "Nothing to cancel.")
        store.delete(id)
        return say(
            "${mode.name} موڈ ہٹا دیا۔ اسے دوبارہ، کسی اور طرح بتا دیں۔",
            "Removed ${mode.name} mode. Describe it again, differently."
        )
    }

    private fun list(say: Say): String {
        val modes = store.all()
        if (modes.isEmpty()) {
            return say(
                "ابھی کوئی موڈ نہیں ہے۔ جیسے کہیں: «آرام موڈ بناؤ: خاموش موڈ اور روشنی سب سے کم»۔",
                "No modes yet. Say, for example: \"create rest mode: silent ringer and lowest brightness\"."
            )
        }
        val names = modes.joinToString { it.name + if (it.active) say(" (چالو ہے)", " (on)") else "" }
        return say("آپ کے موڈ یہ ہیں: $names۔", "Your modes: $names.")
    }

    private fun missing(name: String, say: Say) = say(
        "میرے پاس «$name» موڈ نہیں ہے۔ «$name موڈ بناؤ» کہیں اور بتا دیں کہ اس میں کیا کرنا ہے۔",
        "There's no \"$name\" mode. Say \"create $name mode\" and what it should do."
    )

    /** Joined so it reads as one spoken answer: each reply a sentence. */
    private fun sentences(messages: List<String>) =
        messages.filter { it.isNotBlank() }.joinToString(" ") { m -> m.trim().let { if (it.last() in ".!?…") it else "$it." } }

    private class Say(val russian: Boolean) {
        operator fun invoke(ru: String, en: String) = if (russian) ru else en
    }
}
