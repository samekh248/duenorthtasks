package app.duenorth.tasks.share

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Spec 013: pairing by QR code and syncing over Wi-Fi, over real loopback sockets. */
class LanTest {
    private class Phone(val name: String) {
        val id = Identity.generate()
        val store = MemoryShareStore()
    }

    private class Reader(var answer: Boolean? = true) : ReaderHost {
        var tiles: List<TileFace>? = null

        override fun peerFound(name: String, tiles: List<TileFace>?) {
            this.tiles = tiles
        }

        override fun myAnswer() = answer
    }

    private class Card(var reply: Answer? = Answer.SYNC) : CardHost {
        var tiles: List<TileFace>? = null
        var outcome: CardOutcome? = null
        var invited: InvitePreview? = null

        override fun invite(fromName: String, preview: InvitePreview, tiles: List<TileFace>?) {
            this.tiles = tiles
            invited = preview
        }

        override fun answer() = reply

        override fun finished(outcome: CardOutcome) {
            this.outcome = outcome
        }
    }

    private val dustin = Phone("Dustin").apply {
        store.lists["L"] = ListState("L", "groceries", listOf(TaskState("t1", "Oat milk", updatedMs = 1)))
    }
    private val alex = Phone("Alex")

    private val loopback = InetAddress.getLoopbackAddress()

    /**
     * Runs the answering phone's [session] on its own thread over a socket, and returns what the
     * starting phone's [run] got. The answering side's error, if any, goes in [cardError].
     */
    private var cardError: Throwable? = null

    private suspend fun over(session: CardSession, run: suspend (ReaderLink) -> TapResult): TapResult {
        ServerSocket(0, 1, loopback).use { server ->
            val t = thread {
                runCatching {
                    server.accept().use { s -> serveStream(s.getInputStream(), s.getOutputStream(), session) }
                }.onFailure { cardError = it }
            }
            val result = Socket(loopback, server.localPort).use { s ->
                run(StreamReaderLink(s.getInputStream(), s.getOutputStream()))
            }
            t.join(5_000)
            return result
        }
    }

    /** Dustin shows a code for list L; Alex scans [code] (Dustin's own unless an impostor's). */
    private suspend fun pairByCode(
        code: PairingCode = PairingCode.create(dustin.id, "127.0.0.1", 9),
        sharerSecret: ByteArray = code.secret,
        sharer: Phone = dustin,
        reader: Reader = Reader(),
        card: Card = Card()
    ): TapResult = over(CardSession(alex.store, alex.id, { alex.name }, card, mode = LinkMode.qrScanner(code))) {
        ReaderSession(sharer.store, sharer.id, sharer.name, reader, pollMs = 0, mode = LinkMode.qrSharer(sharerSecret))
            .share(it, "L")
    }

    private suspend fun wifiSync(from: Phone, to: Phone, card: Card = Card(null)): TapResult =
        over(CardSession(to.store, to.id, { to.name }, card, mode = LinkMode.WIFI)) {
            ReaderSession(from.store, from.id, from.name, Reader(), pollMs = 0, mode = LinkMode.WIFI).sync(it)
        }

    @Test
    fun `a pairing code round-trips and nothing else parses`() {
        val code = PairingCode.create(dustin.id, "192.168.1.20", 41234)
        val text = code.encode()
        assertTrue(text.length < 160, "fits a small QR code: ${text.length}")
        val back = PairingCode.parse(text)!!
        assertTrue(back.signPublic.contentEquals(dustin.id.signPublic))
        assertTrue(back.dhPublic.contentEquals(dustin.id.dhPublic))
        assertTrue(back.secret.contentEquals(code.secret))
        assertEquals("192.168.1.20", back.host)
        assertEquals(41234, back.port)
        assertNull(PairingCode.parse("https://example.com"))
        assertNull(PairingCode.parse(text.replace("192.168.1.20", "evil.example")))
        assertNull(PairingCode.parse(text.dropLast(7)))
        assertFalse(PairingCode.create(dustin.id, "10.0.0.1", 1).secret.contentEquals(code.secret))
    }

    @Test
    fun `scanning the code pairs the phones and adds the list`() = runTest {
        val reader = Reader()
        val card = Card()
        val result = pairByCode(reader = reader, card = card)
        assertEquals(TapResult.Shared("Alex", Answer.SYNC), result)
        assertNotNull(reader.tiles)
        assertEquals(reader.tiles, card.tiles)
        assertEquals("Oat milk", alex.store.lists["L"]!!.tasks.single().title)
        assertEquals(alex.id.dhPublic.hex(), dustin.store.peer(alex.id.id)!!.dhPublic)
        assertEquals(dustin.id.dhPublic.hex(), alex.store.peer(dustin.id.id)!!.dhPublic)
    }

    @Test
    fun `a phone without the code's secret can't finish the handshake`() = runTest {
        val code = PairingCode.create(dustin.id, "127.0.0.1", 9)
        val result = pairByCode(code, sharerSecret = Crypto.randomBytes(PairingCode.SECRET))
        assertTrue(result is TapResult.Failed, "$result")
        assertTrue(alex.store.lists.isEmpty())
        assertNull(alex.store.peer(dustin.id.id))
        assertNull(dustin.store.peer(alex.id.id))
    }

    @Test
    fun `the scanner refuses a phone that isn't the one in the code`() = runTest {
        // Eve shows a code with Dustin's keys but her own secret, hoping Alex connects to her.
        val eve = Phone("Eve").apply { store.lists["L"] = ListState("L", "free money", emptyList()) }
        val fake = PairingCode.create(dustin.id, "127.0.0.1", 9)
        val card = Card()
        val result = pairByCode(fake, sharer = eve, card = card)
        assertTrue(result is TapResult.Failed || result == TapResult.Lost, "$result")
        assertTrue(cardError is SecurityException, "$cardError")
        assertNull(card.tiles)
        assertTrue(alex.store.lists.isEmpty())
        assertNull(alex.store.peer(eve.id.id))
    }

    @Test
    fun `paired phones sync over wifi, both ways`() = runTest {
        pairByCode()
        alex.store.lists["L"] = alex.store.lists["L"]!!.let {
            it.copy(tasks = it.tasks + TaskState("t2", "Basil", updatedMs = System.currentTimeMillis()))
        }
        dustin.store.lists["L"] = dustin.store.lists["L"]!!.copy(title = "food", updatedMs = System.currentTimeMillis())

        val card = Card(null)
        val result = wifiSync(dustin, alex, card) as TapResult.Synced
        assertEquals("Alex", result.peerName)
        assertEquals(listOf("Oat milk", "Basil"), dustin.store.lists["L"]!!.tasks.map { it.title })
        assertEquals("food", alex.store.lists["L"]!!.title)
        assertTrue(card.outcome is CardOutcome.Synced)
    }

    @Test
    fun `a stranger on the same wifi learns no name and gets nothing`() = runTest {
        pairByCode()
        val eve = Phone("Eve")
        val asReader = wifiSync(eve, alex)
        assertEquals(TapResult.Refused("", Refusal.NOT_LINKED), asReader)

        val card = Card(null)
        val asCard = wifiSync(dustin, eve, card)
        assertEquals(TapResult.Refused("", Refusal.NOT_LINKED), asCard)
        assertNull(card.outcome, "Eve's phone never got past the handshake")
        assertTrue(eve.store.lists.isEmpty())
    }

    @Test
    fun `wifi never carries a new share`() = runTest {
        val e = assertThrows<IllegalArgumentException> {
            ReaderSession(dustin.store, dustin.id, dustin.name, Reader(), mode = LinkMode.WIFI)
                .share({ error("never sent") }, "L")
        }
        assertTrue(e.message!!.contains("Wi-Fi"))
    }

    @Test
    fun `unpairing forgets the keys, takes them out of my lists and stops wifi sync`() = runTest {
        pairByCode()
        val engine = ShareEngine(dustin.store, dustin.id)
        assertEquals(1, engine.unpair(alex.id.id))
        assertNull(dustin.store.peer(alex.id.id))
        assertFalse(alex.id.id in engine.roster("L").members)

        // Alex still knows Dustin's phone, but Dustin's refuses; Dustin's no longer talks to Alex's.
        assertEquals(TapResult.Refused("Dustin", Refusal.NOT_LINKED), wifiSync(alex, dustin))
        assertEquals(TapResult.Refused("", Refusal.NOT_LINKED), wifiSync(dustin, alex))
    }

    // Groups (spec 013): one group, several lists.

    private fun engine(p: Phone) = ShareEngine(p.store, p.id)

    private fun Phone.list(id: String, title: String, vararg tasks: String) {
        store.lists[id] = ListState(id, title, tasks.mapIndexed { i, t -> TaskState("$id-$i", t, updatedMs = 1) })
    }

    private fun family(): GroupTag {
        dustin.list("M", "chores", "Bins out")
        val tag = engine(dustin).newGroup("family")
        engine(dustin).addToGroup("L", tag, dustin.name)
        engine(dustin).addToGroup("M", tag, dustin.name)
        return tag
    }

    @Test
    fun `sharing a list in a group shares every list in it`() = runTest {
        val tag = family()
        val card = Card()
        assertEquals(TapResult.Shared("Alex", Answer.SYNC), pairByCode(card = card))
        assertEquals(setOf("L", "M"), alex.store.shared.keys)
        assertEquals("Bins out", alex.store.lists["M"]!!.tasks.single().title)
        val group = engine(alex).groups().single()
        assertEquals(tag, group.tag)
        assertEquals(setOf("L", "M"), group.lists.toSet())
        assertEquals(setOf(dustin.id.id, alex.id.id), group.members.keys)
    }

    @Test
    fun `the invite names the group and its lists`() = runTest {
        family()
        val card = Card(Answer.NO)
        pairByCode(card = card)
        val preview = card.invited!!
        assertEquals("family", preview.group)
        assertEquals(listOf("groceries", "chores"), preview.lists)
        assertEquals(2, preview.tasks)
    }

    @Test
    fun `a list put in the group later reaches the others at the next wifi sync, both ways`() = runTest {
        val tag = family()
        pairByCode()
        dustin.list("N", "trips", "Book cabin")
        engine(dustin).addToGroup("N", tag, dustin.name)
        alex.list("P", "gifts", "Socks")
        engine(alex).addToGroup("P", tag, alex.name)

        val result = wifiSync(dustin, alex) as TapResult.Synced
        assertTrue(result.lists.any { it.listId == "P" })
        assertEquals("Book cabin", alex.store.lists["N"]!!.tasks.single().title)
        assertEquals("Socks", dustin.store.lists["P"]!!.tasks.single().title)
        assertEquals(setOf("L", "M", "N", "P"), engine(dustin).groups().single().lists.toSet())
        assertEquals(setOf("L", "M", "N", "P"), engine(alex).groups().single().lists.toSet())
    }

    @Test
    fun `the group's starter can take someone out of a list another member started`() = runTest {
        val tag = family()
        pairByCode()
        val sam = Phone("Sam")
        // Dustin adds Sam to the group by code too.
        val samCode = PairingCode.create(dustin.id, "127.0.0.1", 9)
        over(CardSession(sam.store, sam.id, { sam.name }, Card(), mode = LinkMode.qrScanner(samCode))) {
            ReaderSession(
                dustin.store,
                dustin.id,
                dustin.name,
                Reader(),
                pollMs = 0,
                mode = LinkMode.qrSharer(samCode.secret)
            )
                .share(it, "L")
        }
        wifiSync(dustin, alex) // Alex learns Sam is in the group
        alex.list("P", "gifts", "Socks")
        engine(alex).addToGroup("P", tag, alex.name)
        assertTrue(sam.id.id in engine(alex).roster("P").members)
        wifiSync(dustin, alex) // Dustin gets P

        assertEquals(3, engine(dustin).removeFromGroup(tag.id, sam.id.id))
        assertFalse(sam.id.id in engine(dustin).roster("P").members)
        wifiSync(dustin, alex)
        assertFalse(sam.id.id in engine(alex).roster("P").members, "Alex's phone accepts the group starter's removal")
    }

    @Test
    fun `only a list's starter can move it between groups`() = runTest {
        family()
        pairByCode()
        // Alex, a member but not L's starter, tags L with a group of his own.
        val rogue = GroupTag("beef", "mine", alex.id.id)
        val forged = FieldRecord(
            "L",
            Fields.LIST,
            Fields.GROUP,
            rogue.encode(),
            Hlc(System.currentTimeMillis() + 60_000),
            alex.id.id
        )
            .signedBy(alex.id)
        alex.store.putRecord(forged)
        wifiSync(alex, dustin)
        assertEquals("family", engine(dustin).group("L")!!.name)
        assertThrows<IllegalStateException> { engine(alex).addToGroup("L", rogue, alex.name) }
    }

    @Test
    fun `a pushed list is taken only when this phone is in its roster`() {
        val eve = Phone("Eve").apply { list("X", "spam", "Buy now") }
        engine(eve).start("X", eve.name)
        val bundle = engine(eve).everything("X")
        assertNull(engine(alex).adopt("X", bundle, eve.id.id))
        assertTrue(alex.store.lists.isEmpty())
    }

    @Test
    fun `a replayed wifi message is rejected`() = runTest {
        pairByCode()
        val captured = mutableListOf<ByteArray>()
        val first = over(CardSession(alex.store, alex.id, { alex.name }, Card(null), mode = LinkMode.WIFI)) { link ->
            val recording = ReaderLink { req ->
                captured += req
                link.exchange(req)
            }
            ReaderSession(
                dustin.store,
                dustin.id,
                dustin.name,
                Reader(),
                pollMs = 0,
                mode = LinkMode.WIFI
            ).sync(recording)
        }
        assertTrue(first is TapResult.Synced)
        // Someone on the network replays Dustin's recorded messages to Alex's phone: the fresh
        // ephemeral key makes the third handshake message unreadable.
        val replayed = CardSession(alex.store, alex.id, { alex.name }, Card(null), mode = LinkMode.WIFI)
        replayed.handle(captured[0])
        assertThrows<SecurityException> { replayed.handle(captured[1]) }
        assertTrue(replayed.isFinished)
    }
}

class WifiSlotsTest {
    private val slot = WifiSlots.SLOT_MS

    @Test
    fun `two phones pick the same slot whenever they last ran`() {
        val base = 1_800_000_000_000L / slot * slot
        val a = base + 2 * 60_000 + WifiSlots.delayToNext(base + 2 * 60_000)
        val b = base + 9 * 60_000 + WifiSlots.delayToNext(base + 9 * 60_000)
        assertEquals(a, b)
        assertEquals(base + slot, a)
    }

    @Test
    fun `a run that just ended waits for the slot after`() {
        val base = 1_800_000_000_000L / slot * slot
        assertEquals(slot + 30_000, WifiSlots.delayToNext(base + slot - 30_000))
    }
}
