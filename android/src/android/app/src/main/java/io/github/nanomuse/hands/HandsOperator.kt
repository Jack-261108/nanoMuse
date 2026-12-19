package io.github.nanomuse.hands

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.openminis.app.R
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import com.openminis.app.provider.ProviderFactory
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.service.SessionActivityTracker
import io.github.nanomuse.cloud.ClientEvents
import io.github.nanomuse.cloud.Provenance
import io.github.nanomuse.guard.SessionAccess
import io.github.nanomuse.guard.GateOutcome
import io.github.nanomuse.guard.GuardKind
import io.github.nanomuse.guard.LocalApprovalScope
import io.github.nanomuse.guard.RiskAssessment
import io.github.nanomuse.guard.RiskClass
import io.github.nanomuse.guard.RiskDecision
import io.github.nanomuse.guard.RiskGate
import io.github.nanomuse.guard.RiskRequest
import io.github.nanomuse.guard.SafetyLevels
import io.github.nanomuse.guard.TapWords
import io.github.nanomuse.hands.AdbKeyboardHelper.Result as InputResult
import io.github.nanomuse.status.KeepAwake
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * One task on the phone's screen, start to finish: screenshot → screen model → one action →
 * again, until the model says it is done, the user says stop, or the step budget runs out.
 *
 * Perception is the screenshot alone. The accessibility service performs the gestures and
 * takes the screenshot; the only node it ever touches is the field that has the cursor, to
 * type into it — and to refuse when that field is a password field.
 *
 * Runs on the sandbox worker thread that carries the `nanomuse-hands` call, so everything here
 * blocks; the capsule's buttons arrive from the main thread through flags and latches.
 */
internal class HandsOperator(private val context: Context) : HandsStopTarget {

    data class Options(
        val runId: String,
        val task: String,
        val toolTitle: String? = null,
        val appHint: String? = null,
        /** A cap on steps for callers that want one; 0 (the default) means the run goes on until the task is done, the person stops it, or the time limit. */
        val maxSteps: Int = DEFAULT_MAX_STEPS,
        val sessionId: String? = null,
        val agentName: String = "nanoMuse",
        val language: String = "the user's language",
        val approvalContext: CoroutineContext = EmptyCoroutineContext,
    )

    sealed class Outcome(val code: String) {
        data class Done(val answer: String) : Outcome("done")
        data class Infeasible(val message: String) : Outcome("infeasible")
        data class Stopped(val message: String) : Outcome("stopped")
        data class NeedsUser(val question: String) : Outcome("needs_user")
        data class Failed(val message: String) : Outcome("failed")
    }

    data class Result(
        val outcome: Outcome,
        val steps: Int,
        val runId: String,
        /** `minis://attachments/hands/<run>/step-N.jpg` of the last screen, if any. */
        val lastScreen: String?,
        val tracePath: String?,
        /** One line per step, for the tool result. */
        val log: List<String>,
        val model: String?,
    )

    private class Turn(val userText: String, val image: ByteArray?, var assistant: String)

    private val stop = AtomicBoolean(false)
    private val stopReason = AtomicReference<String?>(null)
    private val stopSignal = CountDownLatch(1)
    private val userSignal = AtomicReference<CountDownLatch?>(null)
    private val runModelJob = Job()
    private val inFlightDecision = AtomicReference<HandsDecisionHandle?>(null)
    private var approvalContext: CoroutineContext = EmptyCoroutineContext
    @Volatile private var progressToken: HandsRunProgress.Token? = null
    private val progressStep = AtomicInteger(0)
    @Volatile private var progressEnd = HandsRunProgress.Phase.FAILED
    private val capsule = HandsCapsule(context)
    private var memoryTicket: HandsRunMemory.Ticket? = null
    private var memoryTask = ""
    private var memoryTitle: String? = null
    private var memoryApp: String? = null
    private val stopLock = Any()
    @Volatile private var workerThread: Thread? = null
    @Volatile private var currentJob: Job? = null

    private var memoryAppLabel: String? = null
    @Volatile private var lastStepSummary: String? = null
    @Volatile private var lastScreenFilePath: String? = null

    /** The session this run's approval cards are filed under; see [ownPendingRequest]. */
    @Volatile private var gateSession: String? = null
    /** The chat the run came from, for the record's events (null for a run without one). */
    @Volatile private var eventSession: String? = null
    private val isLocalTurn: Boolean get() = approvalContext[LocalApprovalScope]?.enabled == true
    private var credentialField: AccessibilityNodeInfo? = null

    /**
     * The approval card waiting on this run, if the one on top is ours: a tap or an Enter the
     * hands asked about, not a shell or browser request of some other conversation.
     */
    private fun ownPendingRequest(): RiskRequest? =
        RiskGate.pending.value?.takeIf {
            it.kind == GuardKind.SCREEN && it.sessionId == gateSession
        }

    private fun sleepOrStop(ms: Long): Boolean {
        if (stop.get()) return false
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            return false
        }
        return !stop.get()
    }

    /**
     * Stops scheduling actions from the capsule, the chat or the settings page.
     * Cancels the model call, wakes waits and denies pending approvals. A system gesture that
     * has already started may finish.
     */
    override fun requestStop(reason: String) {
        synchronized(stopLock) {
            if (stop.get()) return
            // Publish the reason before the stop flag, and do not interrupt a reused worker.
            stopReason.set(reason)
            stop.set(true)
            stopSignal.countDown()
            currentJob?.cancel()
            workerThread?.interrupt()
        }
        capsule.stopping()
        progress(HandsRunProgress.Phase.STOPPING)
        capsule.hide()
        runModelJob.cancel()
        inFlightDecision.get()?.cancel()
        ownPendingRequest()?.let { RiskGate.decide(it.id, RiskDecision.DENY) }
        userSignal.get()?.countDown()
    }

    /** Convenience for the capsule's Stop button and for tests. */
    fun requestStop() = requestStop("the user tapped Stop")

    /** A model timeout is an error to retry, not evidence that the user pressed Stop. */
    internal fun isStopFailure(error: Throwable): Boolean =
        stop.get() || error is InterruptedException

    private fun ensureRunning() {
        if (stop.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("screen operation stopped")
        }
    }

    /** A helper may swallow interruption and return false; never treat that as permission to fall back. */
    private fun attemptInput(input: () -> Boolean): Boolean {
        ensureRunning()
        val accepted = input()
        ensureRunning()
        return accepted
    }

    internal fun <T> callModel(
        calling: CoroutineContext = EmptyCoroutineContext,
        timeoutMs: Long = MODEL_TIMEOUT_MS,
        request: suspend () -> T,
    ): T = runBlocking(calling) {
        val job = coroutineContext[Job]!!
        synchronized(stopLock) {
            if (stop.get()) throw CancellationException("screen operation stopped")
            currentJob = job
        }
        try {
            withTimeout(timeoutMs) { request() }
        } finally {
            synchronized(stopLock) {
                if (currentJob === job) currentJob = null
            }
        }
    }

    internal fun doubleTap(tap: () -> Boolean, between: () -> Unit = {}): Boolean {
        if (stop.get() || !tap()) return false
        between()
        return sleepOrStop(90) && !stop.get() && tap()
    }

    internal fun isRunTimeLimitExceeded(
        nowMs: Long,
        startedMs: Long,
        limitMs: Long = MAX_RUN_MS,
    ): Boolean = (nowMs - startedMs) > limitMs

    internal data class AppHintOutcome(
        val lastResult: String,
    )

    /**
     * Opens the caller-named [app] before the first model step. Returns null if stopped while
     * waiting.
     */
    internal fun openAppHint(
        target: HandsDisplayTarget,
        hint: String,
        app: HandsApps.App?,
        onAppStarted: (packageName: String) -> Unit = {},
        settle: (Long) -> Boolean = ::sleepOrStop,
    ): AppHintOutcome? {
        if (stop.get()) return null
        if (app == null) {
            return AppHintOutcome(
                lastResult = "no installed app matches “$hint”; open the one you need yourself.",
            )
        }
        val res = target.openApp(app.packageName)
        if (!settle(OPEN_APP_SETTLE_MS)) return null
        val result = if (res == 0) {
            onAppStarted(app.packageName)
            "opened ${app.label}."
        } else {
            "could not open ${app.label} (code $res)."
        }
        return AppHintOutcome(lastResult = result)
    }

    internal data class OpenAppStepOutcome(
        val lastResult: String?,
    )

    /**
     * Runs one [HandsAction.OpenApp] step for a resolved [app]. Returns null when stopped during
     * settle so the caller finishes with [Outcome.Stopped].
     */
    internal fun executeOpenAppStep(
        target: HandsDisplayTarget,
        action: HandsAction.OpenApp,
        app: HandsApps.App,
        onAppStarted: (packageName: String) -> Unit = {},
        settle: (Long) -> Boolean = ::sleepOrStop,
    ): OpenAppStepOutcome? {
        val res = if (action.cold) target.restartApp(app.packageName) else target.openApp(app.packageName)
        if (!settle(OPEN_APP_SETTLE_MS)) return null
        val result = if (res == 0) {
            onAppStarted(app.packageName)
            "opened ${app.label}."
        } else {
            "could not open ${app.label} (code $res)."
        }
        return OpenAppStepOutcome(lastResult = result)
    }

    internal class ManualStep(val instruction: String) : RuntimeException(instruction)

    private class RunStopped(message: String) : RuntimeException(message)

    private fun progress(
        phase: HandsRunProgress.Phase,
        step: Int = progressStep.get(),
        action: HandsRunProgress.Action? = null,
        appLabel: String? = null,
        summary: String? = null,
        previewPath: String? = null,
    ) {
        progressStep.set(step)
        progressToken?.let { HandsRunProgress.update(it, phase, step, action, appLabel, summary, previewPath) }
    }

    private fun checkRunning() {
        if (stop.get()) throw RunStopped(stopReason.get() ?: "stopped")
        approvalContext[Job]?.let { caller ->
            if (!caller.isActive) throw RunStopped("The chat stopped this screen task.")
            if (eventSession?.let(SessionAccess::isLocked) == true) throw RunStopped("The account or chat is locked or changed.")
        }
        if (!Hands.enabled(context)) {
            throw RunStopped("The screen operation setting changed.")
        }
    }

    private fun foregroundPackage(svc: MinisAccessibilityService): String? =
        svc.foregroundPackage().first

    fun run(opts: Options): Result {
        approvalContext = opts.approvalContext
        memoryTicket = null
        memoryTask = opts.task
        memoryTitle = opts.toolTitle?.trim()?.takeIf { it.isNotEmpty() }
        memoryApp = null
        memoryAppLabel = opts.appHint?.trim()?.takeIf { it.isNotEmpty() }
        lastStepSummary = memoryTitle
        lastScreenFilePath = null
        val runId = opts.runId
        progressStep.set(0)
        progressEnd = HandsRunProgress.Phase.FAILED
        progressToken = HandsRunProgress.begin(
            sessionId = opts.sessionId,
            runId = runId,
            appLabel = memoryAppLabel,
            summary = memoryTitle,
        )
        if (stop.get()) progress(HandsRunProgress.Phase.STOPPING)
        val log = mutableListOf<String>()
        // where each model call sits, for the relay (relay 0.31): this run as the trajectory, the
        // step being thought about, and the chat the task came from; one `hands.step` event per
        // step and one at the end go to the account's record as codes (ClientEvents)
        val where = Provenance.Hands(runId)
        val calling = where + (opts.sessionId?.let { Provenance.Session(it) } ?: EmptyCoroutineContext)
        eventSession = opts.sessionId
        val traceDir = traceDir(opts.sessionId, runId)
        writeMeta(traceDir, memoryTitle, opts.task, memoryAppLabel)
        var lastScreen: String? = null
        var steps = 0
        val model = Hands.screenModel(context)
        gateSession = opts.sessionId ?: "hands"
        SessionActivityTracker.setCameraSuppressActive(true) // one capsule at a time: ours, not OpenMinis'
        capsule.onStop = { requestStop("the user tapped Stop") }
        capsule.onContinue = { userSignal.get()?.countDown() }
        capsule.onOpenApp = { capsule.bringAppToFront(opts.sessionId) }
        // the approval answered where the person is: the same request the chat card shows,
        // and only ours (a shell or browser card of another conversation is not the capsule's to answer)
        capsule.onAllow = { ownPendingRequest()?.let { RiskGate.decide(it.id, RiskDecision.ALLOW_ONCE) } }
        capsule.onDeny = { ownPendingRequest()?.let { RiskGate.decide(it.id, RiskDecision.DENY) } }
        val started = SystemClock.elapsedRealtime()
        try {
            synchronized(stopLock) { workerThread = Thread.currentThread() }
            if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model?.label)
            val svc = MinisAccessibilityService.getInstance()
                ?: return finish(Outcome.Failed("the accessibility service is not running"), steps, runId, lastScreen, traceDir, log, model?.label)
            if (Build.VERSION.SDK_INT < Hands.MIN_SDK) {
                return finish(Outcome.Failed("screenshots need Android 11"), steps, runId, lastScreen, traceDir, log, model?.label)
            }
            if (model == null) return finish(Outcome.Failed("no model that can see pictures is configured"), steps, runId, lastScreen, traceDir, log, null)
            checkRunning()
            val app = opts.appHint?.takeIf { it.isNotBlank() }?.let { HandsApps.resolve(context, it) }
            if (app != null) {
                memoryAppLabel = app.label
                writeMeta(traceDir, memoryTitle, opts.task, app.label)
            }
            val provider = ProviderFactory.create(model.instance, model.apiKey, model.entry.model, context)
            val apps = HandsApps.launchable(context)
            val system = HandsPrompt.system(opts.task, apps.map { it.label }.take(MAX_APPS_IN_PROMPT), opts.agentName, opts.language)
            val turns = mutableListOf<Turn>()
            var lastResult: String? = null
            var formatErrors = 0
            var blackScreens = 0
            var frameWaits = 0
            var modelErrors = 0
            // Refuse repeated input and short navigation cycles before dispatching gestures.
            val watch = HandsLoopWatch()

            val dm = context.resources.displayMetrics
            val target: HandsDisplayTarget = MainDisplayTarget(context, svc, dm.widthPixels, dm.heightPixels)

            // The app the caller named comes first, before the model looks.
            opts.appHint?.takeIf { it.isNotBlank() }?.let { hint ->
                val outcome = openAppHint(
                    target = target,
                    hint = hint,
                    app = app,
                    onAppStarted = { pkg ->
                        memoryApp = pkg
                        memoryTicket = HandsRunMemory.shared.begin(opts.sessionId, pkg)
                    },
                ) ?: return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                lastResult = outcome.lastResult
                log += "open $hint → $lastResult"
            }

            while (opts.maxSteps <= 0 || steps < opts.maxSteps) {
                if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                if (isRunTimeLimitExceeded(SystemClock.elapsedRealtime(), started)) {
                    return finish(Outcome.Stopped("the run hit its time limit"), steps, runId, lastScreen, traceDir, log, model.label)
                }
                steps++
                val stepCarryDetail = lastStepSummary
                    ?: memoryTitle
                    ?: app?.label?.let { context.getString(R.string.nm_hands_fx_open, it) }
                    ?: context.getString(R.string.nm_hands_status_working)
                progress(HandsRunProgress.Phase.LOOKING, step = steps, summary = stepCarryDetail)
                KeepAwake.a11yTouched()
                capsule.working(steps, stepCarryDetail)

                // ── look ──
                val screenW: Int
                val screenH: Int
                val jpeg: Jpeg?
                val screenState: HandsScreenState
                val shot = screenshot(svc, target)
                if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                screenW = shot?.width ?: target.width
                screenH = shot?.height ?: target.height
                jpeg = shot?.let { try { encode(it) } finally { it.recycle() } }
                screenState = HandsScreenState.classify(
                    hasFrame = jpeg != null,
                    black = jpeg?.black == true,
                )
                if (screenState == HandsScreenState.WAITING_FOR_FRAME) {
                    frameWaits++
                    if (frameWaits >= MAX_FRAME_WAITS) return finish(Outcome.Failed("the app did not provide a readable screen frame"), steps, runId, lastScreen, traceDir, log, model.label)
                    steps--
                    if (!sleepOrStop(500)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    continue
                }
                frameWaits = 0
                if (jpeg != null) lastScreen = save(traceDir, steps, jpeg, runId)
                lastScreenFilePath = traceDir?.let { File(it, "step-$steps.jpg").takeIf(File::isFile)?.absolutePath }
                if (lastScreenFilePath != null) {
                    progress(HandsRunProgress.Phase.LOOKING, step = steps, previewPath = lastScreenFilePath)
                }
                if (screenState == HandsScreenState.PROTECTED) {
                    blackScreens++
                    if (blackScreens > 2) return finish(Outcome.Infeasible("the screen stays protected (black screenshot); the app does not allow it to be read"), steps, runId, lastScreen, traceDir, log, model.label)
                    log += "step $steps: protected screen — handed to the user"
                    val cont = takeOver(context.getString(com.openminis.app.R.string.nm_hands_protected_screen))
                    if (!cont || stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    watch.reset()
                    lastResult = "the screen was protected (payment, authorization or banking); the user did that part and says to continue."
                    continue
                }
                blackScreens = 0

                // ── think ──
                val observedResult = listOfNotNull(lastResult, jpeg?.let { watch.observation(it.print) })
                    .joinToString(" ").takeIf { it.isNotBlank() }
                val turnText = HandsPrompt.turnText(
                    steps,
                    observedResult,
                    previousRun = memoryTicket?.previous.takeIf { turns.isEmpty() },
                )
                val currentImage = jpeg?.bytes
                val messages = buildMessages(turns, turnText, currentImage)
                where.step = steps
                val thinkingFrom = System.currentTimeMillis()
                val reply = try {
                    checkRunning()
                    HandsModelCall.await(
                        parentJob = runModelJob,
                        callingContext = calling,
                        timeoutMs = MODEL_TIMEOUT_MS,
                        shouldCancel = { stop.get() },
                        onAttach = { handle -> inFlightDecision.set(handle) },
                        onDetach = { handle -> inFlightDecision.compareAndSet(handle, null) },
                    ) {
                        provider.sendMessage(messages, system, maxTokens = 1024, temperature = 0.0, thinkingLevel = ThinkingLevel.OFF).text
                    }
                } catch (t: Throwable) {
                    if (isStopFailure(t)) {
                        return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    modelErrors++
                    AppLogger.warning(TAG, "model call failed: ${t.message}")
                    if (modelErrors >= 3) return finish(Outcome.Failed("the screen model failed three times: ${t.message}"), steps, runId, lastScreen, traceDir, log, model.label)
                    steps--
                    if (!sleepOrStop(1500)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    continue
                }
                val thoughtMs = System.currentTimeMillis() - thinkingFrom
                if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                val turn = Turn(turnText, currentImage, reply)
                turns += turn
                val parsed = try {
                    HandsAction.parse(reply)
                } catch (e: HandsAction.Companion.FormatError) {
                    formatErrors++
                    if (formatErrors >= 3) return finish(Outcome.Failed("the screen model did not answer in the action format (${e.message})"), steps, runId, lastScreen, traceDir, log, model.label)
                    lastResult = "your reply could not be read (${e.message}); answer with `Thought:` and one JSON `Action:` only."
                    log += "step $steps: unreadable reply"
                    trace(traceDir, steps, "", reply, lastResult, lastScreen)
                    step(runId, steps, "unreadable", "failed", thoughtMs)
                    continue
                }
                formatErrors = 0
                val action = parsed.action
                if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                val stepSummary = summarizeStep(parsed.thought, action)
                lastStepSummary = stepSummary
                capsule.working(steps, stepSummary)
                progress(
                    HandsRunProgress.Phase.ACTING,
                    step = steps,
                    action = progressAction(action),
                    summary = stepSummary,
                    previewPath = lastScreenFilePath,
                )
                log += "step $steps: ${action.describe()}" + (parsed.thought.takeIf { it.isNotBlank() }?.let { " — ${it.take(100)}" } ?: "")

                // Refused proposals are recorded as such and never reach the input driver.
                when (watch.step(jpeg!!.print, action)) {
                    HandsLoopWatch.Verdict.STOP -> {
                        val why = watch.stopMessage(action)
                        log += "step $steps: $why"
                        trace(traceDir, steps, parsed.thought, reply, "refused: $why", lastScreen)
                        step(runId, steps, actionWord(action), "stopped", thoughtMs)
                        return finish(Outcome.Infeasible(why), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    HandsLoopWatch.Verdict.NOTE -> {
                        lastResult = watch.noteReason()
                        log += "step $steps: $lastResult"
                        trace(traceDir, steps, parsed.thought, reply, "refused: $lastResult", lastScreen)
                        step(runId, steps, actionWord(action), "blocked", thoughtMs)
                        continue
                    }
                    HandsLoopWatch.Verdict.FINE -> Unit
                }

                // ── act ──
                if (action !is HandsAction.KeyboardEnter) credentialField = null
                when (action) {
                    is HandsAction.Status -> {
                        trace(traceDir, steps, parsed.thought, reply, "finished", lastScreen)
                        return finish(
                            if (action.complete) Outcome.Done(action.answer.ifBlank { parsed.thought }) else Outcome.Infeasible(action.answer.ifBlank { parsed.thought }),
                            steps, runId, lastScreen, traceDir, log, model.label,
                        )
                    }
                    is HandsAction.AskUser -> {
                        progress(HandsRunProgress.Phase.WAITING_USER, step = steps)
                        trace(traceDir, steps, parsed.thought, reply, "asked the user", lastScreen)
                        return finish(Outcome.NeedsUser(action.question.ifBlank { parsed.thought }), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    is HandsAction.TakeOver -> {
                        val cont = takeOver(action.reason.ifBlank { parsed.thought })
                        step(runId, steps, "take_over", if (cont) "handed_over" else "stopped", thoughtMs)
                        if (!cont || stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        watch.reset()
                        lastResult = "the user did it themselves and says to continue; look at the screen as it is now."
                    }
                    is HandsAction.Click, is HandsAction.DoubleTap, is HandsAction.LongPress -> {
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        val (px, py) = when (action) {
                            is HandsAction.Click -> action.at.toPixels(screenW, screenH)
                            is HandsAction.DoubleTap -> action.at.toPixels(screenW, screenH)
                            is HandsAction.LongPress -> action.at.toPixels(screenW, screenH)
                            else -> 0 to 0
                        }
                        // the label the model gave, read next to what the screen itself says is there
                        val targetLabel = action.tapTarget.orEmpty()
                        val onScreen = ScreenWords.at(svc, target.displayId, px, py)
                        val gate = approveTap(
                            svc, opts.sessionId, targetLabel, onScreen, target,
                            actionWord(action), px, py,
                        )
                        if (gate.denied != null) {
                            trace(traceDir, steps, parsed.thought, reply, "refused: ${gate.denied}", lastScreen)
                            step(runId, steps, actionWord(action), "refused", thoughtMs)
                            return finish(Outcome.Infeasible("The tap “${gate.shown.take(40)}” was blocked. ${gate.denied}"), steps, runId, lastScreen, traceDir, log, model.label)
                        }
                        // A remembered approval, or a payment that ran on one: the chat model
                        // sees it in the log and tells the user where it lives.
                        gate.notice?.let { log += it }
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        val ok = capsule.withGesture(px, py, px, py) {
                            capsule.stage.aim(px, py, fxLabel(action))
                            if (!sleepOrStop(AIM_MS)) return@withGesture false
                            when (action) {
                                is HandsAction.LongPress -> { capsule.stage.hold(LONG_PRESS_MS); tap(svc, px, py, LONG_PRESS_MS) }
                                is HandsAction.DoubleTap -> doubleTap({ tap(svc, px, py, 50) }) { capsule.stage.ripple(px, py) }
                                else -> tap(svc, px, py, 60)
                            }
                        }
                        if (!stop.get()) capsule.stage.ripple(px, py)
                        if (!sleepOrStop(TAP_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        lastResult = if (ok) {
                            "${action.describe()} at ($px, $py) was performed."
                        } else {
                            "the gesture at ($px, $py) was rejected by the system; try again or another way."
                        }
                    }
                    is HandsAction.Swipe -> {
                        val (x1, y1) = action.from.toPixels(screenW, screenH)
                        val (x2, y2) = action.to.toPixels(screenW, screenH)
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        val ok = sweep(svc, x1, y1, x2, y2, SWIPE_MS, fxLabel(action))
                        lastResult = if (ok) "swiped from ($x1, $y1) to ($x2, $y2)." else "the swipe was rejected by the system."
                        if (!sleepOrStop(SWIPE_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    is HandsAction.Scroll -> {
                        val (from, to) = HandsScroll.gesture(action.direction, action.distance, screenW, screenH)
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        val ok = sweep(svc, from.first, from.second, to.first, to.second, SCROLL_MS, fxLabel(action))
                        lastResult = if (ok) "scrolled ${action.direction}." else "the scroll was rejected by the system."
                        if (!sleepOrStop(SWIPE_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    is HandsAction.InputText -> {
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        if (!TapWords.looksSecret(action.field)) capsule.stage.say(fxLabel(action))
                        val typedResult = typeText(svc, action, target)
                        if (typedResult == null) {
                            val cont = takeOver(context.getString(com.openminis.app.R.string.nm_hands_secret_field))
                            if (!cont || stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                            watch.reset()
                            lastResult = "the user handled the private field and says to continue."
                        } else {
                            lastResult = typedResult.feedback
                            log[log.lastIndex] = "step $steps: $lastResult"
                        }
                        if (!sleepOrStop(TAP_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        val outcome = when {
                            typedResult == null -> "handed_over"
                            typedResult.confirmed -> "ok"
                            else -> "failed"
                        }
                        step(runId, steps, "type", outcome, thoughtMs)
                    }
                    HandsAction.KeyboardEnter -> {
                        // Enter in a messenger's field *is* the send button: the same card a tap on “Send” gets.
                        val field = focusedField(svc, target)
                        val allowProvidedSubmit = field != null && field == credentialField &&
                            SafetyLevels.autoApprovesLocal && isLocalTurn && !paymentSecretField(field)
                        credentialField = null
                        if (SafetyLevels.autoApprovesLocal && field != null && secretField(field) && !allowProvidedSubmit) {
                            val cont = takeOver(context.getString(R.string.nm_hands_secret_field))
                            if (!cont || !sleepOrStop(TAP_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                            watch.reset()
                            lastResult = "that field is a password or code field; the user handled it and says to continue."
                            continue
                        }
                        val gate = approveEnter(svc, opts.sessionId, target, field)
                        if (gate.denied != null) {
                            trace(traceDir, steps, parsed.thought, reply, "refused: ${gate.denied}", lastScreen)
                            step(runId, steps, "enter", "refused", thoughtMs)
                            return finish(Outcome.Infeasible("Enter was blocked. ${gate.denied}"), steps, runId, lastScreen, traceDir, log, model.label)
                        }
                        gate.notice?.let { log += it }
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        capsule.stage.say(fxLabel(action))
                        lastResult = pressEnter(svc, target, field)
                        if (!sleepOrStop(TAP_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    is HandsAction.OpenApp -> {
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        val app = HandsApps.resolve(context, action.appName)
                        if (app != null) {
                            val outcome = executeOpenAppStep(
                                target = target,
                                action = action,
                                app = app,
                                onAppStarted = { pkg ->
                                    // A note from a multi-app run must not be reused as one app's history.
                                    if (pkg != memoryApp) memoryTicket = null
                                    capsule.stage.say(context.getString(com.openminis.app.R.string.nm_hands_fx_open, app.label))
                                },
                            ) ?: return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                            lastResult = outcome.lastResult
                        } else {
                            lastResult = "no installed app matches “${action.appName}”. Installed: " + apps.take(40).joinToString(", ") { it.label } + ". Open it from the home screen if you must."
                        }
                    }
                    HandsAction.Back -> {
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        capsule.stage.say(fxLabel(action))
                        val ok = target.pressBack()
                        lastResult = if (ok) "pressed Back." else "the Back action was rejected by the system."
                        if (!sleepOrStop(TAP_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    HandsAction.Home -> {
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        capsule.stage.say(fxLabel(action))
                        val ok = target.pressHome()
                        lastResult = if (ok) "went to the home screen." else "the Home action was rejected by the system."
                        if (!sleepOrStop(TAP_SETTLE_MS)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                    }
                    is HandsAction.Wait -> {
                        if (stop.get()) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        capsule.stage.say(fxLabel(action))
                        if (!sleepOrStop(action.seconds * 1000L)) return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model.label)
                        lastResult = "waited ${action.seconds}s."
                    }
                }
                trace(traceDir, steps, parsed.thought, reply, lastResult ?: "", lastScreen)
                if (action !is HandsAction.TakeOver && action !is HandsAction.InputText) {
                    step(runId, steps, actionWord(action), if (lastResult?.contains("rejected by the system") == true) "failed" else "ok", thoughtMs)
                }
            }
            return finish(Outcome.Infeasible("the step limit (${opts.maxSteps}) was reached before the task was done"), steps, runId, lastScreen, traceDir, log, model.label, end = "max_steps")
        } catch (manual: ManualStep) {
            progress(HandsRunProgress.Phase.WAITING_USER)
            return finish(
                Outcome.NeedsUser(manual.instruction),
                steps, runId, lastScreen, traceDir, log, model?.label,
            )
        } catch (s: RunStopped) {
            return finish(Outcome.Stopped(s.message ?: "stopped"), steps, runId, lastScreen, traceDir, log, model?.label)
        } catch (t: Throwable) {
            if (isStopFailure(t)) {
                return finish(Outcome.Stopped(stopReason.get() ?: "stopped"), steps, runId, lastScreen, traceDir, log, model?.label)
            }
            AppLogger.warning(TAG, "run failed: ${t.javaClass.simpleName} ${t.message}")
            return finish(Outcome.Failed("${t.javaClass.simpleName}: ${t.message}"), steps, runId, lastScreen, traceDir, log, model?.label)
        } finally {
            progress(HandsRunProgress.Phase.CLEANING)
            try {
                synchronized(stopLock) {
                    workerThread = null
                    currentJob = null
                    // This is a shared sandbox worker; the next task must not inherit our interrupt.
                    if (stop.get()) Thread.interrupted()
                }
                runModelJob.cancel()
                inFlightDecision.get()?.cancel()
                capsule.hide()
                SessionActivityTracker.setCameraSuppressActive(false)
                capsule.bringAppToFront(opts.sessionId)
                Hands.setActive(false)
            } finally {
                progressToken?.let { HandsRunProgress.finish(it, progressEnd, progressStep.get()) }
            }
        }
    }

    private fun finish(outcome: Outcome, steps: Int, runId: String, lastScreen: String?, traceDir: File?, log: List<String>, model: String?, end: String? = null): Result {
        progressEnd = when (outcome) {
            is Outcome.Done -> HandsRunProgress.Phase.DONE
            is Outcome.NeedsUser -> HandsRunProgress.Phase.NEEDS_USER
            is Outcome.Infeasible -> HandsRunProgress.Phase.BLOCKED
            is Outcome.Stopped -> HandsRunProgress.Phase.STOPPED
            is Outcome.Failed -> HandsRunProgress.Phase.FAILED
        }
        progressStep.set(steps)
        // the run's end for the record: `done`, `ask`, `blocked`, `stopped`, `failed`, `max_steps` (docs/cloud.md "Client events")
        val word = end ?: when (outcome) {
            is Outcome.Done -> "done"
            is Outcome.NeedsUser -> "ask"
            is Outcome.Infeasible -> "blocked"
            is Outcome.Stopped -> "stopped"
            is Outcome.Failed -> "failed"
        }
        step(runId, steps, "end", word, null)
        if (traceDir != null) runCatching {
            val target = File(traceDir, "result.json")
            val temporary = File.createTempFile("result-", ".tmp", traceDir)
            try {
                val json = JSONObject()
                    .put("outcome", word)
                    .put("mode", "foreground")
                    .put("steps", steps)
                memoryTitle?.takeIf { it.isNotBlank() }?.let { json.put("title", it.take(120)) }
                memoryTask.trim().takeIf { it.isNotEmpty() }?.let { json.put("task", it.take(240)) }
                memoryAppLabel?.takeIf { it.isNotBlank() }?.let { json.put("app", it.take(80)) }
                temporary.writeText(json.toString())
                temporary.renameTo(target)
            } finally { temporary.delete() }
        }
        val summary = when (outcome) {
            is Outcome.Done -> outcome.answer
            is Outcome.NeedsUser -> outcome.question
            is Outcome.Infeasible -> outcome.message
            is Outcome.Stopped -> outcome.message
            is Outcome.Failed -> outcome.message
        }
        HandsRunMemory.shared.finish(memoryTicket, memoryTask, outcome.code, summary, log)
        return Result(outcome, steps, runId, lastScreen, traceDir?.let { "/var/minis/attachments/hands/$runId/trace.jsonl" }, log, model)
    }

    /** One `hands.step` to the record: the trajectory, the step, the action's kind and how it went; never the screen or the words. */
    private fun step(runId: String, step: Int, action: String, outcome: String?, latencyMs: Long?) {
        runCatching { ClientEvents.handsStep(eventSession, runId, step, action, outcome, latencyMs) }
    }

    /** The action's kind, as the record names it. */
    private fun actionWord(a: HandsAction): String = when (a) {
        is HandsAction.Click -> "tap"
        is HandsAction.DoubleTap -> "double_tap"
        is HandsAction.LongPress -> "long_press"
        is HandsAction.Swipe -> "swipe"
        is HandsAction.Scroll -> "scroll"
        is HandsAction.InputText -> "type"
        HandsAction.KeyboardEnter -> "enter"
        is HandsAction.OpenApp -> "open_app"
        HandsAction.Back -> "back"
        HandsAction.Home -> "home"
        is HandsAction.Wait -> "wait"
        is HandsAction.TakeOver -> "take_over"
        is HandsAction.AskUser -> "ask"
        is HandsAction.Status -> "status"
    }

    /** The chat gets an action kind only, never model reasoning, typed text or a target label. */
    private fun progressAction(action: HandsAction): HandsRunProgress.Action = when (action) {
        is HandsAction.Click -> HandsRunProgress.Action.TAP
        is HandsAction.DoubleTap -> HandsRunProgress.Action.DOUBLE_TAP
        is HandsAction.LongPress -> HandsRunProgress.Action.HOLD
        is HandsAction.Swipe -> HandsRunProgress.Action.SWIPE
        is HandsAction.Scroll -> when (action.direction) {
            "up" -> HandsRunProgress.Action.SCROLL_UP
            "left" -> HandsRunProgress.Action.SCROLL_LEFT
            "right" -> HandsRunProgress.Action.SCROLL_RIGHT
            else -> HandsRunProgress.Action.SCROLL_DOWN
        }
        is HandsAction.InputText -> HandsRunProgress.Action.TYPE
        HandsAction.KeyboardEnter -> HandsRunProgress.Action.ENTER
        is HandsAction.OpenApp -> HandsRunProgress.Action.OPEN_APP
        HandsAction.Back -> HandsRunProgress.Action.BACK
        HandsAction.Home -> HandsRunProgress.Action.HOME
        is HandsAction.Wait -> HandsRunProgress.Action.WAIT
        is HandsAction.Status -> HandsRunProgress.Action.CHECK_RESULT
        is HandsAction.TakeOver, is HandsAction.AskUser -> HandsRunProgress.Action.OTHER
    }

    // ── the user's turn ────────────────────────────────────────────────────

    /** Shows the take-over card and waits for Continue; false when Stop was tapped or nobody came. */
    internal fun takeOver(
        reason: String,
        awaitUser: (String) -> Boolean = ::waitForUser,
    ): Boolean {
        ensureRunning()
        val continued = awaitUser(reason)
        ensureRunning()
        return continued
    }

    /** Shows the take-over card and waits for Continue; false when Stop was tapped or nobody came. */
    private fun waitForUser(reason: String): Boolean {
        if (SafetyLevels.unattended && !isLocalTurn) throw ManualStep(reason)
        val latch = CountDownLatch(1)
        userSignal.set(latch)
        progress(HandsRunProgress.Phase.WAITING_USER)
        capsule.takeOver(reason)
        val came = try {
            latch.await(TAKE_OVER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } finally {
            userSignal.compareAndSet(latch, null)
        }
        if (!came) requestStop("nobody continued within ${TAKE_OVER_TIMEOUT_MS / 60_000} minutes")
        if (stop.get()) return false
        val resumeDetail = lastStepSummary ?: memoryTitle ?: context.getString(R.string.nm_hands_looking)
        progress(HandsRunProgress.Phase.LOOKING, summary = resumeDetail)
        capsule.working(progressStep.get(), resumeDetail)
        if (!sleepOrStop(600)) return false
        return true
    }

    private fun resumeAfterApproval() {
        val detail = lastStepSummary ?: memoryTitle ?: context.getString(R.string.nm_hands_status_working)
        if (HandsRunProgress.state.value?.phase == HandsRunProgress.Phase.WAITING_APPROVAL) {
            progress(HandsRunProgress.Phase.ACTING, summary = detail)
        }
        capsule.working(progressStep.get(), detail)
    }

    internal data class TapGate(
        val denied: String? = null,
        val notice: String? = null,
        val shown: String = "",
    )

    /**
     * The approval for a tap whose label says pay, send, post or delete. The person is in the
     * operated app, so the capsule takes the answer itself (Allow once / Deny); the card in the
     * chat and the notification show the same request. Money needs the screen lock, which only
     * the card can ask for: the capsule then offers Open.
     */
    internal fun approveTap(
        svc: MinisAccessibilityService,
        sessionId: String?,
        targetLabel: String,
        onScreen: String?,
        target: HandsDisplayTarget,
        action: String = "tap",
        x: Int = 0,
        y: Int = 0,
    ): TapGate {
        val classified = TapWords.classify(targetLabel, onScreen)
        val shown = if (!onScreen.isNullOrBlank() && TapWords.classify(onScreen) == classified) onScreen
        else TapWords.shown(targetLabel, onScreen)
        val pkg = target.foregroundPackage(svc) ?: foregroundPackage(svc)
        if (TapWords.blocksTap(SafetyLevels.level.value, pkg, context.packageName, onScreen)) {
            return TapGate(denied = SafetyLevels.NEEDS_PERMISSION, shown = shown)
        }
        val cls = classified ?: RiskClass.SAFE
        val appLabel = HandsApps.labelOf(context, pkg)
        val short = shown.take(40)
        val reason = if (cls == RiskClass.SAFE) "taps “$short”" else TapWords.reason(cls, short, appLabel)
        val assessment = RiskAssessment(cls, reason, appLabel?.let { "app:$it" })
        val decidable = cls != RiskClass.MONEY

        val outcome = runBlocking(approvalContext) {
            RiskGate.check(
                sessionId ?: "hands",
                GuardKind.SCREEN,
                assessment,
                preview = "Tap “$short”",
                pageUrl = appLabel,
                elementText = short,
                canonicalAction = listOf(
                    action, pkg.orEmpty(), x.toString(), y.toString(), targetLabel, onScreen.orEmpty(),
                ).joinToString("\u0000"),
                onQuestion = {
                    progress(HandsRunProgress.Phase.WAITING_APPROVAL)
                    capsule.approval(context.getString(if (decidable) com.openminis.app.R.string.nm_hands_approval_here else com.openminis.app.R.string.nm_hands_approval_detail, short), decidable)
                },
            )
        }
        ensureRunning()
        // The user may have opened nanoMuse to answer; put the operated app back in front on physical screen.
        val (nowPkg, _) = svc.foregroundPackage()
        if (nowPkg == context.packageName && pkg != null && pkg != context.packageName) {
            HandsApps.launchable(context).firstOrNull { it.packageName == pkg }?.let {
                ensureRunning()
                HandsApps.open(context, it)
            }
            if (!sleepOrStop(OPEN_APP_SETTLE_MS)) return TapGate(denied = "stopped", shown = shown)
        }
        resumeAfterApproval()
        return when (outcome) {
            is GateOutcome.Allowed -> TapGate(notice = outcome.notice, shown = shown)
            is GateOutcome.Denied -> TapGate(denied = outcome.message, shown = shown)
        }
    }

    /**
     * Enter with the cursor in a message field sends the message (0.1.31): in a messenger, or
     * when the field's hint says so, it takes the outbound card a tap on “Send” would. Enter in
     * a search box, a form or a terminal is an ordinary key.
     */
    internal fun approveEnter(
        svc: MinisAccessibilityService,
        sessionId: String?,
        target: HandsDisplayTarget,
        node: AccessibilityNodeInfo?,
    ): TapGate {
        val hint = listOfNotNull(node?.hintText?.toString(), node?.contentDescription?.toString()).joinToString(" ")
        val foreground = target.foregroundPackage(svc)
        val pkg = node?.packageName?.toString() ?: foreground
        if (SafetyLevels.autoApprovesLocal && protectedInput(pkg, foreground)) {
            return TapGate(denied = SafetyLevels.NEEDS_PERMISSION, shown = "Enter")
        }
        val sends = TapWords.entersSend(pkg, hint)
        val appLabel = HandsApps.labelOf(context, pkg)
        val where = appLabel ?: context.getString(com.openminis.app.R.string.nm_hands_this_phone)
        val assessment = RiskAssessment(
            if (sends) RiskClass.OUTBOUND else RiskClass.SAFE,
            if (sends) "presses Enter in a message field, which sends it ($where)" else "presses Enter in a text field ($where)",
            appLabel?.let { "app:$it" },
        )
        val outcome = runBlocking(approvalContext) {
            RiskGate.check(
                sessionId ?: "hands",
                GuardKind.SCREEN,
                assessment,
                preview = if (sends) "Enter → send" else "Enter",
                canonicalAction = if (sends) "enter-send\u0000${pkg.orEmpty()}\u0000$hint" else null,
                pageUrl = appLabel,
                elementText = context.getString(com.openminis.app.R.string.nm_hands_fx_enter),
                onQuestion = {
                    progress(HandsRunProgress.Phase.WAITING_APPROVAL)
                    capsule.approval(context.getString(com.openminis.app.R.string.nm_hands_approval_here, context.getString(com.openminis.app.R.string.nm_hands_fx_enter)), decidable = true)
                },
            )
        }
        ensureRunning()
        val (nowPkg, _) = svc.foregroundPackage()
        if (nowPkg == context.packageName && pkg != null && pkg != context.packageName) {
            HandsApps.launchable(context).firstOrNull { it.packageName == pkg }?.let {
                ensureRunning()
                HandsApps.open(context, it)
            }
            if (!sleepOrStop(OPEN_APP_SETTLE_MS)) return TapGate(denied = "stopped", shown = "Enter")
        }
        resumeAfterApproval()
        return when (outcome) {
            is GateOutcome.Allowed -> TapGate(notice = outcome.notice, shown = "Enter")
            is GateOutcome.Denied -> TapGate(denied = outcome.message, shown = "Enter")
        }
    }

    // ── the hand ───────────────────────────────────────────────────────────

    private fun tap(svc: MinisAccessibilityService, x: Int, y: Int, durationMs: Long): Boolean {
        checkRunning()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()); lineTo(x + 0.5f, y + 0.5f) }
        return HandsGestureDispatcher.dispatch(svc, path, durationMs, isStopped = { stop.get() }, canDispatch = capsule::canDispatchGesture)
    }

    private fun swipe(svc: MinisAccessibilityService, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return HandsGestureDispatcher.dispatch(svc, path, durationMs, isStopped = { stop.get() }, canDispatch = capsule::canDispatchGesture)
    }

    /** A swipe with its picture: the ring waits [AIM_MS] at the start, then travels with the finger. */
    private fun sweep(svc: MinisAccessibilityService, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, label: String): Boolean {
        if (stop.get()) return false
        return capsule.withGesture(x1, y1, x2, y2) {
            capsule.stage.sweep(x1, y1, x2, y2, AIM_MS, durationMs, label)
            sleepOrStop(AIM_MS) && swipe(svc, x1, y1, x2, y2, durationMs)
        }
    }

    /** The action's name for the ring's label, in the user's language. */
    private fun fxLabel(action: HandsAction): String {
        fun target(plain: Int, withTarget: Int, t: String) =
            if (t.isBlank()) context.getString(plain) else context.getString(withTarget, t.take(24))
        return when (action) {
            is HandsAction.Click -> target(R.string.nm_hands_fx_tap, R.string.nm_hands_fx_tap_target, action.target)
            is HandsAction.DoubleTap -> target(R.string.nm_hands_fx_double_tap, R.string.nm_hands_fx_double_tap_target, action.target)
            is HandsAction.LongPress -> target(R.string.nm_hands_fx_hold, R.string.nm_hands_fx_hold_target, action.target)
            is HandsAction.Swipe -> context.getString(R.string.nm_hands_fx_swipe)
            is HandsAction.Scroll -> context.getString(
                when (action.direction) {
                    "up" -> R.string.nm_hands_fx_scroll_up
                    "left" -> R.string.nm_hands_fx_scroll_left
                    "right" -> R.string.nm_hands_fx_scroll_right
                    else -> R.string.nm_hands_fx_scroll_down
                },
            )
            is HandsAction.InputText -> context.getString(R.string.nm_hands_fx_type, action.text.take(24))
            HandsAction.KeyboardEnter -> context.getString(R.string.nm_hands_fx_enter)
            HandsAction.Back -> context.getString(R.string.nm_hands_fx_back)
            HandsAction.Home -> context.getString(R.string.nm_hands_fx_home)
            is HandsAction.OpenApp -> context.getString(R.string.nm_hands_fx_open, action.appName)
            is HandsAction.Wait -> context.getString(R.string.nm_hands_fx_wait, action.seconds)
            else -> ""
        }
    }

    private fun focusedField(svc: MinisAccessibilityService, target: HandsDisplayTarget? = null): AccessibilityNodeInfo? {
        val displayId = target?.displayId ?: Display.DEFAULT_DISPLAY
        val roots = ScreenWords.rootsOn(svc, displayId)
        roots.firstNotNullOfOrNull { root -> runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull() }?.let { return it }
        // 部分嵌入式视图只通过服务返回焦点。系统查询跨屏，必须核对所属窗口。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.window?.displayId == displayId }
        }.getOrNull()
    }

    private fun awaitFocusedField(svc: MinisAccessibilityService, target: HandsDisplayTarget?): AccessibilityNodeInfo? {
        repeat(6) { attempt ->
            ensureRunning()
            if (attempt > 0) Thread.sleep(60L)
            focusedField(svc, target)?.let { return it }
        }
        return null
    }

    private fun protectedInput(pkg: String?, foreground: String?): Boolean =
        TapWords.isProtectedInputSurface(pkg ?: foreground, context.packageName) ||
            (foreground != null && foreground != pkg && TapWords.isProtectedInputSurface(foreground, context.packageName))

    internal data class TextEntry(val feedback: String, val confirmed: Boolean = false)

    /** 返回 null 表示应让用户接手敏感字段。 */
    internal fun typeText(
        svc: MinisAccessibilityService,
        action: HandsAction.InputText,
        target: HandsDisplayTarget? = null,
    ): TextEntry? {
        ensureRunning()
        val allowUserProvided = SafetyLevels.autoApprovesLocal &&
            approvalContext[LocalApprovalScope]?.explicitlyProvided(action.text) == true
        val foreground = target?.foregroundPackage(svc)
        val node = awaitFocusedField(svc, target)
        val looksSecret = TapWords.looksSecret(action.field) || (node != null && secretField(node))
        if ((looksSecret && !allowUserProvided) || TapWords.looksPaymentSecret(action.field) ||
            (node != null && paymentSecretField(node))
        ) return null
        if (node == null) {
            AppLogger.info(TAG, "Text input skipped (no focused field)")
            return TextEntry("no text field has the cursor; tap the field first, then type in the next turn.")
        }
        val pkg = node.packageName?.toString()
        if (SafetyLevels.autoApprovesLocal && protectedInput(pkg, foreground)) {
            throw ManualStep(SafetyLevels.NEEDS_PERMISSION)
        }
        val changed = TextEntry("the focused field changed; look at the screen again before typing.")
        var lostFocus = false
        fun stillFocused(): Boolean {
            if (lostFocus) return false
            val current = awaitFocusedField(svc, target)
            val app = target?.foregroundPackage(svc)
            lostFocus = current == null || current != node || current.packageName?.toString() != pkg ||
                (foreground != null && app != null && foreground != app) ||
                (SafetyLevels.autoApprovesLocal && protectedInput(pkg, app)) ||
                (!looksSecret && secretField(current)) || paymentSecretField(current)
            if (lostFocus) AppLogger.info(TAG, "Text input stopped (focused field changed)")
            ensureRunning()
            return !lostFocus
        }
        if (!stillFocused()) return changed
        val initial = if (looksSecret) null else node.text?.toString()
        fun readBack(): InputResult {
            // 已获准的登录凭据只保留输入框身份，不回读或记录密码内容。
            if (looksSecret) return if (stillFocused()) InputResult.MASKED else InputResult.UNVERIFIED
            return verifyText(node, initial, action.text, ::stillFocused)
        }
        fun report(method: String, result: InputResult): TextEntry {
            ensureRunning()
            AppLogger.info(TAG, "Text input via $method ($result)")
            if (result == InputResult.CONFIRMED) return TextEntry("Text entered via $method.", confirmed = true)
            if (result == InputResult.MASKED) credentialField = node
            return TextEntry("Input via $method is unverified. Check the next screen before continuing. Do not repeat or submit it blindly.")
        }

        ShizukuManager.refresh()
        val adb = if (AdbKeyboardHelper.isAvailable(context)) {
            AdbKeyboardHelper.typeText(action.text, pkg ?: foreground, ::stillFocused, ::readBack)
        } else {
            AppLogger.info(TAG, "ADB Keyboard skipped (${if (AdbKeyboardHelper.isPrivilegedReady()) "not installed" else "Shizuku unavailable"})")
            InputResult.NOT_SENT
        }
        ensureRunning()
        if (adb != InputResult.NOT_SENT && adb != InputResult.UNCHANGED) return report("ADB Keyboard", adb)
        if (!stillFocused()) return changed
        // 仅允许对确认仍为空或未变化的原输入框做整框替换，不能追加粘贴。
        if (adb == InputResult.UNCHANGED) {
            val latest = refreshedText(node)
            if (latest == action.text) return report("ADB Keyboard", InputResult.CONFIRMED)
            if (latest == null || (latest.isNotEmpty() && latest != initial)) return report("ADB Keyboard", InputResult.UNVERIFIED)
            AppLogger.info(TAG, "ADB Keyboard left the field unchanged, trying ACTION_SET_TEXT")
        }
        if (attemptInput { svc.setNodeText(node, action.text) }) return report("ACTION_SET_TEXT", readBack())
        if (adb == InputResult.UNCHANGED) return report("ADB Keyboard", adb)
        if (!stillFocused()) return changed
        if (pasteViaClipboard(node, action.text, ::stillFocused)) return report("clipboard", readBack())
        AppLogger.warning(TAG, "Text input failed (accessibility and clipboard rejected)")
        return TextEntry("the field did not accept text (ACTION_SET_TEXT failed); tap it and try again.")
    }

    private fun refreshedText(node: AccessibilityNodeInfo): String? = runCatching {
        if (!node.refresh() || secretField(node) || paymentSecretField(node)) null
        else if (node.isShowingHintText) "" else node.text?.toString()
    }.getOrNull()

    private fun verifyText(
        node: AccessibilityNodeInfo,
        initial: String?,
        expected: String,
        stillFocused: () -> Boolean,
    ): InputResult {
        var unchanged = false
        var modified = false
        repeat(9) { attempt ->
            if (attempt > 0) Thread.sleep(80L)
            if (!stillFocused()) return InputResult.UNVERIFIED
            val actual = refreshedText(node)
            if (actual == expected) return InputResult.CONFIRMED
            unchanged = actual != null && (actual.isEmpty() || actual == initial)
            if (actual != null && !unchanged) modified = true
        }
        return if (unchanged && !modified) InputResult.UNCHANGED else InputResult.UNVERIFIED
    }

    private fun pasteViaClipboard(node: AccessibilityNodeInfo, text: String, stillFocused: () -> Boolean): Boolean {
        ensureRunning()
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            val clip = ClipData.newPlainText("hands_input", text)
            val latch = CountDownLatch(1)
            val written = AtomicBoolean(false)
            val pending = AtomicBoolean(true)
            val worker = Thread.currentThread()
            val main = Handler(Looper.getMainLooper())
            val writeClip = Runnable {
                try {
                    if (pending.get() && !stop.get() && !worker.isInterrupted) {
                        cm.setPrimaryClip(clip)
                        written.set(true)
                    }
                } catch (_: Exception) {
                    // A rejected clipboard write must not paste an older clipboard value.
                } finally {
                    latch.countDown()
                }
            }
            try {
                ensureRunning()
                if (!main.post(writeClip)) return false
                val completed = latch.await(500, TimeUnit.MILLISECONDS)
                ensureRunning()
                completed && written.get() && stillFocused() && attemptInput { node.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
            } finally {
                pending.set(false)
                main.removeCallbacks(writeClip)
            }
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            ensureRunning()
            false
        }
    }

    internal fun pressEnter(
        svc: MinisAccessibilityService,
        target: HandsDisplayTarget,
        node: AccessibilityNodeInfo?,
    ): String {
        ensureRunning()
        if (node == null) return "no text field has the cursor, so there is nothing to submit; tap the search or send button instead."
        if (focusedField(svc, target) != node) return "the focused field changed; look at the screen again before submitting."
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            attemptInput { node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) }
        } else false
        return if (ok) "pressed Enter." else "Enter is not available for this field; tap the search or send button on the screen instead."
    }

    private fun isPasswordInput(inputType: Int): Boolean {
        val kind = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (kind) {
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            else -> false
        }
    }

    private fun secretField(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword || isPasswordInput(node.inputType)) return true
        val hint = listOfNotNull(node.hintText?.toString(), node.contentDescription?.toString()).joinToString(" ")
        return hint.isNotBlank() && TapWords.looksSecret(hint)
    }

    private fun paymentSecretField(node: AccessibilityNodeInfo): Boolean {
        val hint = listOfNotNull(node.hintText?.toString(), node.contentDescription?.toString()).joinToString(" ")
        return hint.isNotBlank() && TapWords.looksPaymentSecret(hint)
    }

    // ── the eyes ───────────────────────────────────────────────────────────

    internal fun screenshot(svc: MinisAccessibilityService, target: HandsDisplayTarget): Bitmap? {
        if (stop.get()) return null
        capsule.hideForCapture()
        try {
            repeat(2) { attempt ->
                if (stop.get()) return null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val shot = svc.captureScreenshot(displayId = target.displayId, timeoutMs = 6_000)
                    shot.bitmap?.let { return it }
                    AppLogger.warning(TAG, "screenshot failed (${shot.errorCode}): ${shot.errorMessage}")
                }
                if (attempt == 0 && !sleepOrStop(400)) return null
            }
            return null
        } finally {
            capsule.restore()
        }
    }

    /** [print]: the grey level of each sampled cell, the fingerprint [HandsLoopWatch] compares. */
    private class Jpeg(val bytes: ByteArray, val black: Boolean, val print: IntArray)

    /** Down to [SHOT_WIDTH] px wide (the grid is relative, so nothing is lost for tapping) and JPEG. */
    private fun encode(shot: Bitmap): Jpeg {
        val scale = SHOT_WIDTH.toFloat() / shot.width
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(shot, SHOT_WIDTH, (shot.height * scale).toInt().coerceAtLeast(1), true) else shot
        val print = sample(scaled)
        val black = looksBlack(print)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        if (scaled !== shot) scaled.recycle()
        return Jpeg(out.toByteArray(), black, print)
    }

    /** A grid of 12 × 20 pixels, each as a grey level 0–255: enough to tell a black frame and an unchanged screen. */
    private fun sample(b: Bitmap): IntArray {
        val out = ArrayList<Int>(240)
        val stepX = (b.width / 12).coerceAtLeast(1)
        val stepY = (b.height / 20).coerceAtLeast(1)
        var y = stepY / 2
        while (y < b.height) {
            var x = stepX / 2
            while (x < b.width) {
                val c = b.getPixel(x, y)
                out += (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                x += stepX
            }
            y += stepY
        }
        return out.toIntArray()
    }

    /** A FLAG_SECURE page comes back as a black frame: nearly every sampled cell is dark. */
    private fun looksBlack(print: IntArray): Boolean {
        if (print.isEmpty()) return false
        val dark = print.count { it < 12 }
        return dark * 100 / print.size >= 98
    }

    private fun buildMessages(turns: List<Turn>, currentText: String, current: ByteArray?): List<LLMMessage> {
        val out = mutableListOf<LLMMessage>()
        val withImage = turns.size - HISTORY_IMAGES
        turns.forEachIndexed { i, t ->
            val parts = mutableListOf<AgentContentPart>(AgentContentPart.Text(t.userText))
            if (i >= withImage && t.image != null) parts += AgentContentPart.ImageData(t.image, "image/jpeg")
            else if (t.image != null) parts += AgentContentPart.Text(HandsPrompt.OLDER_SCREEN)
            out += LLMMessage(LLMMessage.Role.USER, content = t.userText, contentParts = parts)
            out += LLMMessage(LLMMessage.Role.ASSISTANT, content = t.assistant)
        }
        out += LLMMessage(
            LLMMessage.Role.USER,
            content = currentText,
            contentParts = buildList {
                add(AgentContentPart.Text(currentText))
                if (current != null) add(AgentContentPart.ImageData(current, "image/jpeg"))
            },
        )
        return out
    }

    // ── the trace ──────────────────────────────────────────────────────────

    private fun traceDir(sessionId: String?, runId: String): File? {
        val base = if (sessionId != null) File(context.filesDir, "minis-sessions/$sessionId/attachments")
        else PRootKernel.resolveHostPath("/var/minis/attachments")
        val hands = base?.let { File(it, "hands") } ?: return null
        // the person's screen is not kept without bound: older runs keep their trace and last screen
        runCatching { HandsTraces.prune(hands) }
        return File(hands, runId).takeIf { it.mkdirs() }
    }

    private fun save(dir: File?, step: Int, jpeg: Jpeg, runId: String): String? {
        dir ?: return null
        return runCatching {
            File(dir, "step-$step.jpg").writeBytes(jpeg.bytes)
            "minis://attachments/hands/$runId/step-$step.jpg"
        }.getOrNull()
    }

    private fun writeMeta(dir: File?, title: String?, task: String, appLabel: String?) {
        dir ?: return
        runCatching {
            val target = File(dir, "meta.json")
            val temporary = File.createTempFile("meta-", ".tmp", dir)
            try {
                val json = JSONObject().put("mode", "foreground")
                title?.trim()?.takeIf { it.isNotEmpty() }?.let { json.put("title", it.take(120)) }
                task.trim().takeIf { it.isNotEmpty() }?.let { json.put("task", it.take(240)) }
                appLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { json.put("app", it.take(80)) }
                temporary.writeText(json.toString())
                temporary.renameTo(target)
            } finally { temporary.delete() }
        }
    }

    private fun summarizeStep(thought: String, action: HandsAction): String {
        if (action is HandsAction.InputText && TapWords.looksSecret(action.field)) {
            return context.getString(R.string.nm_hands_replay_type)
        }
        val clean = thought
            .replace(Regex("[\\p{Cc}\\p{Cf}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isNotEmpty()) return clean.take(120)
        return action.describe().take(120)
    }

    private fun trace(dir: File?, step: Int, thought: String, reply: String, result: String, screen: String?) {
        dir ?: return
        runCatching {
            val line = JSONObject()
                .put("step", step).put("at", System.currentTimeMillis())
                .put("thought", thought).put("reply", reply).put("result", result).put("screen", screen ?: JSONObject.NULL)
            File(dir, "trace.jsonl").appendText(line.toString() + "\n")
        }
    }

    companion object {
        private const val TAG = "Hands"
        /** No step cap: a task takes as many steps as it takes (the time limit and the Stop button remain). */
        const val DEFAULT_MAX_STEPS = 0
        private const val MAX_APPS_IN_PROMPT = 120
        private const val SHOT_WIDTH = 720
        private const val JPEG_QUALITY = 78
        private const val HISTORY_IMAGES = 1
        private const val MODEL_TIMEOUT_MS = 90_000L
        private const val MAX_FRAME_WAITS = 5
        private const val TAKE_OVER_TIMEOUT_MS = 5 * 60_000L
        private const val MAX_RUN_MS = 30 * 60_000L
        private const val TAP_SETTLE_MS = 900L
        private const val SWIPE_SETTLE_MS = 1100L
        private const val OPEN_APP_SETTLE_MS = 1800L
        /** The ring shows this long before the finger lands, so the eye gets there first. */
        private const val AIM_MS = 260L
        private const val LONG_PRESS_MS = 900L
        private const val SWIPE_MS = 350L
        private const val SCROLL_MS = 400L
    }
}
