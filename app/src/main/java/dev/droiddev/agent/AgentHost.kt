package dev.droiddev.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.droiddev.R
import dev.droiddev.runtime.LinuxRuntime
import java.io.File
import java.nio.file.Files

/**
 * The agent: a coding agent CLI ([AgentHarness]) from the Linux userland, run headless as one process
 * that takes its messages over stdin and stays open between turns, so background work can start a turn
 * of its own. Conversations are kept on disk ([AgentChats]), so a restart continues the same one.
 */
object AgentHost {
    sealed interface Entry {
        data class Asked(val text: String, val files: List<String> = emptyList()) : Entry
        data class Said(val text: String) : Entry
        data class Notice(val text: String) : Entry
        data class Thought(val text: String) : Entry
        /**
         * A tool call; [output] stays null until its result arrives. [parent] is the subagent call it was made under, if any.
         * [background]: the call starts work that can wake the CLI after its turn (run_in_background, Monitor).
         */
        data class Used(
            val id: String, val tool: String, val detail: String, val input: String = "", val output: String? = null, val failed: Boolean = false,
            val parent: String = "", val background: Boolean = false,
        ) : Entry
        data class Result(val id: String, val output: String, val failed: Boolean) : Entry
        /** [planned]: the turn ran in plan mode, so it ends on a plan that nothing has carried out yet. */
        data class Finished(val error: String?, val stopped: Boolean = false, val usage: Usage? = null, val planned: Boolean = false) : Entry
    }

    /** [context] of [window] tokens is what the conversation held when the turn ended. */
    data class Usage(
        val durationMs: Long, val costUsd: Double, val inputTokens: Long, val outputTokens: Long,
        val context: Long = 0, val window: Long = 0,
    )

    /** A plan usage limit over a rolling window of [minutes]; [resetsAt] is in epoch seconds. */
    data class Limit(val minutes: Int, val usedPercent: Int, val resetsAt: Long)

    /** A message typed while the agent was working, sent when the turn ends. */
    data class Queued(val text: String, val files: List<String>)

    /** A tool call the CLI waits on the user to allow; [payload] is what its protocol needs to answer. */
    data class Approval(val id: String, val tool: String, val detail: String, val input: String, val payload: String = "")

    enum class State { MISSING, IDLE, WORKING }

    private const val TAG = "AgentHost"
    const val DEFAULT_WORKSPACE = "/root/projects"
    internal const val GUEST_PATH = "/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    private const val TICK_MS = 1_000L
    private const val IDLE_TICK_MS = 5_000L

    /** Where the agent runs and what the user sees, which no file in the checkout tells it. */
    @VisibleForTesting
    internal const val BRIEF = "You run inside DroidDEV on the user's Android phone, in its Linux userland (Ubuntu 24.04 under proot, aarch64), " +
        "and the user talks to you from DroidDEV's chat, often on a small screen, so keep replies short. " +
        "DroidDEV's rules for working here are in your global instructions file (~/.claude/CLAUDE.md or ~/.codex/AGENTS.md); " +
        "if they are not loaded, read ${AgentSetup.GUIDE} before acting on the phone. " +
        "Never kill by a command-line pattern (pkill -f, pgrep -f piped to kill): your own command line holds the user's message, so the pattern matches you. " +
        "Files the user attaches are listed at the end of their message, under /root/.cache/droiddev/attachments. " +
        "To have the user pick between options, end your reply with a fenced code block whose language is choices, one short option per line, " +
        "and end your turn: DroidDEV shows them as buttons and sends the one picked as the next message."

    /**
     * One conversation and what runs for it. Each chat has its own CLI process, so several can work at once;
     * the one on screen is [current], and the fields below with the same names read it.
     */
    class Run internal constructor(chat: String?) {
        val entries = mutableStateListOf<Entry>()
        val queue = mutableStateListOf<Queued>()
        /** Tool calls of the running turn that wait for the user, oldest first. */
        val approvals = mutableStateListOf<Approval>()
        var state by mutableStateOf(State.IDLE)
            internal set
        var chat by mutableStateOf(chat)
            internal set
        /** A reply finished since the conversation was last on screen. */
        var unseen by mutableStateOf(false)
            internal set
        var failed by mutableStateOf(false)
            internal set
        /** Text and thinking of the reply being written. */
        var live by mutableStateOf("")
            internal set
        var liveThinking by mutableStateOf("")
            internal set
        /** When the current turn started, on [SystemClock.elapsedRealtime]. */
        var turnStarted by mutableLongStateOf(0L)
            internal set
        /** Tokens in the conversation's context after its last step. */
        var context by mutableLongStateOf(0L)
            internal set
        /** Tokens the model's context can hold; 0 until a turn has told. */
        var window by mutableLongStateOf(0L)
            internal set

        /** The CLI this chat belongs to, which a later switch of [AgentHost.harness] does not change. */
        internal var harness: AgentHarness = ClaudeCode
        internal var approvalNoticed = false
        internal var turn: Turn? = null
        /**
         * The CLI process when it takes its messages over stdin. It outlives a turn, so work it started in the
         * background can wake it: the answer to a finished task then arrives without a message from the user.
         */
        internal var session: Turn? = null
        internal var sessionKey: String? = null
        /** The running turn is one the CLI started itself, not an answer to the user. */
        internal var background = false
        /** Counts turns, so a process that starts after its turn was stopped is not adopted by the next one. */
        internal var generation = 0
        /** The turn now running resends a message that got no reply, so it is not resent again. */
        internal var retrying = false
        internal var resend: Runnable? = null
        internal var conversation: String? = null
        internal var turnPlanned = false
        /** A tool call in this CLI process started work that can wake it after its turn (run_in_background). */
        internal var launchedBackground = false
        internal val reap = Runnable { if (state != State.WORKING) { dropSession(this); retire(this) } }
    }

    var current by mutableStateOf(Run(null))
        private set
    /** Chats besides [current] whose CLI still runs: working, or waiting for background work to wake it. */
    private val others = mutableStateListOf<Run>()

    val entries get() = current.entries
    val queue get() = current.queue
    val approvals get() = current.approvals
    val state: State get() = if (!installed) State.MISSING else current.state
    val chat get() = current.chat
    val unseen get() = current.unseen
    val failed get() = current.failed
    val live get() = current.live
    val liveThinking get() = current.liveThinking
    val turnStarted get() = current.turnStarted
    val context get() = current.context
    val window get() = current.window
    val turnPid: Int get() = current.turn?.pid ?: 0

    var installed by mutableStateOf(false)
        private set
    /** The Linux runtime is there, so the agent can be set up. */
    var available by mutableStateOf(false)
        private set
    var harness by mutableStateOf<AgentHarness>(ClaudeCode)
        private set
    /** The chosen model for [harness]; null is the CLI's default. */
    var model by mutableStateOf<String?>(null)
        private set
    /** The chosen reasoning effort for [harness]; null is the CLI's default. */
    var effort by mutableStateOf<String?>(null)
        private set
    var plan by mutableStateOf(false)
        private set
    /** The chosen [AgentHarness.Permission] of [harness]; asking first until the user picks another. */
    var permission by mutableStateOf(AgentHarness.ASK)
        private set
    var now by mutableLongStateOf(0L)
        private set
    /** The account's plan limits as [harness] last reported them. */
    var limits by mutableStateOf<List<Limit>>(emptyList())
        private set

    internal class Turn(val process: Process, val pid: Int, val protocol: AgentProtocol, val stdin: java.io.OutputStream) {
        fun write(lines: List<String>) = synchronized(this) { stdin.apply { lines.forEach { write((it + "\n").toByteArray()) }; flush() } }

        var writingGeneration: Int? = null
        var exitStatus: Int? = null
        var costs: AgentCostTracker? = null
        var clearingCosts = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var loaded = false
    private var appContext: Context? = null

    private fun all(): List<Run> = listOf(current) + others.filter { it !== current }

    /** Every chat whose agent is working now. */
    fun working(): List<Run> = all().filter { it.state == State.WORKING }

    fun isWorking(chat: String?): Boolean = chat != null && working().any { it.chat == chat }

    private fun runFor(chat: String?): Run? = chat?.let { id -> all().firstOrNull { it.chat == id } }

    /** A chat left in the background stays only while its CLI does something. */
    private fun retire(run: Run) {
        if (run === current || run.state == State.WORKING || run.session != null) return
        others.remove(run)
    }

    private fun waitingForBackground() = all().any { it.session != null && it.launchedBackground }

    fun seen() {
        current.unseen = false
        appContext?.let { AgentNotice.clear(it, current.chat) }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        appContext = app
        File(app.filesDir, "agent").mkdirs()
        harness = AgentHarness.byId(prefs(app).getString(HARNESS_KEY, null))
        model = prefs(app).getString(modelKey(harness), null)
        effort = prefs(app).getString(effortKey(harness), null)?.takeIf { it in harness.efforts }
        plan = prefs(app).getBoolean(PLAN_KEY, false)
        permission = prefs(app).getString(permissionKey(harness), null)?.takeIf { id -> harness.permissions.any { it.id == id } }
            ?: harness.permissions.first().id
        limits = decodeLimits(prefs(app).getString(limitsKey(harness), null))
        available = LinuxRuntime.hasRootfs(app)
        installed = harness.files.all { guestFileExists(app, it) }
        if (current.chat == null && current.state != State.WORKING) current.harness = harness
        if (!loaded) {
            loaded = true
            val migrated = AgentChats.migrate(app, harness.id, prefs(app).getString(LEGACY_CONVERSATION_KEY, null))
            if (migrated != null) prefs(app).edit().remove(LEGACY_CONVERSATION_KEY).putString(CHAT_KEY, migrated).apply()
            prefs(app).getString(CHAT_KEY, null)?.let { id -> load(app, id)?.let { current = it } }
            tick()
        }
    }

    private fun load(app: Context, id: String): Run? {
        val file = AgentChats.file(app, id)
        if (!file.isFile) return null
        val loaded = AgentChats.read(file)
        return Run(id).apply {
            harness = AgentHarness.byId(loaded.harness)
            conversation = loaded.conversation
            entries.addAll(loaded.entries)
            val last = loaded.entries.lastOrNull { it is Entry.Finished && (it.usage?.context ?: 0) > 0 } as? Entry.Finished
            context = last?.usage?.context ?: 0
            window = last?.usage?.window ?: 0
        }
    }

    /** Puts [run] on screen; the chat it replaces keeps going if its agent is busy. */
    private fun show(app: Context, run: Run) {
        val leaving = current
        if (leaving === run) return
        if (leaving.chat != run.chat) AgentAttachments.pending.clear()
        if (leaving.state != State.WORKING && !leaving.launchedBackground) dropSession(leaving)
        if ((leaving.state == State.WORKING || leaving.session != null) && leaving !in others) others += leaving
        others.remove(run)
        current = run
        run.unseen = false
        AgentNotice.clear(app, run.chat)
        prefs(app).edit().apply { run.chat?.let { putString(CHAT_KEY, it) } ?: remove(CHAT_KEY) }.apply()
    }

    /** Opens a kept conversation, switching to the CLI it belongs to. */
    fun open(context: Context, id: String) {
        val app = context.applicationContext
        if (id == current.chat) return
        val run = runFor(id) ?: load(app, id) ?: return
        if (run.harness.id != harness.id) {
            if (AgentSetup.busy) return
            prefs(app).edit().putString(HARNESS_KEY, run.harness.id).apply()
            AgentSetup.forget()
            refresh(app)
        }
        show(app, run)
    }

    fun delete(context: Context, id: String) {
        val app = context.applicationContext
        runFor(id)?.let { run ->
            if (run.state == State.WORKING) return
            if (run === current) forget(app)
            dropSession(run)
            others.remove(run)
        }
        AgentChats.delete(app, id)
        File(app.filesDir, turnLog(id)).delete()
        File(app.filesDir, turnLog(id) + ".1").delete()
    }

    @VisibleForTesting
    internal fun interrupted(entries: List<Entry>) = entries.isNotEmpty() && entries.last() !is Entry.Finished

    /** Switches the agent CLI; a conversation belongs to one CLI, so a new one starts. Chats already working go on with theirs. */
    fun choose(context: Context, choice: AgentHarness) {
        if (choice == harness || current.state == State.WORKING || AgentSetup.busy) return
        forget(context)
        AgentSetup.forget()
        prefs(context).edit().putString(HARNESS_KEY, choice.id).apply()
        refresh(context)
    }

    fun chooseModel(context: Context, id: String?) {
        model = id
        prefs(context).edit().putString(modelKey(harness), id).apply()
    }

    fun chooseEffort(context: Context, level: String?) {
        effort = level
        prefs(context).edit().putString(effortKey(harness), level).apply()
    }

    fun choosePlan(context: Context, on: Boolean) {
        plan = on
        prefs(context).edit().putBoolean(PLAN_KEY, on).apply()
    }

    /** Kept per CLI, for every conversation; the CLI process restarts with it on the next message. */
    fun choosePermission(context: Context, id: String) {
        if (harness.permissions.none { it.id == id }) return
        permission = id
        prefs(context).edit().putString(permissionKey(harness), id).apply()
    }

    /** The approval [approvalId] in whichever chat waits on it. */
    fun approval(approvalId: String?): Approval? = all().firstNotNullOfOrNull { run -> run.approvals.firstOrNull { it.id == approvalId } }

    /** Lets the CLI run [approval]'s tool call, or tells it the user said no. */
    fun answer(context: Context, approval: Approval, allow: Boolean) {
        val run = all().firstOrNull { approval in it.approvals } ?: return
        if (!run.approvals.remove(approval)) return
        val running = run.turn ?: run.session ?: return
        val line = running.protocol.answer(approval, allow)
        val app = context.applicationContext
        val cli = run.harness
        Thread({ runCatching { running.write(listOf(line)) }.onFailure { lost(app, run, running, cli, it) } }, "agent-approval").start()
        approvalsChanged(app, run)
    }

    /** The approval notice goes once nothing waits on the user any more. */
    private fun approvalsChanged(app: Context, run: Run) {
        if (run.approvals.isNotEmpty() || !run.approvalNoticed) return
        run.approvalNoticed = false
        AgentNotice.clear(app, run.chat)
    }

    /**
     * A line the CLI waits for could not be written, so it would wait forever: its process ends, which ends
     * the turn, and the chat says why. A request that may have reached it is not sent again.
     */
    private fun lost(app: Context, run: Run, from: Turn, cli: AgentHarness, error: Throwable) {
        Log.w(TAG, "could not write to ${cli.name}", error)
        main.post { if (run.turn === from || run.session === from) record(app, run, Entry.Notice("Could not write to ${cli.name}: ${error.message ?: error.javaClass.simpleName}")) }
        AgentProcesses.killTree(from.pid)
        from.process.destroy()
    }

    fun models(context: Context) = harness.models(LinuxRuntime.rootDir(context.applicationContext))

    /** Sends [text] in the chat on screen now, or after its current turn when its agent is working. */
    fun send(context: Context, text: String, files: List<String> = emptyList()) = send(context.applicationContext, current, text, files)

    /** Sends [text] in [chat], on screen or not; a reply from a notification goes to the chat it came from. */
    fun sendTo(context: Context, chat: String?, text: String) {
        val app = context.applicationContext
        val run = runFor(chat) ?: chat?.let { id -> load(app, id)?.also { others += it } } ?: current
        send(app, run, text, emptyList())
        retire(run)
    }

    private fun send(app: Context, run: Run, text: String, files: List<String>) {
        val message = text.trim()
        if (message.isEmpty() && files.isEmpty()) return
        cancelResend(run)
        if (run.state == State.WORKING) {
            run.queue += Queued(message, files)
            return
        }
        // A chat belongs to its CLI, which must be the one installed to start a turn in it.
        if (!installed || (run.chat != null && run.harness.id != harness.id && !run.harness.files.all { guestFileExists(app, it) })) return
        val id = run.chat ?: AgentChats.newId(app).also { id ->
            run.harness = harness
            AgentChats.start(AgentChats.file(app, id), harness.id)
            run.chat = id
            run.conversation = null
            if (run === current) prefs(app).edit().putString(CHAT_KEY, id).apply()
        }
        val attached = AgentAttachments.adopt(app, id, files)
        record(app, run, Entry.Asked(message, attached))
        run.state = State.WORKING
        val gen = ++run.generation
        run.live = ""
        run.liveThinking = ""
        run.turnStarted = SystemClock.elapsedRealtime()
        AgentHostService.start(app)?.let { serviceWarning(app, run, it) }
        val cli = run.harness
        val prompt = AgentAttachments.prompt(message, attached)
        val chosenModel = prefs(app).getString(modelKey(cli), null)
        val chosenEffort = prefs(app).getString(effortKey(cli), null)?.takeIf { it in cli.efforts }
        val chosenPermission = prefs(app).getString(permissionKey(cli), null)?.takeIf { p -> cli.permissions.any { it.id == p } }
            ?: cli.permissions.first().id
        run.turnPlanned = plan && cli.plans
        val options = AgentHarness.Options(chosenModel, run.turnPlanned, BRIEF, chosenEffort, chosenPermission, workspace(app))
        val key = "${cli.id}|$id|$chosenModel|${run.turnPlanned}|$chosenEffort|$chosenPermission|${options.workdir}"
        val resumed = run.conversation
        run.background = false
        run.approvals.clear()
        approvalsChanged(app, run)
        val kept = run.session
        if (kept != null && run.sessionKey == key && kept.process.isAlive) {
            main.removeCallbacks(run.reap)
            run.turn = kept
            kept.writingGeneration = gen
            kept.clearingCosts = prompt == "/clear"
            Thread({
                val written = runCatching { kept.write(kept.protocol.input(prompt, resumed, options, started = false)) }.isSuccess
                // The process died between turns: the same message goes to a new one, which resumes the conversation.
                main.post {
                    if (kept.writingGeneration == gen) kept.writingGeneration = null
                    if (run.generation == gen && run.session === kept) {
                        if (!written) {
                            dropSession(run)
                            run.turn = null
                            spawn(app, run, gen, cli, prompt, resumed, options, key)
                        } else kept.exitStatus?.let { processExited(app, run, kept, cli, it) }
                    }
                }
            }, "agent-input").start()
            return
        }
        dropSession(run)
        spawn(app, run, gen, cli, prompt, resumed, options, key)
    }

    private fun spawn(
        app: Context, run: Run, gen: Int, cli: AgentHarness, prompt: String, resumed: String?, options: AgentHarness.Options, key: String,
    ) {
        val workdir = options.workdir
        val command = cli.turn(prompt, resumed, options)
        val protocol = cli.protocol()
        var threadConversation = resumed
        val logName = turnLog(run.chat ?: "new")
        Thread({
            runCatching { cli.prepare(LinuxRuntime.rootDir(app)) }
            runCatching { AgentSetup.installHelpers(app) }
            val child = try {
                guest(app, command, workdir).start()
            } catch (e: Exception) {
                Log.w(TAG, "could not start ${cli.name}", e)
                main.post { if (run.generation == gen) finish(app, run, e.message ?: "could not start") }
                return@Thread
            }
            val started = Turn(child, AgentProcesses.pidOf(child), protocol, child.outputStream).apply {
                if (cli === ClaudeCode) costs = AgentCostTracker()
            }
            main.post {
                if (run.generation == gen && run.state == State.WORKING && run.turn == null) {
                    run.turn = started
                    run.session = started
                    run.sessionKey = key
                } else AgentProcesses.killTree(started.pid)
            }
            runCatching { started.write(protocol.input(prompt, resumed, options, started = true)) }.onFailure { lost(app, run, started, cli, it) }
            val raw = runCatching {
                val log = File(app.filesDir, logName).apply { parentFile?.mkdirs() }
                log.renameTo(File(app.filesDir, "$logName.1"))
                log.bufferedWriter()
            }.getOrNull()
            runCatching {
                child.inputStream.bufferedReader().forEachLine { output ->
                    runCatching { raw?.apply { write(output); newLine(); flush() } }
                    val parsed = protocol.parse(output) ?: return@forEachLine
                    if (parsed.reply.isNotEmpty()) runCatching { started.write(parsed.reply) }.onFailure { lost(app, run, started, cli, it) }
                    parsed.conversation?.let { threadConversation = it }
                    val done = parsed.entries.any { it is Entry.Finished }
                    val event = if (!done) parsed else runCatching { cli.usage(LinuxRuntime.rootDir(app), threadConversation) }.getOrNull()
                        ?.let { parsed.copy(context = it.context ?: parsed.context, window = it.window ?: parsed.window, limits = it.limits ?: parsed.limits) } ?: parsed
                    main.post { if (run.turn === started || run.session === started) handle(app, run, started, event) }
                }
            }
            runCatching { raw?.close() }
            val status = runCatching { child.waitFor() }.getOrDefault(-1)
            main.post {
                if (started.writingGeneration != null) started.exitStatus = status
                else processExited(app, run, started, cli, status)
            }
        }, "agent-output").start()
    }

    private fun processExited(app: Context, run: Run, exited: Turn, cli: AgentHarness, status: Int) {
        if (run.session === exited) {
            run.session = null
            run.launchedBackground = false
            main.removeCallbacks(run.reap)
            if (!waitingForBackground()) AgentHostService.backgroundDone(app)
        }
        if (run.turn === exited) {
            run.turn = null
            if (run.state == State.WORKING) finish(app, run, app.getString(R.string.agent_exited, cli.name, status))
        }
        retire(run)
    }

    private fun serviceWarning(app: Context, run: Run, error: Throwable) {
        record(app, run, Entry.Notice("Unable to keep the agent running in the background: ${error.message ?: error.javaClass.simpleName}"))
    }

    /** One event from the CLI, which may belong to a turn it started on its own once the user's has ended. */
    private fun handle(app: Context, run: Run, from: Turn, event: AgentEvent) {
        if (event.background) {
            // A leftover task answered before the user's message is not the user's turn; one the CLI started is its own.
            if (run.background && run.state == State.WORKING) finish(app, run, event.backgroundError, usage = event.usage?.let { from.costs?.perTurn(it) ?: it })
            return
        }
        val content = event.text != null || event.thinking != null || event.approval != null || event.entries.any { it !is Entry.Finished }
        if (content && run.state == State.IDLE && run.session === from) {
            main.removeCallbacks(run.reap)
            run.background = true
            run.turn = from
            run.turnPlanned = false
            run.state = State.WORKING
            run.live = ""
            run.liveThinking = ""
            run.turnStarted = SystemClock.elapsedRealtime()
            AgentHostService.start(app)?.let { serviceWarning(app, run, it) }
        }
        val finished = event.entries.filterIsInstance<Entry.Finished>().firstOrNull()
        if (finished != null && run.state == State.WORKING && from.clearingCosts) {
            if (finished.error == null) from.costs?.reset()
            from.clearingCosts = false
        }
        val applied = if (finished != null && run.state == State.WORKING && event.usage != null)
            event.copy(usage = turnCost(run, from.costs?.perTurn(event.usage) ?: event.usage)) else event
        apply(app, run, applied)
    }

    /** A CLI that reports the conversation's whole cost spent what this chat has not recorded yet. */
    private fun turnCost(run: Run, usage: Usage): Usage {
        if (!run.harness.sessionCost) return usage
        val recorded = run.entries.sumOf { (it as? Entry.Finished)?.usage?.costUsd ?: 0.0 }
        return usage.copy(costUsd = (usage.costUsd - recorded).coerceAtLeast(0.0))
    }

    /** Ends the CLI process kept between turns, and with it whatever it still runs in the background. */
    private fun dropSession(run: Run) {
        main.removeCallbacks(run.reap)
        run.launchedBackground = false
        val kept = run.session
        run.session = null
        if (!waitingForBackground()) appContext?.let { AgentHostService.backgroundDone(it) }
        kept ?: return
        AgentProcesses.killTree(kept.pid)
        kept.process.destroy()
    }

    /** Ends the turn of the chat on screen now: its process and everything it started, a build included. */
    fun stop(context: Context) = stop(context.applicationContext, current)

    /** Stops every chat's agent, from the notification. */
    fun stopAll(context: Context) {
        for (run in all()) stop(context.applicationContext, run)
    }

    private fun stop(app: Context, run: Run) {
        val running = run.turn
        run.turn = null
        run.queue.clear()
        if (running != null) {
            AgentProcesses.killTree(running.pid)
            running.process.destroy()
        }
        dropSession(run)
        if (run.state == State.WORKING) finish(app, run, null, stopped = true)
        retire(run)
    }

    fun unqueue(item: Queued) {
        current.queue.remove(item)
    }

    /** Sends [item] now: the running turn stops where it is, and the rest of the queue waits for the next one. */
    fun sendNow(context: Context, item: Queued) {
        val app = context.applicationContext
        val run = current
        if (!run.queue.remove(item)) return
        val rest = run.queue.toList()
        stop(app, run)
        run.queue.addAll(rest)
        send(app, run, item.text, item.files)
    }

    /** Starts a new conversation; the one on screen stays in the history, and goes on working if it is. */
    fun forget(context: Context) {
        val app = context.applicationContext
        if (current.chat == null && current.state != State.WORKING) return
        show(app, Run(null).also { it.harness = harness })
    }

    /** A process for [command] in the Linux userland. Loopback adb is connected first so the agent reaches the phone. */
    fun guest(app: Context, command: List<String>, workdir: String = "/root", connectAdb: Boolean = true): ProcessBuilder =
        ProcessBuilder(guestCommand(app, command, workdir, connectAdb)).redirectErrorStream(true).apply { LinuxRuntime.environment(app, environment()) }

    /** proot's command line for [command], with the userland's environment; blocks while it looks up adb's port. */
    fun guestCommand(app: Context, command: List<String>, workdir: String = "/root", connectAdb: Boolean = true): List<String> {
        val adb = AgentAdb.prepare(app)
        val env = listOf(
            "/usr/bin/env", "HOME=/root", "PATH=$GUEST_PATH", "LANG=C.UTF-8", "TERM=xterm-256color",
            "ADB_SERIAL=${adb.serial}", "ADB_VENDOR_KEYS=${adb.vendorKeys}", "DROIDDEV_PACKAGE=${app.packageName}",
            "DD_AGENT=1", "DD_AGENT_INBOX=${File(app.filesDir, "agent").path}", "BROWSER=/root/.local/bin/android-open",
            "ANDROID_HOME=/root/android-sdk", "ANDROID_SDK_ROOT=/root/android-sdk", "JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64",
            "GRADLE_OPTS=-Dorg.gradle.daemon.idletimeout=1800000",
            // Claude Code refuses its skip-permissions mode as uid 0 unless told it is sandboxed; proot's root is not the phone's.
            "IS_SANDBOX=1",
        )
        val shell = listOf(
            "/bin/sh", "-c",
            // proot ends the adb server with the command, so each command that needs adb connects it.
            (if (connectAdb) "command -v adb >/dev/null && { adb start-server >/dev/null 2>&1; adb connect \"\$ADB_SERIAL\" >/dev/null 2>&1; }; " else "") +
                "mkdir -p \"\$1\" 2>/dev/null; cd \"\$1\" 2>/dev/null; shift; exec \"\$@\"", "sh", workdir,
        )
        return LinuxRuntime.command(app, env + shell + command)
    }

    fun guestFileExists(context: Context, path: String): Boolean {
        val file = File(LinuxRuntime.rootDir(context), path.removePrefix("/"))
        return file.exists() || Files.isSymbolicLink(file.toPath())
    }

    fun workspace(app: Context): String = prefs(app).getString(WORKSPACE_KEY, null) ?: DEFAULT_WORKSPACE

    /** A chat's next turn starts in the new folder; one working now finishes where it is. */
    fun chooseWorkspace(app: Context, path: String) {
        prefs(app).edit().putString(WORKSPACE_KEY, path.trim().ifEmpty { DEFAULT_WORKSPACE }).apply()
    }

    private fun apply(app: Context, run: Run, event: AgentEvent) {
        event.conversation?.takeIf { it != run.conversation }?.let { id ->
            run.conversation = id
            run.chat?.let { AgentChats.appendConversation(AgentChats.file(app, it), id) }
        }
        event.text?.let { run.live += it }
        event.thinking?.let { run.liveThinking += it }
        event.resolved?.let { id ->
            run.approvals.removeAll { it.id == id }
            approvalsChanged(app, run)
        }
        event.approval?.takeIf { a -> run.state == State.WORKING && run.approvals.none { it.id == a.id } }?.let {
            run.approvals += it
            run.approvalNoticed = true
            AgentNotice.post(app, run, AgentNotice.Kind.APPROVAL, listOf(it.tool, it.detail).filter { s -> s.isNotEmpty() }.joinToString(": "))
        }
        event.context?.let { run.context = it }
        event.window?.let { run.window = it }
        event.limits?.let { reported ->
            val shown = run.harness.id == harness.id
            val kept = if (shown) limits else decodeLimits(prefs(app).getString(limitsKey(run.harness), null))
            val merged = (kept.filter { old -> reported.none { it.minutes == old.minutes } } + reported).sortedBy { it.minutes }
            if (shown) limits = merged
            prefs(app).edit().putString(limitsKey(run.harness), encodeLimits(merged)).apply()
        }
        for (entry in event.entries) when (entry) {
            is Entry.Finished -> finish(app, run, entry.error, usage = event.usage)
            else -> {
                if (entry is Entry.Said) run.live = ""
                if (entry is Entry.Thought) run.liveThinking = ""
                record(app, run, entry)
            }
        }
        AgentHostService.update(app)
    }

    private fun finish(app: Context, run: Run, error: String?, stopped: Boolean = false, usage: Usage? = null) {
        if (run.state != State.WORKING) return
        run.turn = null
        run.approvals.clear()
        approvalsChanged(app, run)
        val answeredTask = run.background
        run.background = false
        main.removeCallbacks(run.reap)
        // A chat off screen frees its CLI at once unless that CLI has work that can wake it.
        if (run !== current && !run.launchedBackground && run.queue.isEmpty()) dropSession(run)
        if (run.session != null) main.postDelayed(run.reap, LINGER_MS)
        run.live = ""
        run.liveThinking = ""
        val held = if (run.context > 0) (usage ?: Usage(0, 0.0, 0, 0)).copy(context = run.context, window = run.window) else usage
        run.state = State.IDLE
        run.unseen = true
        run.failed = error != null
        when {
            waitingForBackground() -> AgentHostService.waitForBackground(app)?.let { serviceWarning(app, run, it) }
            working().isEmpty() -> AgentHostService.stop(app)
            else -> AgentHostService.update(app)
        }
        record(app, run, Entry.Finished(error, stopped, held, planned = run.turnPlanned && !stopped && error == null))
        // Claude Code now and then ends a resumed turn at once without reading the message; nothing
        // happened, so the message is sent once more.
        val asked = run.entries.lastOrNull { it is Entry.Asked } as? Entry.Asked
        if (!stopped && error == null && !answeredTask && asked != null && answerless(run.entries) && !run.retrying) {
            run.retrying = true
            run.resend = Runnable {
                run.resend = null
                if (run.state == State.IDLE) send(app, run, asked.text, asked.files) else run.retrying = false
                retire(run)
            }.also { main.postDelayed(it, RETRY_MS) }
            return
        }
        run.retrying = false
        if (!stopped && run.queue.isNotEmpty()) {
            val next = run.queue.removeAt(0)
            send(app, run, next.text, next.files)
        } else {
            if (!stopped) notifyEnded(app, run, error)
            retire(run)
        }
    }

    private fun notifyEnded(app: Context, run: Run, error: String?) {
        val start = run.entries.indexOfLast { it is Entry.Asked }
        val said = run.entries.subList(start + 1, run.entries.size).lastOrNull { it is Entry.Said } as? Entry.Said
        val reply = said?.let { choices(it.text) }
        val kind = when {
            error != null -> AgentNotice.Kind.FAILED
            !reply?.options.isNullOrEmpty() -> AgentNotice.Kind.QUESTION
            else -> AgentNotice.Kind.DONE
        }
        AgentNotice.post(app, run, kind, error ?: reply?.text?.takeIf { it.isNotBlank() }?.let { firstLine(it) } ?: "")
        if (error == null && run === current) reply?.text?.let { AgentSpeech.say(app, it) }
    }

    /** A message typed or retried by the user replaces the automatic resend. */
    private fun cancelResend(run: Run) {
        val pending = run.resend ?: return
        main.removeCallbacks(pending)
        run.resend = null
        run.retrying = false
    }

    private fun record(app: Context, run: Run, entry: Entry) {
        if (!AgentChats.merge(run.entries, entry)) return
        if (entry is Entry.Used && entry.background) run.launchedBackground = true
        run.chat?.let { AgentChats.append(AgentChats.file(app, it), entry) }
    }

    /** The last turn ended without saying or doing anything. */
    fun answerless(entries: List<Entry>): Boolean {
        val start = entries.indexOfLast { it is Entry.Asked }
        if (start < 0) return false
        val turn = entries.subList(start + 1, entries.size)
        return turn.lastOrNull() is Entry.Finished && turn.none { it is Entry.Said || it is Entry.Used || it is Entry.Thought } &&
            (turn.last() as Entry.Finished).let { it.error == null && !it.stopped }
    }

    /** Sends the last message again, after a turn that ended without a reply. */
    fun retry(context: Context) {
        val asked = entries.lastOrNull { it is Entry.Asked } as? Entry.Asked ?: return
        send(context, asked.text, asked.files)
    }

    /** The tool call still running in [run]'s turn, if any. */
    fun running(run: Run = current): Entry.Used? {
        if (run.state != State.WORKING) return null
        val start = run.entries.indexOfLast { it is Entry.Asked }
        return run.entries.withIndex().lastOrNull { (i, e) -> i > start && e is Entry.Used && e.output == null }?.value as? Entry.Used
    }

    /** The latest todo list the agent wrote in this conversation. */
    fun todos(): String? = entries.lastOrNull { it is Entry.Used && it.tool == "TodoWrite" && it.parent.isEmpty() }?.let { (it as Entry.Used).input }

    private fun tick() {
        now = SystemClock.elapsedRealtime()
        appContext?.let { app ->
            claimOpenUrl(app)
            claimDeviceCode(app)
            if (!available && working().isEmpty()) available = LinuxRuntime.hasRootfs(app)
            AgentHostService.update(app)
        }
        val busy = working().isNotEmpty() || AgentSetup.status.values.any { it == AgentSetup.Status.WORKING }
        main.postDelayed(::tick, if (busy) TICK_MS else IDLE_TICK_MS)
    }

    /**
     * android-open, the userland's $BROWSER, leaves a URL here for the app to open, so sign-ins
     * work without Wireless debugging.
     */
    private fun claimOpenUrl(app: Context) {
        val request = File(app.filesDir, OPEN_URL)
        if (!request.isFile) return
        val claimed = File(app.filesDir, "$OPEN_URL.claimed")
        if (!request.renameTo(claimed)) return
        val url = runCatching { claimed.readText().trim() }.getOrNull()
        claimed.delete()
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return
        if (!openUrl(app, url)) runCatching { File(app.filesDir, "$OPEN_URL.failed").writeText("") }
    }

    /** dd-gh-login leaves "<code> <url>" here to float the code over the page, and an empty file when it ends. */
    private fun claimDeviceCode(app: Context) {
        val request = File(app.filesDir, DEVICE_CODE)
        if (!request.isFile) return
        val claimed = File(app.filesDir, "$DEVICE_CODE.claimed")
        if (!request.renameTo(claimed)) return
        val parts = runCatching { claimed.readText().trim() }.getOrDefault("").split(' ', limit = 2)
        claimed.delete()
        val code = parts[0]
        val url = parts.getOrNull(1)?.takeIf { it.startsWith("https://") }
        if (code.isEmpty() || url == null) {
            dev.droiddev.DeviceCodeActivity.close()
            return
        }
        if (!dev.droiddev.DeviceCodeActivity.show(app, code, url, 0)) deviceCodeOpened(app, openUrl(app, url))
    }

    /** Tells dd-gh-login whether the device page opened, so it can fall back to android-open. */
    fun deviceCodeOpened(app: Context, opened: Boolean) {
        runCatching {
            val part = File(app.filesDir, "$DEVICE_CODE.result.part")
            part.writeText(if (opened) "ok" else "failed")
            part.renameTo(File(app.filesDir, "$DEVICE_CODE.result"))
        }
    }

    private fun openUrl(app: Context, url: String): Boolean {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { app.startActivity(intent) }
            .onFailure { Log.w(TAG, "could not open a sign-in link: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    private const val LEGACY_CONVERSATION_KEY = "session_id"
    private const val HARNESS_KEY = "harness"
    private const val CHAT_KEY = "chat"
    private const val PLAN_KEY = "plan"
    private const val OPEN_URL = "agent/open-url"
    private const val DEVICE_CODE = "agent/device-code"
    private const val WORKSPACE_KEY = "workspace"
    /** The raw output of a chat's latest turn, for working out what a CLI did when the chat shows nothing. */
    private fun turnLog(chat: String) = "agent/logs/$chat.log"
    private const val RETRY_MS = 3_000L
    /** How long the CLI process stays open after a turn, waiting for background work to wake it. */
    private const val LINGER_MS = 20 * 60_000L

    private fun modelKey(harness: AgentHarness) = "model_${harness.id}"
    private fun permissionKey(harness: AgentHarness) = "permission_${harness.id}"
    private fun limitsKey(harness: AgentHarness) = "limits_${harness.id}"

    @VisibleForTesting
    internal fun encodeLimits(list: List<Limit>) = org.json.JSONArray(list.map {
        org.json.JSONObject().put("minutes", it.minutes).put("used", it.usedPercent).put("resets", it.resetsAt)
    }).toString()

    @VisibleForTesting
    internal fun decodeLimits(text: String?): List<Limit> = runCatching {
        val a = org.json.JSONArray(text ?: return emptyList())
        (0 until a.length()).map { a.getJSONObject(it) }.map { Limit(it.optInt("minutes"), it.optInt("used"), it.optLong("resets")) }
    }.getOrDefault(emptyList())
    private fun effortKey(harness: AgentHarness) = "effort_${harness.id}"

    internal fun prefs(context: Context) = context.getSharedPreferences("agent", Context.MODE_PRIVATE)
}

/** A reply split into its text and the options of a trailing choices block. */
internal data class Choices(val text: String, val options: List<String>)

private val FENCE = Regex("""[ \t]{0,3}(`{3,}|~{3,})(.*)""")

/** Walks Markdown fences so a choices block counts only at the top level and only as the last thing in the reply. */
internal fun choices(reply: String): Choices {
    val lines = reply.split('\n')
    var open = ""
    var opener = -1
    var openChoices = false
    var block: IntRange? = null
    lines.forEachIndexed { i, line ->
        val fence = FENCE.matchEntire(line)
        if (open.isEmpty()) {
            if (fence != null) {
                open = fence.groupValues[1]
                opener = i
                openChoices = fence.groupValues[2].trim() == "choices"
                block = null
            } else if (line.isNotBlank()) block = null
        } else if (fence != null && fence.groupValues[1][0] == open[0] && fence.groupValues[1].length >= open.length && fence.groupValues[2].isBlank()) {
            block = if (openChoices) opener..i else null
            open = ""
        }
    }
    val found = block?.takeIf { open.isEmpty() } ?: return Choices(reply, emptyList())
    val options = lines.subList(found.first + 1, found.last).map { it.trim().removePrefix("- ").removePrefix("* ").trim() }.filter { it.isNotEmpty() }
    return Choices(lines.subList(0, found.first).joinToString("\n").trimEnd(), options)
}

internal class AgentCostTracker {
    private var previous = 0.0

    fun reset() { previous = 0.0 }

    fun perTurn(usage: AgentHost.Usage): AgentHost.Usage {
        val total = usage.costUsd
        if (total == 0.0 && previous > 0.0) return usage
        val delta = if (total >= previous) total - previous else total
        previous = total
        return usage.copy(costUsd = delta)
    }
}
