package tide.jam

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.TimeSource

/** [now] never jumps but may stand still while the phone sleeps; [wall] keeps counting then. */
internal interface JamClock {
    fun now(): Long
    fun wall(): Long
}

internal class SystemJamClock : JamClock {
    private val start = TimeSource.Monotonic.markNow()
    override fun now() = start.elapsedNow().inWholeMilliseconds
    override fun wall() = Clock.System.now().toEpochMilliseconds()
}

internal sealed interface JamEvent {
    /** The free relay is being woken. */
    data object Waking : JamEvent
    class Hosting(val code: InviteCode?, val members: List<Int>, val open: Boolean, val requests: List<SongRequest>, val skip: Skip?) : JamEvent
    class Seen(val view: View, val rttMs: Long, val receivedAt: Long, val listener: Int?) : JamEvent
    class Problem(val message: String, val terminal: Boolean = false, val lostConnection: Boolean = false) : JamEvent
    class Notice(val message: String) : JamEvent
}

internal sealed interface Admin {
    data class Open(val open: Boolean) : Admin
    data object ReplaceInvite : Admin
    data class Remove(val member: Int) : Admin
    data class Acknowledge(val id: Long) : Admin
}

/** Pause between ordinary updates. */
internal const val CYCLE_MS = 1_000L
/** Quiet time after any publish. The relay refuses two within 100 ms. */
private const val PUBLISH_GAP_MS = 250L
/** Early publishes start at most this often, however fast the host acts. */
private const val URGENT_GAP_MS = 500L
/** A position this far from where playback should be is a seek, not drift. */
private const val SEEK_MS = 700L
/** The relay forgets a silent guest after 30 s and a silent room after 120 s. Retrying longer cannot help. */
private const val GUEST_PATIENCE_MS = 30_000L
private const val HOST_PATIENCE_MS = 110_000L
private const val WAKE_LIMIT_MS = 90_000L
/** A loop turn this late means the phone was asleep or the app suspended. */
internal const val SLEPT_MS = 10_000L

/** Ends the worker with words for the listener. */
private class Over(message: String) : Exception(message)
private fun over(message: String): Nothing = throw Over(message)

/**
 * One Jam's networking, the phone's version of desktop's jam_session.rs. It owns the room's
 * capabilities and knows nothing about the player. All calls and [run] share one thread.
 */
internal class JamSession(
    private val connect: (Endpoint) -> Relay,
    private val clock: JamClock,
    private val loopback: Boolean = false,
    private val emit: (JamEvent) -> Unit,
) {
    private class Frame(val timeline: Timeline, val sampled: Long, val urgent: Boolean)

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var dirty = false
    private var frame: Frame? = null
    private var seen: Timeline? = null
    private var seenAt = 0L
    private val admin = ArrayDeque<Admin>()
    private val songs = ArrayDeque<String>()
    private var skip: Skip? = null

    private fun poke() {
        dirty = true
        wake.trySend(Unit)
    }

    /** Back from the background: try the relay now instead of at the next turn. */
    fun hurry() = poke()

    fun publish(timeline: Timeline) {
        val now = clock.now()
        val acted = acted(timeline, now)
        seen = timeline
        seenAt = now
        frame = Frame(timeline, now, acted || frame?.urgent == true)
        if (acted) wake.trySend(Unit)
    }

    /** Tells a host's action from music simply playing on. */
    private fun acted(next: Timeline, now: Long): Boolean {
        val last = seen ?: return false
        val expected = last.positionMs + if (last.paused || last.loading) 0 else now - seenAt
        return last.playId != next.playId || last.paused != next.paused || last.loading != next.loading || last.index != next.index ||
            abs(expected - next.positionMs) > SEEK_MS || (last.queue !== next.queue && last.queue != next.queue)
    }

    fun admin(command: Admin): Boolean {
        if (command in admin) return true
        if (admin.size >= 40) return false
        admin += command
        poke()
        return true
    }

    fun enqueue(video: String): Boolean {
        if (songs.size >= 5) return false
        songs += video
        poke()
        return true
    }

    fun requestSkip(request: Skip): Boolean {
        if (skip != null) return false
        skip = request
        poke()
        return true
    }

    private suspend fun rest() = (clock.now() + CYCLE_MS).let { rest(it, it) }

    /** Until [until] or a command. An urgent frame ends it too, but not before [urgentFrom]. */
    private suspend fun rest(until: Long, urgentFrom: Long) {
        while (!dirty) {
            val end = if (frame?.urgent == true) minOf(until, urgentFrom) else until
            val left = end - clock.now()
            if (left <= 0) return
            withTimeoutOrNull(left) { wake.receive() }
        }
        dirty = false
    }

    /** Rides out lost connections for as long as the relay keeps our place. */
    private inner class Patience(val limit: Long) {
        var good = clock.now()
        var failing = false
        private var turnAt = clock.now()
        private var turnWall = clock.wall()

        /** The phone slept since the relay last answered, so lost time was nobody's fault. */
        var slept = false

        /** Call once per turn. */
        fun turn() {
            if (clock.now() - turnAt > SLEPT_MS || clock.wall() - turnWall > SLEPT_MS) {
                slept = true
                good = clock.now()
            }
            turnAt = clock.now()
            turnWall = clock.wall()
        }

        fun succeeded() {
            good = clock.now()
            failing = false
            slept = false
        }

        /** How long to wait before the next attempt, or null to give up. */
        fun failed(failure: Failure, took: Long): Long? {
            turn()
            if (clock.now() - good >= limit) return null
            // One refused or reset connection needs no pause. A busy or silent relay does.
            val first = !failing
            failing = true
            return if (first && failure == Failure.Transport && took < CYCLE_MS) 0 else CYCLE_MS
        }
    }

    suspend fun host(address: String, operator: String?, first: Timeline) = ending {
        val endpoint = try { Endpoint.parse(address, loopback) } catch (_: BadJam) { over("Enter a trusted HTTPS Jam server") }
        val key = operator?.let { try { Secret.parse(it.trim()) } catch (_: BadJam) { over("That server key is not valid") } }
        val relay = connect(endpoint)
        wakeRelay(relay)
        val created = lasting({ relay.create(key) }) {
            when {
                it == Failure.Limited -> "Free shared server full or rate-limited. Retry later, or use your own server under Advanced setup."
                key != null -> "Cannot create Jam; check the relay and server key"
                else -> "Cannot create Jam; the server may be busy or its free allowance exhausted"
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            Hosting(relay, created, first).run()
        } finally {
            quietly { relay.close(created.room, created.host) }
        }
    }

    suspend fun guest(code: String) = ending {
        val short = code.trim().uppercase()
        if (isShortCode(short)) {
            val relay = connect(Endpoint.parse(SHARED_RELAY))
            follow(relay, {
                if (it == Failure.Limited) "Too many join attempts. Wait a minute and try again."
                else "Cannot join Jam. Check the code and ask the host if the room is open."
            }) { relay.joinCode(short) }
        } else {
            val invite = Invite.fromCode(code, loopback)
            val relay = connect(Endpoint.parse(invite.endpoint, loopback))
            follow(relay, { "Cannot join Jam; the invite may be expired or the room full" }) { relay.join(invite) }
        }
    }

    private suspend fun ending(work: suspend () -> Unit) {
        try {
            work()
        } catch (end: Over) {
            emit(JamEvent.Problem(end.message!!, terminal = true))
        } catch (end: BadJam) {
            emit(JamEvent.Problem(end.message!!, terminal = true))
        }
    }

    /** Something on the relay may exist after this, so leaving must wait for its answer. */
    private suspend fun <T> lasting(call: suspend () -> T, explain: (Failure) -> String): T = withContext(NonCancellable) {
        try { call() } catch (error: RelayError) { over(explain(error.failure)) }
    }

    private suspend fun quietly(call: suspend () -> Unit) = withContext(NonCancellable) {
        try { call() } catch (_: RelayError) { }
    }

    private suspend fun wakeRelay(relay: Relay) {
        if (!relay.endpoint.sleeps) return
        val began = clock.now()
        emit(JamEvent.Waking)
        while (clock.now() - began < WAKE_LIMIT_MS) {
            try { return relay.ready() } catch (_: RelayError) { }
            rest()
        }
        over("Jam server did not start in time; retry shortly")
    }

    // Host

    private inner class Hosting(val relay: Relay, val made: Created, var timeline: Timeline) {
        var invite = Invite(relay.endpoint.url, made.room, made.invite)
        var code: InviteCode? = null
        var sampled = clock.now()
        var revision = 0L
        /** Earliest time for the next publish of any kind, for the next early one, and for a retry. */
        var clear = sampled
        var urgentFrom = sampled
        var retry = sampled
        val patience = Patience(HOST_PATIENCE_MS)

        suspend fun run() {
            code = show()
            var readAt = clock.now()
            var pending: Pair<Admin, Int>? = null
            while (true) {
                patience.turn()
                // Room controls wait until the relay answers again, or a dead line would use up their attempts.
                if (pending == null) pending = admin.removeFirstOrNull()?.let { it to 0 }
                if (pending != null && !patience.failing) {
                    val (command, attempt) = pending
                    pending = if (carryOut(command) || attempt >= 2) null else command to attempt + 1
                    readAt = clock.now()
                }
                // Right after an early publish the relay is current and would refuse another.
                val settled = !patience.failing && clock.now() < clear
                if (!settled && !send()) {
                    rest(retry, maxOf(clear, urgentFrom))
                    continue
                }
                if (clock.now() >= readAt) readRoom()?.let {
                    emit(it)
                    readAt = clock.now() + CYCLE_MS
                }
                rest(if (patience.failing) retry else readAt, maxOf(clear, urgentFrom))
            }
        }

        private suspend fun show(): InviteCode = if (relay.endpoint.url == SHARED_RELAY) {
            try { InviteCode(relay.roomCode(made.room, made.host)) } catch (_: RelayError) { invite.toCode(loopback) }
        } else invite.toCode(loopback)

        private suspend fun carryOut(command: Admin): Boolean = try {
            when (command) {
                is Admin.Open -> relay.setOpen(made.room, made.host, command.open)
                is Admin.Acknowledge -> relay.acknowledge(made.room, made.host, command.id)
                is Admin.Remove -> replaced(relay.remove(made.room, made.host, command.member))
                Admin.ReplaceInvite -> replaced(relay.rotateInvite(made.room, made.host))
            }
            true
        } catch (_: RelayError) {
            // Never show a code that may already be revoked.
            if (command is Admin.Remove || command is Admin.ReplaceInvite) code = null
            emit(JamEvent.Problem("Could not update room controls; retrying is bounded"))
            false
        }

        private suspend fun replaced(token: Secret) {
            invite = Invite(invite.endpoint, invite.room, token)
            code = show()
        }

        /** One worker sends every update with a rising revision, so guests never move back. */
        private suspend fun send(): Boolean {
            val latest = frame
            frame = null
            if (latest != null) {
                timeline = latest.timeline
                sampled = latest.sampled
            }
            val began = clock.now()
            val age = began - sampled
            val outgoing = timeline.copy(revision = ++revision).let {
                when {
                    // The player stopped answering; say so rather than guess.
                    age >= 2_000 -> it.copy(loading = true, paused = true)
                    it.paused || it.loading -> it
                    else -> it.copy(positionMs = (it.positionMs + age).coerceAtMost(MAX_POSITION_MS))
                }
            }
            val failure = try { relay.publish(made.room, made.host, outgoing); null } catch (error: RelayError) { error.failure }
            val now = clock.now()
            clear = now + PUBLISH_GAP_MS
            if (latest?.urgent == true) urgentFrom = began + URGENT_GAP_MS
            when (failure) {
                null -> {
                    patience.succeeded()
                    return true
                }
                Failure.Unavailable, Failure.Invalid -> over("Jam room closed or expired")
                else -> {
                    retry = now + (patience.failed(failure, now - began) ?: over("Jam relay unavailable after bounded retries"))
                    emit(JamEvent.Problem("Jam connection interrupted; retrying", lostConnection = true))
                    return false
                }
            }
        }

        /** Between the slower room reads, so a skip never queues behind all of them. */
        private suspend fun sendUrgent(): Boolean =
            if (frame?.urgent == true && clock.now() >= maxOf(clear, urgentFrom)) send() else true

        /** Guests, their skip and their songs. Null when an early publish failed. */
        private suspend fun readRoom(): JamEvent? {
            val view = try { relay.hostView(made.room, made.host) } catch (_: RelayError) {
                return JamEvent.Problem("Jam hosted; guest count temporarily unavailable")
            }
            if (!sendUrgent()) return null
            // Older relays have neither of these, which must not interrupt playback.
            val skip = try { relay.skipRequest(made.room, made.host) } catch (_: RelayError) { null }
            if (!sendUrgent()) return null
            val requests = try { relay.requests(made.room, made.host) } catch (_: RelayError) { emptyList() }
            return JamEvent.Hosting(code, view.members, view.open, requests, skip)
        }
    }

    // Guest

    private suspend fun follow(relay: Relay, explain: (Failure) -> String, join: suspend () -> Joined) {
        wakeRelay(relay)
        var place = lasting(join, explain)
        try {
            currentCoroutineContext().ensureActive()
            var listener = number(relay, place)
            val patience = Patience(GUEST_PATIENCE_MS)
            while (true) {
                patience.turn()
                skip?.let {
                    skip = null
                    emit(JamEvent.Notice(answer("Skip requested for everyone", "Jam request limit reached. Wait before requesting another skip.", "Skip was not confirmed. The song may have changed, or the relay needs an update.") {
                        relay.requestSkip(place.room, place.member, it)
                    }))
                }
                songs.removeFirstOrNull()?.let {
                    emit(JamEvent.Notice(answer("Song sent to the shared queue", "Queue request limit reached. Wait before adding another song.", "Song addition was not confirmed. Check the queue before retrying; the host may need a newer build or the room may be busy.") {
                        relay.enqueue(place.room, place.member, it)
                    }))
                }
                val began = clock.now()
                try {
                    val view = relay.poll(place.room, place.member)
                    patience.succeeded()
                    emit(JamEvent.Seen(view, clock.now() - began, clock.now(), listener))
                } catch (error: RelayError) {
                    patience.turn()
                    if (error.failure == Failure.Unavailable && patience.slept) {
                        // The relay forgot a phone that slept. A removed guest cannot return: removal replaces the invite.
                        patience.slept = false
                        place = lasting(join) { "Jam closed while this phone was asleep" }
                        currentCoroutineContext().ensureActive()
                        listener = number(relay, place)
                        continue
                    }
                    if (error.failure == Failure.Unavailable || error.failure == Failure.Invalid) over("Jam closed, expired or returned invalid state")
                    val pause = patience.failed(error.failure, clock.now() - began) ?: over("Jam disconnected after bounded retries")
                    emit(JamEvent.Problem("Jam connection interrupted; playback will pause", lostConnection = true))
                    if (pause == 0L) continue
                }
                rest()
            }
        } finally {
            quietly { relay.leave(place.room, place.member) }
        }
    }

    private suspend fun number(relay: Relay, place: Joined): Int? = try { relay.listenerId(place.room, place.member) } catch (_: RelayError) { null }

    /** Sent once: repeating after a lost reply could add the song, or skip, twice. */
    private suspend fun answer(done: String, limited: String, unsure: String, call: suspend () -> Unit): String = try {
        call()
        done
    } catch (error: RelayError) {
        if (error.failure == Failure.Limited) limited else unsure
    }
}
