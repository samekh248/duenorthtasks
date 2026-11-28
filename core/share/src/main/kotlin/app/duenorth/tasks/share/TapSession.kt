package app.duenorth.tasks.share

import java.io.IOException
import kotlinx.coroutines.delay

/** Carries one message to the card phone and returns its reply. Throws [IOException] when the tap breaks. */
fun interface ReaderLink {
    suspend fun exchange(request: ByteArray): ByteArray
}

/** The screen on the reader phone. */
interface ReaderHost {
    /** The other phone answered. [tiles] is null when the two phones verified each other before. */
    fun peerFound(name: String, tiles: List<TileFace>?)

    /** This person's answer so far: null while deciding, then "they match" (true) or "they don't" (false). */
    fun myAnswer(): Boolean?

    /** The other person accepted; still waiting on [myAnswer]. */
    fun theyAnswered(answer: Answer) {}
}

sealed interface TapResult {
    data class Shared(val peerName: String, val mode: Answer) : TapResult

    data class Synced(val peerName: String, val lists: List<ListResult>) : TapResult

    data class Refused(val peerName: String, val reason: Refusal) : TapResult

    /** Someone said the tiles don't match, or "not now". */
    data class Declined(val byMe: Boolean) : TapResult

    /** The phones moved apart before the end. Nothing was applied on this phone. */
    data object Lost : TapResult

    /** Ran out of time waiting for both people. */
    data object TimedOut : TapResult

    /** Something was wrong with the other phone's messages (a forged or foreign phone). */
    data class Failed(val reason: String) : TapResult
}

/** Names travel in the handshake; longer ones are cut. */
const val MAX_NAME = 40

private fun commitment(dhPublic: ByteArray, signPublic: ByteArray, nonce: ByteArray) =
    Crypto.sha256("due-north commit v1".toByteArray(), dhPublic, signPublic, nonce)

/**
 * The phone that started the tap (the NFC reader). [run] takes it from the first message to the
 * end, asking [host] when it needs the person (FR-802 to FR-806).
 */
class ReaderSession(
    private val store: ShareStore,
    private val me: Identity,
    private val myName: String,
    private val host: ReaderHost,
    private val now: () -> Long = System::currentTimeMillis,
    private val pollMs: Long = 150,
    private val waitMs: Long = 60_000,
    /** NFC, QR or Wi-Fi (spec 013): what the handshake binds and who may answer. */
    private val mode: LinkMode = LinkMode.TAP
) {
    private val engine = ShareEngine(store, me, now)

    suspend fun share(link: ReaderLink, listId: String): TapResult = run(link, IntentKind.SHARE, listId)

    suspend fun sync(link: ReaderLink): TapResult = run(link, IntentKind.SYNC, null)

    private suspend fun run(link: ReaderLink, kind: IntentKind, listId: String?): TapResult = try {
        session(link, kind, listId)
    } catch (e: IOException) {
        TapResult.Lost
    } catch (e: SecurityException) {
        TapResult.Failed(e.message ?: "bad message")
    }

    private suspend fun session(link: ReaderLink, kind: IntentKind, listId: String?): TapResult {
        require(kind == IntentKind.SYNC || mode.allowsShare) { "lists are shared by tap or code, not over Wi-Fi" }
        val noise = NoiseXX(true, me, mode.prologue)
        val nonce = Crypto.randomBytes(32)
        val m2 = link.exchange(
            noise.writeMessage(Wire.encode(Hello1(b64(commitment(me.dhPublic, me.signPublic, nonce)))))
        )
        val h2 = Wire.decode(noise.readMessage(m2)) as? Hello2 ?: throw SecurityException("expected hello")
        val remoteDh = noise.remoteStatic!!
        val peerSign = unb64(h2.sign)
        if (!Identity.verifyBinding(peerSign, remoteDh, unb64(h2.bind))) throw SecurityException("identity not bound")
        val peerId = peerSign.hex()
        val known = store.peer(peerId)?.takeIf { it.dhPublic == remoteDh.hex() }
        // Wi-Fi (FR-1305): a phone that wasn't paired hears nothing more, not even this phone's name.
        if (mode.knownPeersOnly && known == null) return TapResult.Refused("", Refusal.NOT_LINKED)
        val peerName = h2.name.take(MAX_NAME).ifBlank { known?.name.orEmpty() }

        val preview = listId?.let { id ->
            val rows = store.read(id) ?: throw IllegalArgumentException("no list $id")
            val group = engine.group(id)
            if (group == null) {
                val names = engine.roster(id).let { r ->
                    r.members.mapNotNull { r.name(it) }
                }.ifEmpty { listOf(myName) }
                InvitePreview(id, rows.title, rows.tasks.size, names)
            } else {
                // A group goes whole (spec 013): every list in it, and everyone in any of them.
                val ids = engine.listsInGroupOf(id)
                val members = engine.groups().firstOrNull { it.tag.id == group.id }?.members?.values?.toList()
                InvitePreview(
                    id,
                    group.name,
                    ids.sumOf { store.read(it)?.tasks?.size ?: 0 },
                    members.orEmpty().ifEmpty { listOf(myName) },
                    group = group.name,
                    lists = ids.mapNotNull { store.read(it)?.title }
                )
            }
        }
        val m3 = noise.writeMessage(
            Wire.encode(
                Hello3(b64(me.signPublic), b64(me.binding()), myName, b64(nonce), known != null, Intent(kind, preview))
            )
        )
        val reply = link.exchange(m3)
        val (send, recv) = noise.split()
        suspend fun ask(msg: TapMsg): TapMsg = Wire.decode(recv.decrypt(link.exchange(send.encrypt(Wire.encode(msg)))))

        val ready = Wire.decode(recv.decrypt(reply)) as? Ready ?: throw SecurityException("expected ready")
        ready.refuse?.let { return TapResult.Refused(peerName, it) }
        val mutual = known != null && ready.knowsYou

        return when (kind) {
            IntentKind.SHARE -> share(
                listId!!,
                peerId,
                peerName,
                remoteDh,
                mutual,
                SafetyTiles.of(noise.handshakeHash),
                ::ask
            )
            IntentKind.SYNC -> {
                if (!mutual) return TapResult.Refused(peerName, Refusal.NOT_LINKED)
                sync(peerId, peerName, ::ask)
            }
        }
    }

    private suspend fun share(
        listId: String,
        peerId: String,
        peerName: String,
        remoteDh: ByteArray,
        mutual: Boolean,
        tiles: List<TileFace>,
        ask: suspend (TapMsg) -> TapMsg
    ): TapResult {
        host.peerFound(peerName, if (mutual) null else tiles)
        val deadline = now() + waitMs
        var theirs: Answer?
        var name = peerName
        while (true) {
            val mine = host.myAnswer()
            val status = ask(Poll(mine)) as? Status ?: throw SecurityException("expected status")
            theirs = status.answer
            status.name?.takeIf { it.isNotBlank() }?.let { name = it.take(MAX_NAME) }
            if (mine == false) return TapResult.Declined(byMe = true)
            if (theirs == Answer.NO) return TapResult.Declined(byMe = false)
            if (theirs != null) host.theyAnswered(theirs)
            if (mine == true && theirs != null) break
            if (now() > deadline) return TapResult.TimedOut
            delay(pollMs)
        }

        val give: Give
        val entries = mutableListOf<RosterEntry>()
        val ids = engine.listsInGroupOf(listId)
        if (theirs == Answer.SYNC) {
            val bundles = store.transaction {
                ids.associateWith { id ->
                    engine.start(id, myName)
                    engine.capture(id)
                    val roster = engine.roster(id)
                    check(peerId in roster.members || roster.members.size < Roster.MAX_MEMBERS) { "the list is full" }
                    val entry =
                        RosterEntry(id, peerId, peerName, RosterKind.ADD, me.id, engine.nextClock(id)).signedBy(me)
                    entries += entry
                    val all = engine.everything(id)
                    all.copy(roster = all.roster + entry)
                }
            }
            give = Give(Answer.SYNC, listId, bundle = bundles[listId], more = bundles - listId)
        } else {
            give = Give(
                Answer.COPY,
                listId,
                copy = store.read(listId),
                moreCopies = ids.filter { it != listId }.mapNotNull(store::read)
            )
        }
        val done = ask(give) as? Done ?: throw SecurityException("expected done")
        if (!done.ok) return TapResult.Failed("the other phone couldn't add the list")
        store.transaction {
            entries.forEach(store::addRoster)
            val old = store.peer(peerId)
            store.savePeer(
                Peer(peerId, remoteDh.hex(), name, verifiedAt = old?.verifiedAt ?: now(), lastTapAt = now())
            )
        }
        return TapResult.Shared(name, theirs!!)
    }

    private suspend fun sync(peerId: String, peerName: String, ask: suspend (TapMsg) -> TapMsg): TapResult {
        val lists = store.transaction {
            engine.listsWith(peerId).onEach { engine.capture(it) }
        }
        val summaries = store.transaction { lists.associateWith { engine.summary(it) } }
        val resp = ask(SyncRequest(summaries)) as? SyncResponse ?: throw SecurityException("expected sync reply")
        // A list the other phone didn't mention is new to it (put in a shared group since): all of it.
        val push = store.transaction {
            lists.associateWith { id -> resp.summaries[id]?.let { engine.missing(id, it) } ?: engine.everything(id) }
        }
        ask(SyncPush(push.filterValues { !it.isEmpty })) as? SyncDone ?: throw SecurityException("expected sync done")
        val results = store.transaction {
            val out = lists.map { id ->
                val b = resp.bundles[id]
                val r = if (b == null ||
                    b.isEmpty
                ) {
                    ListResult(id, store.read(id)?.title.orEmpty())
                } else {
                    engine.receive(id, b)
                }
                r.copy(sent = push[id]?.records?.size ?: 0)
            }
            val adopted = resp.bundles.filterKeys { it !in lists }.mapNotNull { (id, b) -> engine.adopt(id, b, peerId) }
            store.peer(peerId)?.let { store.savePeer(it.copy(name = peerName, lastTapAt = now())) }
            out + adopted
        }
        return TapResult.Synced(peerName, results)
    }
}

/** The screen on the card phone (the one that was tapped). */
interface CardHost {
    /** Someone wants to share a list. [tiles] is null when the phones verified each other before. */
    fun invite(fromName: String, preview: InvitePreview, tiles: List<TileFace>?)

    /** This person's answer so far. */
    fun answer(): Answer?

    /** The sharer's own answer so far (null while deciding). */
    fun sharerAnswered(yes: Boolean?) {}

    fun finished(outcome: CardOutcome)
}

sealed interface CardOutcome {
    data class Added(val fromName: String, val listId: String, val title: String, val mode: Answer) : CardOutcome

    data class Synced(val fromName: String, val lists: List<ListResult>) : CardOutcome

    data class Refused(val fromName: String, val reason: Refusal) : CardOutcome

    data object Cancelled : CardOutcome
}

/**
 * The tapped phone's side (Host Card Emulation). The NFC service makes one per tap and feeds it
 * each whole message through [handle]; every reply goes back the same way. It never starts
 * anything: it answers.
 */
class CardSession(
    private val store: ShareStore,
    private val me: Identity,
    private val myName: () -> String,
    private val host: CardHost,
    private val now: () -> Long = System::currentTimeMillis,
    /** NFC, QR or Wi-Fi (spec 013): what the handshake binds and who may talk. */
    private val mode: LinkMode = LinkMode.TAP
) {
    private val engine = ShareEngine(store, me, now)
    private val noise = NoiseXX(false, me, mode.prologue)
    private var commit: ByteArray? = null
    private var send: CipherState? = null
    private var recv: CipherState? = null
    private var peerId = ""
    private var peerName = ""
    private var peerDh = ""
    private var preview: InvitePreview? = null
    private var pendingLists: List<String> = emptyList()
    private var pendingReply: Map<String, Bundle> = emptyMap()
    private var done = false

    /** True once the session has given its last answer; a stream link then closes. */
    val isFinished: Boolean get() = done

    /** Throws [SecurityException] when the reader's messages don't check out. */
    fun handle(input: ByteArray): ByteArray {
        check(!done) { "session over" }
        return try {
            if (!noise.isComplete) return handshake(input)
            val msg = Wire.decode(recv!!.decrypt(input))
            send!!.encrypt(Wire.encode(reply(msg)))
        } catch (e: SecurityException) {
            done = true
            throw e
        }
    }

    private fun handshake(input: ByteArray): ByteArray {
        if (commit == null) {
            val h1 = Wire.decode(noise.readMessage(input)) as? Hello1 ?: throw SecurityException("expected hello")
            commit = unb64(h1.commit)
            return noise.writeMessage(
                Wire.encode(
                    Hello2(
                        b64(me.signPublic),
                        b64(me.binding()),
                        if (mode.revealName) myName() else "",
                        store.isLocalOnly()
                    )
                )
            )
        }
        val h3 = Wire.decode(noise.readMessage(input)) as? Hello3 ?: throw SecurityException("expected hello")
        val remoteDh = noise.remoteStatic!!
        val sign = unb64(h3.sign)
        if (!Identity.verifyBinding(sign, remoteDh, unb64(h3.bind))) throw SecurityException("identity not bound")
        if (!commitment(
                remoteDh,
                sign,
                unb64(h3.nonce)
            ).contentEquals(commit)
        ) {
            throw SecurityException("commitment broken")
        }
        // QR (FR-1302): only the phone whose keys were in the scanned code.
        if (mode.pinnedSign != null &&
            (sign.hex() != mode.pinnedSign || remoteDh.hex() != mode.pinnedDh)
        ) {
            throw SecurityException("not the phone in the code")
        }
        peerId = sign.hex()
        peerName = h3.name.take(MAX_NAME)
        peerDh = remoteDh.hex()
        val (s, r) = noise.split()
        send = s
        recv = r
        val known = store.peer(peerId)?.takeIf { it.dhPublic == peerDh } != null
        val mutual = known && h3.knowsYou
        val ready = when {
            mode.knownPeersOnly && !known -> Ready(false, Refusal.NOT_LINKED)
            !mode.allowsShare && h3.intent.kind == IntentKind.SHARE -> Ready(known, Refusal.NOT_LINKED)
            !store.isLocalOnly() -> Ready(known, Refusal.NOT_LOCAL_ONLY)
            h3.intent.kind == IntentKind.SYNC && !mutual -> Ready(known, Refusal.NOT_LINKED)
            h3.intent.kind == IntentKind.SHARE && h3.intent.preview == null -> throw SecurityException("no preview")
            else -> Ready(known)
        }
        ready.refuse?.let {
            done = true
            host.finished(CardOutcome.Refused(peerName, it))
        }
        if (ready.refuse == null && h3.intent.kind == IntentKind.SHARE) {
            preview = h3.intent.preview
            host.invite(peerName, preview!!, if (mutual) null else SafetyTiles.of(noise.handshakeHash))
        }
        return send!!.encrypt(Wire.encode(ready))
    }

    private fun reply(msg: TapMsg): TapMsg = when (msg) {
        is Poll -> {
            host.sharerAnswered(msg.sharer)
            if (msg.sharer == false) {
                done = true
                host.finished(CardOutcome.Cancelled)
            }
            val answer = host.answer()
            Status(answer, if (answer != null) myName() else null)
        }
        is Give -> give(msg)
        is SyncRequest -> syncRequest(msg)
        is SyncPush -> syncPush(msg)
        else -> throw SecurityException("unexpected ${msg::class.simpleName}")
    }

    private fun give(msg: Give): TapMsg {
        val p = preview ?: throw SecurityException("no invite")
        if (msg.listId != p.listId || host.answer() != msg.mode) throw SecurityException("not what was agreed")
        val (listId, title) = store.transaction {
            val added = if (msg.mode == Answer.SYNC) {
                val bundle = msg.bundle ?: throw SecurityException("no list")
                var title = ""
                for ((id, b) in mapOf(msg.listId to bundle) + msg.more) {
                    val roster = Roster(store.roster(id) + b.roster)
                    if (me.id !in roster.members) throw SecurityException("not added")
                    // The list's rows first: the share row points at them.
                    val t = engine.receive(id, b).title
                    if (id == msg.listId) title = t
                    if (store.sharedList(id)?.takeIf { !it.left } == null) {
                        store.saveSharedList(SharedList(id, owner = roster.owner ?: peerId, linkedAt = now()))
                    }
                }
                msg.listId to (p.group ?: title)
            } else {
                val copy = msg.copy ?: throw SecurityException("no list")
                val first = store.createCopy(copy)
                msg.moreCopies.forEach { store.createCopy(it) }
                first to (p.group ?: copy.title)
            }
            val old = store.peer(peerId)
            store.savePeer(Peer(peerId, peerDh, peerName, verifiedAt = old?.verifiedAt ?: now(), lastTapAt = now()))
            added
        }
        done = true
        host.finished(CardOutcome.Added(peerName, listId, title, msg.mode))
        return Done(true)
    }

    private fun syncRequest(msg: SyncRequest): TapMsg {
        val summaries = mutableMapOf<String, Map<String, Hlc>>()
        val bundles = mutableMapOf<String, Bundle>()
        store.transaction {
            for ((id, theirs) in msg.summaries) {
                val shared = store.sharedList(id) ?: continue
                val roster = engine.roster(id)
                if (peerId !in roster.everMembers) continue
                if (!shared.left && peerId in roster.members) {
                    engine.capture(id)
                    summaries[id] = engine.summary(id)
                    bundles[id] = engine.missing(id, theirs)
                } else {
                    // They were removed, or this phone left: only tell them who's in.
                    bundles[id] = Bundle(roster = engine.missing(id, theirs).roster)
                }
            }
            // Lists they don't have yet: put in a group both phones are in since (spec 013).
            for (id in engine.listsWith(peerId)) {
                if (id in msg.summaries) continue
                engine.capture(id)
                summaries[id] = engine.summary(id)
                bundles[id] = engine.everything(id)
            }
        }
        pendingLists = summaries.keys.toList()
        pendingReply = bundles
        return SyncResponse(summaries, bundles.filterValues { !it.isEmpty })
    }

    private fun syncPush(msg: SyncPush): TapMsg {
        var count = 0
        val results = store.transaction {
            val out = pendingLists.map { id ->
                val b = msg.bundles[id]
                count += b?.records?.size ?: 0
                val r = if (b == null ||
                    b.isEmpty
                ) {
                    ListResult(id, store.read(id)?.title.orEmpty())
                } else {
                    engine.receive(id, b)
                }
                r.copy(sent = pendingReply[id]?.records?.size ?: 0)
            }
            val adopted = msg.bundles.filterKeys { it !in pendingLists }.mapNotNull { (id, b) ->
                count += b.records.size
                engine.adopt(id, b, peerId)
            }
            store.peer(peerId)?.let { store.savePeer(it.copy(name = peerName, lastTapAt = now())) }
            out + adopted
        }
        done = true
        host.finished(CardOutcome.Synced(peerName, results))
        return SyncDone(count)
    }
}
