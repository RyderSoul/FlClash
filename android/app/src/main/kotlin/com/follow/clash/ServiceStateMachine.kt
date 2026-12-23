package com.follow.clash

import com.follow.clash.common.BroadcastAction
import com.follow.clash.common.RunId
import com.follow.clash.common.RunIntentArbiter
import com.follow.clash.common.runIdOf
import com.follow.clash.models.RunObservation
import com.follow.clash.models.SharedState
import com.follow.clash.models.StoredState
import com.follow.clash.plugins.ServiceChannel
import com.follow.clash.service.models.NotificationParams
import com.follow.clash.service.models.VpnOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private typealias OpenRun = suspend (RunRequest, VpnOptions, StartKind, StoredState?) -> Unit

/**
 * Callers request a transition; the newest request always wins. No step assigns [runState]:
 * [publish] derives it from the latest intent, the transition in flight and what the host really
 * runs, so no path can leave it claiming a service that is not there.
 */
internal class ServiceStateMachine(
    private val host: ServiceStateHost,
    resumeBackoffMillis: List<Long> = OnDemandCoordinator.DEFAULT_RESUME_BACKOFF_MILLIS,
) {
    val spool: UsageSpool get() = host.spool
    private val arbiter = RunIntentArbiter()
    private var intent = 0L
    private var outstanding = 0
    private var failure: ServiceFailure? = null
    private var sequence = 0L
    private val publications = MutableStateFlow<Observation?>(null)
    val changes = publications.asStateFlow()

    private val mutableRunState = MutableStateFlow(RunState.STOPPED)
    private val mutableTileState = MutableStateFlow(TileState.INACTIVE)
    private val transitionLock = Mutex()
    private val startPreparationLock = Mutex()
    private val sharedStateLock = Any()

    /** Guards taking a new intent against everything that decides which run answers it. */
    private val runLock = Any()
    private val runner get() = host.runner

    @Volatile
    var runtime: ServiceRuntime? = null
        private set

    private var synced: SharedState? = null

    @Volatile
    private var sharedState = SharedState()

    private var pendingConsent: VpnConsentRequest? = null

    @Volatile
    private var transition: RunState? = null

    private val onDemand = OnDemandCoordinator(host, resumeBackoffMillis)

    val runState = mutableRunState.asStateFlow()

    val tileState = mutableTileState.asStateFlow()

    val isRunRequested: Boolean
        get() = arbiter.isRunningRequested

    val isPaused: Boolean
        get() = synchronized(runLock) { isPausedNow }

    private val isPausedNow: Boolean
        get() = !isRunRequested && currentCommand() != null

    private val isWantedNow: Boolean
        get() = isRunRequested || isPausedNow

    private sealed interface Delivery {
        data object Offered : Delivery
        data object Preparing : Delivery
        class Submitted(val work: Job) : Delivery
    }

    private class Command(
        var channel: ServiceChannel?,
        val revision: Int?,
        val request: RunRequest,
        var open: OpenRun,
        var delivery: Delivery = Delivery.Preparing,
        val control: Int? = revision,
    )

    // Publish the job with its request under runLock, then start it outside the lock.
    private fun <T> Command.submit(block: suspend () -> T): Deferred<T> {
        outstanding++
        return host.scope.async(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                synchronized(runLock) {
                    outstanding--
                    publish()
                }
            }
        }.also { delivery = Delivery.Submitted(it) }
    }

    private var command: Command? = null

    fun attached(channel: ServiceChannel) = host.channel() === channel && !channel.detached

    fun changeAttachment(switch: () -> Unit): ServiceChannel? {
        val (prior, cleanup) = synchronized(runLock) {
            val old = host.channel()
            switch()
            old to old?.let { relinquish(it, null) }
        }
        cleanup?.start()
        return prior
    }

    fun revision(channel: ServiceChannel) = synchronized(runLock) {
        command?.takeIf { it.channel === channel }?.revision
    }

    /**
     * A bound service was lost, on any thread. Its run is stopped before this returns, so whatever
     * arrives next finds it so; only [release] waits for the transition in flight.
     */
    fun handleBindingLost(stillBound: () -> Boolean, release: () -> Unit) {
        val stopped = synchronized(runLock) {
            if (!stillBound()) return
            val lost = runtime
            runtime = null
            settleStopped(lost?.satisfiedBy)
        }
        host.scope.launch {
            transitionLock.withLock {
                if (stillBound()) transitioning(RunState.STOPPING) { release() }
                if (!synchronized(runLock) { isWantedNow }) {
                    onDemand.clearStandby()
                }
            }
            stopped?.let { notifyStopped(it) }
        }
    }

    fun handleStartAction() = systemAction(true)
    fun handleStopAction() = systemAction(false)
    fun handleToggleAction() = systemAction(null)

    fun handleBootCompleted() = systemAction(true, ::boot)

    private fun systemAction(running: Boolean?, open: OpenRun = ::ordinary): Deferred<Unit> {
        var wake: ServiceChannel? = null
        var native: Deferred<Unit>? = null
        lateinit var stopping: Deferred<Boolean>
        val request = change {
            val channel = host.channel()?.takeUnless { it.detached }
            val start = running ?: !isRunRequested
            val prior = currentCommand()
            if (start) {
                if (open == ::boot && (isRunRequested || prior != null)) return CompletableDeferred(Unit)
                if (isRunRequested && prior?.open != ::boot) return CompletableDeferred(Unit)
            } else if (!isRunRequested && prior == null) return CompletableDeferred(Unit)
            replace(start).also { request ->
                if (start) {
                    wake = channel
                    val cmd = Command(channel, channel?.let(::revision), request, open, Delivery.Offered,
                        command?.takeIf { it.channel === channel }?.control)
                    command = cmd
                    if (channel == null) native = cmd.submit { startFromPreferences(request, open) }
                } else stopping = prior.retirement(request)
            }
        }
        native?.let {
            it.start()
            return it
        }
        wake?.let { channel ->
            channel.wake { release(channel, request) }
            return CompletableDeferred(Unit)
        }
        return host.scope.async {
            host.showToast(sharedState.stopTip)
            if (stopping.await()) notifyStopped(request)
        }
    }

    fun release(channel: ServiceChannel, offer: RunRequest? = null) {
        synchronized(runLock) { relinquish(channel, offer) }?.start()
    }

    private fun relinquish(channel: ServiceChannel, offer: RunRequest?): Job? {
        val cmd = command?.takeIf { it.channel === channel } ?: return null
        if (offer == null) cmd.channel = null
        else if (cmd.request !== offer || cmd.delivery != Delivery.Offered) return null
        if (!isCurrent(cmd.request) || cmd.delivery is Delivery.Submitted) {
            publish()
            return null
        }
        if (!cmd.request.running && sharedState.excludeSSIDs.isNotEmpty()) {
            publish()
            return null
        }
        val request = cmd.request
        var stopped: RunRequest? = null
        val work = cmd.submit {
            val terminal = stopped
            if (terminal != null) {
                reconcileStopped()
                notifyStopped(terminal)
            } else if (!transitionLock.withLock { adopt(request, null) }) abandon(request)
        }
        if (liveRuntime() == null) stopped = settleStopped(request) else publish()
        return work
    }

    fun handleBroadcast(action: BroadcastAction, extra: (String) -> Long?) = when (action) {
        BroadcastAction.VPN_START_REQUESTED -> handleStartAction()
        BroadcastAction.VPN_REVOKED -> runIdOf(extra)?.let { handleRevoke(it) } ?: CompletableDeferred(Unit)
    }

    fun handleTunFault(run: RunId, reason: String) = handleRevoke(run, ServiceFailure.Tun(reason))

    private fun handleRevoke(run: RunId, fault: ServiceFailure.Tun? = null): Deferred<Unit> {
        val (stopped, binding) = synchronized(runLock) {
            // The system revokes and detaches the tunnel before broadcasting. A Core fault still has its run.
            val candidate = if (fault == null) runtime else liveRuntime()
            val revoked = candidate?.takeIf { it.run == run } ?: return CompletableDeferred(Unit)
            runtime = null
            settleStopped(revoked.satisfiedBy) to runner.bindingIdentity
        }
        return host.scope.async {
            transitionLock.withLock {
                if (runtime == null && binding != null && runner.bindingIdentity === binding) stopLocked()
                if (!synchronized(runLock) { isWantedNow }) {
                    onDemand.clearStandby()
                }
                publish()
            }
            if (stopped != null && isCurrent(stopped)) {
                if (fault == null) host.showToast(sharedState.stopTip)
                notifyStopped(stopped, fault)
            }
        }
    }

    private fun currentCommand() = command?.takeIf { isCurrent(it.request) }

    fun restore(channel: ServiceChannel, revision: Int, autoRun: Boolean): Deferred<Long?> {
        val (observer, work) = synchronized(runLock) {
            val active = currentCommand()
            val submitted = active?.delivery
            if (submitted !is Delivery.Submitted || submitted.work.isCompleted ||
                liveRuntime()?.satisfiedBy === active.request
            ) {
                return CompletableDeferred(value = claimRestore(channel, revision, autoRun))
            }
            val next = Command(channel, revision, active.request, active.open, submitted)
            command = next
            publish()
            next to submitted.work
        }
        return host.scope.async {
            work.join()
            synchronized(runLock) {
                if (currentCommand() !== observer || observer.channel !== channel || !attached(channel)) null
                else claimRestore(channel, revision, false)
            }
        }
    }

    private fun Command?.accepts(channel: ServiceChannel, expected: Int?) =
        this?.channel === channel && control == expected && delivery != Delivery.Offered

    fun requestStop(channel: ServiceChannel, expected: Int?): Deferred<Boolean> {
        lateinit var stopping: Deferred<Boolean>
        change {
            val prior = currentCommand()
            if (expected != null && !prior.accepts(channel, expected)) return CompletableDeferred(false)
            replace(false).also { stopping = prior.retirement(it) }
        }
        return stopping.also { it.start() }
    }

    private fun issue(channel: ServiceChannel, revision: Int, running: Boolean, open: OpenRun): RunRequest =
        replace(running).also { command = Command(channel, revision, it, open) }

    private fun claimRestore(channel: ServiceChannel, revision: Int, autoRun: Boolean): Long? {
        var time = 0L
        change {
            val live = liveRuntime()
            val active = currentCommand()
            if (!isRunRequested && active != null && active.channel == null) {
                time = 0L
                issue(channel, revision, false, active.open)
            } else {
                if (isRunRequested && live?.satisfiedBy !== arbiter.current() ||
                    !isRunRequested && (!autoRun || active != null)
                ) return null
                time = live?.startedAtMillis ?: 0L
                issue(channel, revision, true, ::ordinary)
            }
        }
        return time
    }

    fun claimStart(channel: ServiceChannel, revision: Int) {
        change { issue(channel, revision, true, ::ordinary) }
    }

    fun take(channel: ServiceChannel, revision: Int): Boolean = synchronized(runLock) {
        val offered = currentCommand()
        if (offered?.channel !== channel || offered.delivery != Delivery.Offered) return false
        command = Command(channel, revision, offered.request, offered.open)
        publish()
        true
    }

    fun pause(channel: ServiceChannel, revision: Int, expected: Int?) = reissue(channel, revision, expected, false)

    fun resume(channel: ServiceChannel, revision: Int, expected: Int?) = reissue(channel, revision, expected, true)

    fun handleOnDemandSuspend(ssid: String): Deferred<Boolean> {
        var stopping: Deferred<Boolean>? = null
        change {
            val prior = currentCommand()
            if (prior == null || prior.delivery == Delivery.Offered) {
                onDemand.clearStandby()
                return CompletableDeferred(false)
            }
            onDemand.noteStandbySsid(ssid, active = !isRunRequested)
            if (!isRunRequested) return CompletableDeferred(true)
            if (prior.delivery !is Delivery.Submitted) return CompletableDeferred(false)
            val request = replace(false)
            command = Command(prior.channel, prior.revision, request, prior.open, control = prior.control)
            stopping = prior.retirement(request)
            request
        }
        return (stopping ?: CompletableDeferred(false)).also { it.start() }
    }

    fun handleOnDemandResume(): Deferred<Unit> {
        lateinit var work: Deferred<Unit>
        change {
            val prior = currentCommand()
            if (prior == null || isRunRequested) return CompletableDeferred(Unit)
            val request = replace(true)
            val cmd = Command(prior.channel, prior.revision, request, prior.open, control = prior.control)
            command = cmd
            work = cmd.submit {
                onDemand.resumeFromStandby(
                    stillCurrent = { isCurrent(request) },
                    syncedWithOptions = { synchronized(sharedStateLock) { synced?.takeIf { it.vpnOptions != null } } },
                    restoreStored = ::restoreSharedState,
                    setupCore = { state -> setupCore(request, state) },
                    withPreparationLock = { block -> startPreparationLock.withLock { block() } },
                    runAttempt = { options ->
                        runStartAttempt(request, options, StartKind.START, keepStandbyOnFailure = true)
                    },
                    returnToStandby = { returnToStandby(request) },
                    abandon = { failure -> abandon(request, failure) },
                )
            }
            request
        }
        work.start()
        return work
    }

    private suspend fun returnToStandby(request: RunRequest) {
        val kept = synchronized(runLock) {
            if (!isCurrent(request)) return
            val prior = currentCommand() ?: return
            val paused = replace(false)
            command = Command(prior.channel, prior.revision, paused, prior.open, control = prior.control)
            publish()
            paused
        }
        reconcileStopped(unbound = false)
        if (isCurrent(kept)) host.log("Deferred standby resume; waiting for next trigger")
    }

    private fun reissue(channel: ServiceChannel, revision: Int, expected: Int?, running: Boolean): Boolean {
        var stopping: Deferred<Boolean>? = null
        change {
            val previous = currentCommand()
            if (!previous.accepts(channel, expected)) return false
            issue(channel, revision, running, requireNotNull(previous).open).also {
                if (!running) stopping = previous.retirement(it)
            }
        }
        stopping?.start()
        return true
    }

    fun restart(channel: ServiceChannel, revision: Int, expected: Int, run: RunId): Deferred<Boolean> {
        lateinit var work: Deferred<Boolean>
        change {
            val previous = currentCommand()
            val live = liveRuntime()
            val options = sharedState.vpnOptions
            if (!previous.accepts(channel, expected) || previous?.delivery !is Delivery.Submitted ||
                transition != null || live?.run != run || live.satisfiedBy !== previous.request || options == null
            ) return CompletableDeferred(false)
            val request = replace(true)
            val cmd = Command(channel, revision, request, ::ordinary, control = expected)
            command = cmd
            work = cmd.submit {
                start(request, options, StartKind.RESTART, ::ordinary)
                synchronized(runLock) { liveRuntime()?.satisfiedBy === request }
            }
            request
        }
        work.start()
        return work
    }

    fun finish(channel: ServiceChannel, revision: Int, deliver: Boolean): Deferred<Unit> {
        return synchronized(runLock) {
            val cmd = currentCommand()
            if (cmd?.channel !== channel || cmd.revision != revision ||
                cmd.delivery != Delivery.Preparing || !cmd.request.running
            ) {
                return CompletableDeferred(Unit)
            }
            val request = cmd.request
            val open = cmd.open
            val options = if (deliver) sharedState.vpnOptions else null
            cmd.submit {
                if (transitionLock.withLock { adopt(request, options) }) return@submit
                if (options == null) abandon(request)
                else start(request, options, StartKind.START, open)
            }
        }.also { it.start() }
    }

    private fun liveRuntime() = runtime?.takeIf { it.satisfiedBy != null && runner.holds(it.run) }

    fun applySharedState(state: SharedState) {
        synchronized(sharedStateLock) {
            synced = state
            sharedState = state
            onDemand.markCoreConfigured()
            publishSharedState()
        }
        syncOnDemandWatch()
    }

    // The preferences are saved a second after a sync, so a sync wins over them.
    private fun restoreSharedState(stored: SharedState): SharedState {
        val restored = synchronized(sharedStateLock) {
            sharedState = onDemand.mergeStoredState(synced, stored)
            publishSharedState()
            sharedState
        }
        syncOnDemandWatch()
        return restored
    }

    private fun adopt(request: RunRequest, options: VpnOptions?): Boolean = synchronized(runLock) {
        val live = liveRuntime() ?: return false
        if (!isCurrent(request) || options != null && ServiceMode.of(live.options) != ServiceMode.of(options)) return false
        runtime = live.copy(satisfiedBy = request)
        publish()
        true
    }

    private fun commit(candidate: ServiceRuntime): Boolean = synchronized(runLock) {
        (candidate.satisfiedBy === arbiter.current() && runner.holds(candidate.run)).also { accepted ->
            if (accepted) {
                runtime = candidate
                onDemand.markCoreConfigured()
                command?.open = ::ordinary
            }
        }
    }

    // The intent is claimed before the Core is set up, so a second action that lands meanwhile
    // toggles this start off instead of racing a second setup against it.
    private suspend fun startFromPreferences(request: RunRequest, open: OpenRun) {
        if (!isCurrent(request)) return abandon(request)
        val state = try {
            host.loadStoredState().let { stored -> stored.copy(shared = restoreSharedState(stored.shared)) }
        } catch (error: Exception) {
            host.log("Unable to restore service state: $error")
            return abandon(request)
        }
        val options = state.shared.vpnOptions
        if (options == null) {
            host.showToast(MISSING_CONFIG_MESSAGE)
            abandon(request)
            return
        }
        start(request, options, StartKind.START, open, state)
    }

    private suspend fun boot(
        request: RunRequest, options: VpnOptions, kind: StartKind, state: StoredState?,
    ) {
        if (options.enable && !host.isVpnPermissionGranted()) return abandon(request)
        if (state != null && !setupCore(request, state)) return abandon(request)
        runStart(request, options, kind)
    }

    private suspend fun ordinary(
        request: RunRequest, options: VpnOptions, kind: StartKind, state: StoredState?,
    ) {
        if (state != null && !setupCore(request, state)) return abandon(request)
        if (!isCurrent(request)) return abandon(request)
        val app = host.app()
        if (app != null && !app.requestStartPermissions { isCurrent(request) }) return abandon(request)
        startPreparationLock.withLock {
            if (!isCurrent(request)) return@withLock abandon(request)
            if (!prepareVpn(request, ServiceMode.of(options))) {
                if (host.app() == null && isCurrent(request)) host.showToast(VPN_PERMISSION_MESSAGE)
                return@withLock abandon(request, ServiceFailure.VpnPermission)
            }
            runStart(request, options, kind)
        }
    }

    private fun publishSharedState() {
        host.updateNotificationParams(notificationParams(sharedState))
        host.updateMitm(sharedState.mitm)
    }

    private suspend fun setupCore(request: RunRequest, state: StoredState): Boolean =
        onDemand.setupCore(state) { transitionLock.withLock { isCurrent(request) } }

    private suspend fun start(
        request: RunRequest,
        options: VpnOptions,
        kind: StartKind,
        open: OpenRun,
        state: StoredState? = null,
    ) = try {
        open(request, options, kind, state)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        host.log("Unable to process service start request: $error")
        abandon(request, ServiceFailure.Start)
    }

    private suspend fun abandon(request: RunRequest, failure: ServiceFailure? = null) {
        val stopped = settleStopped(request)
        reconcileStopped()
        if (stopped == null) return
        if (failure == ServiceFailure.Start && host.channel() == null) host.showToast(START_FAILED_MESSAGE)
        notifyStopped(stopped, failure)
    }

    private suspend fun runStart(request: RunRequest, options: VpnOptions, kind: StartKind) {
        if (!runStartAttempt(request, options, kind)) abandon(request, ServiceFailure.Start)
    }

    private suspend fun runStartAttempt(
        request: RunRequest, options: VpnOptions, kind: StartKind, keepStandbyOnFailure: Boolean = false,
    ): Boolean = transitionLock.withLock {
        val started = isCurrent(request) && transitioning(RunState.STARTING) {
            if (runner.bindingIdentity != null && !runner.isInStandby &&
                (kind == StartKind.RESTART || runtime?.satisfiedBy == null)
            ) {
                stopService()
            }
            startRun(request, options, keepStandbyOnFailure) && isCurrent(request)
        }
        if (started) {
            onDemand.clearStandby()
        }
        started
    }

    private suspend fun startRun(
        request: RunRequest, options: VpnOptions, keepStandbyOnFailure: Boolean = false,
    ): Boolean {
        if (!isCurrent(request)) return false
        val startedAt = System.currentTimeMillis()
        val started = runner.start(
            options,
            admitted = { isCurrent(request) },
            commit = { run -> commit(ServiceRuntime(run, options, startedAt, request)) },
            keepStandbyOnFailure = keepStandbyOnFailure,
        )
        if (!started) dropRuntime()
        return started
    }

    private fun dropRuntime() = synchronized(runLock) {
        runtime = null
        publish()
    }

    // Always-on can start the service before the engine takes its offer or binds.
    private fun Command?.retirement(stop: RunRequest): Deferred<Boolean> {
        if (this != null && request.running && delivery !is Delivery.Submitted &&
            runtime == null && runner.bindingIdentity == null
        ) {
            return submit {
                reconcileStopped()
                isCurrent(stop)
            }
        }
        return host.scope.async(start = CoroutineStart.LAZY) {
            reconcileStopped(unbound = false)
            isCurrent(stop)
        }
    }

    private suspend fun reconcileStopped(unbound: Boolean = true) = transitionLock.withLock {
        if (runtime?.satisfiedBy != null) return@withLock
        val standbyMode = synchronized(runLock) {
            onDemand.standbyMode(isPausedNow, runtime, sharedState)
        }
        if (standbyMode != null) {
            onDemand.showStandby()
            runner.enterStandby(standbyMode)
            dropRuntime()
            if (synchronized(runLock) { isWantedNow }) return@withLock
        }
        if (runtime != null || runner.bindingIdentity != null) {
            stopLocked()
        } else if (unbound && synchronized(runLock) { currentCommand()?.delivery !is Delivery.Submitted }) {
            stopService()
        }
        if (!synchronized(runLock) { isWantedNow }) onDemand.clearStandby()
    }

    private suspend fun stopLocked() = transitioning(RunState.STOPPING) { stopService() }

    private suspend fun stopService() {
        try {
            runner.retire()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            host.log("Unable to stop service: $error")
        }
        dropRuntime()
    }

    private inline fun <T> transitioning(state: RunState, block: () -> T): T {
        synchronized(runLock) {
            transition = state
            publish()
        }
        try {
            return block()
        } finally {
            synchronized(runLock) {
                transition = null
                publish()
            }
        }
    }

    data class Observation(
        val seq: Long,
        val intent: Long,
        val wanted: Boolean,
        val paused: Boolean,
        val settled: Boolean,
        val run: RunId?,
        val actual: RunObservation?,
        val owner: Int?,
        val failure: String?,
        val failedOperation: Int?,
        val failedControl: Int?,
        val failureMessage: String?,
    )

    fun refresh() = synchronized(runLock) { publish() }

    fun fresh(value: Observation): Boolean = synchronized(runLock) {
        if (value !== publications.value) return false
        if (value.run != liveRuntime()?.run) {
            publish()
            return false
        }
        true
    }

    fun stopReport(channel: ServiceChannel, current: () -> Boolean): Pair<Int, Int>? =
        synchronized(runLock) {
            val cmd = command ?: return null
            if (!current() || !attached(channel) || cmd.channel !== channel) return null
            (cmd.revision ?: return null) to (cmd.control ?: return null)
        }

    private fun publish() = synchronized(runLock) {
        val current = arbiter.current()
        val live = liveRuntime()
        val state = transition ?: when {
            live?.satisfiedBy === current -> RunState.STARTED
            current.running -> RunState.STARTING
            runtime == null -> RunState.STOPPED
            else -> RunState.STOPPING
        }
        val active = currentCommand()
        val paused = !current.running && active != null
        val owner = active?.takeIf { it.delivery != Delivery.Offered && it.channel != null }?.control
        val idle = state == RunState.STOPPED && runtime == null && transition == null &&
            (runner.bindingIdentity == null || runner.isInStandby && paused) && outstanding == 0
        val problem = failure?.takeIf { command?.channel != null }
        publications.value = Observation(
            ++sequence, intent, current.running || paused, paused,
            state == RunState.STARTED || idle, live?.run, live?.observation, owner,
            problem?.code, problem?.let { command?.revision }, problem?.let { command?.control },
            (problem as? ServiceFailure.Tun)?.message,
        )
        mutableRunState.value = state
        mutableTileState.value = tileStateOf(transition, runtime, current.running)
        syncOnDemandWatch()
    }

    private fun syncOnDemandWatch() {
        val wanted = synchronized(runLock) { isWantedNow }
        onDemand.syncWatch(wanted, sharedState.excludeSSIDs)
    }

    private suspend fun prepareVpn(request: RunRequest, mode: ServiceMode): Boolean {
        if (mode == ServiceMode.PROXY) return true
        val app = host.app() ?: return host.isVpnPermissionGranted()
        return app.awaitVpnConsent { consent ->
            synchronized(runLock) {
                isCurrent(request).also { if (it) pendingConsent = consent }
            }
        }
    }

    private fun replace(running: Boolean): RunRequest {
        if (!running) {
            runtime = runtime?.copy(satisfiedBy = null)
            command?.open = ::ordinary
        }
        failure = null
        intent++
        return arbiter.request(running)
    }

    private inline fun change(take: () -> RunRequest): RunRequest {
        val (request, withdrawn) = synchronized(runLock) {
            val request = take()
            val withdrawn = pendingConsent?.takeIf { it.withdraw() }
            pendingConsent = null
            publish()
            request to withdrawn
        }
        withdrawn?.refuse()
        return request
    }

    private fun settleStopped(request: RunRequest?): RunRequest? = synchronized(runLock) {
        val stopped = if (request != null && isCurrent(request)) replace(false) else null
        publish()
        stopped
    }

    private fun notifyStopped(stopped: RunRequest, failure: ServiceFailure? = null) {
        val unpublished = synchronized(runLock) {
            if (failure == null || !isCurrent(stopped)) return@synchronized null
            this.failure = failure
            publish()
            failure.takeIf { publications.value?.failure == null }
        }
        if (unpublished is ServiceFailure.Tun) host.showToast(unpublished.message)
        host.notifyStopped { isCurrent(stopped) }
    }

    private fun isCurrent(request: RunRequest): Boolean = arbiter.isCurrent(request)

    internal companion object {
        /** The `core.init` params of the Core protocol; the key spelling is its contract. */
        fun initParams(homeDirPath: String, sdkInt: Int): String = initParamsJson(homeDirPath, sdkInt)

        fun notificationParams(state: SharedState): NotificationParams = notificationParamsOf(state)
    }
}
