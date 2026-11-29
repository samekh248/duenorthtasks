package app.duenorth.tasks.share

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

/**
 * How two phones reached each other (spec 013). It decides what is bound into the Noise handshake
 * and who may talk at all:
 *
 * - [TAP]: NFC, as in spec 011. Strangers may start a share; the safety tiles and both people's
 *   "yes" protect it.
 * - [qrSharer] / [qrScanner]: the first meeting by QR code. The code's one-time secret goes into
 *   the handshake's prologue, so only the phone that scanned it can finish the handshake, and the
 *   scanner accepts only the phone whose keys are in the code.
 * - [WIFI]: later syncs over the local network. Only phones saved at pairing may talk; anyone else
 *   is dropped before either side sends a name, a list or a record.
 */
class LinkMode private constructor(
    internal val prologue: ByteArray,
    /** Talk only to phones already saved as peers. */
    val knownPeersOnly: Boolean,
    /** The other phone must hold exactly this signing key and key-agreement key (hex). */
    internal val pinnedSign: String? = null,
    internal val pinnedDh: String? = null,
    /** Whether this phone's name goes in the handshake before the other phone is known. */
    internal val revealName: Boolean = true,
    /** Whether a new list may be offered on this link. */
    internal val allowsShare: Boolean = true
) {
    companion object {
        private val QR = "due-north qr v1".toByteArray()

        val TAP = LinkMode(NoiseXX.PROLOGUE, knownPeersOnly = false)

        val WIFI = LinkMode(
            "due-north wifi v1".toByteArray(),
            knownPeersOnly = true,
            revealName = false,
            allowsShare = false
        )

        /** The phone showing the code (it shares a list, as the NFC reader does). */
        fun qrSharer(secret: ByteArray): LinkMode = LinkMode(QR + secret, knownPeersOnly = false)

        /** The phone that scanned [code]. */
        fun qrScanner(code: PairingCode): LinkMode = LinkMode(
            QR + code.secret,
            knownPeersOnly = false,
            pinnedSign = code.signPublic.hex(),
            pinnedDh = code.dhPublic.hex()
        )
    }
}

/**
 * What the QR code on the sharer's screen holds (spec 013 FR-1301): the sharer's public keys
 * (Ed25519 to sign, X25519 for Noise), a one-time secret, and where to reach it on this Wi-Fi.
 * About 140 characters, a version 7 QR code.
 */
class PairingCode(
    val signPublic: ByteArray,
    val dhPublic: ByteArray,
    val secret: ByteArray,
    val host: String,
    val port: Int
) {
    init {
        require(signPublic.size == 32 && dhPublic.size == 32 && secret.size == SECRET) { "bad key sizes" }
        require(port in 1..65535) { "bad port" }
        require(IPV4.matches(host)) { "bad host" }
    }

    fun encode(): String = PREFIX + B64.encodeToString(signPublic + dhPublic + secret) + "@" + host + ":" + port

    companion object {
        const val PREFIX = "DNPAIR1:"
        const val SECRET = 16
        private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$""")
        private val B64 = Base64.getUrlEncoder().withoutPadding()

        /** A fresh code for [identity], with a new secret each time. */
        fun create(identity: Identity, host: String, port: Int): PairingCode =
            PairingCode(identity.signPublic, identity.dhPublic, Crypto.randomBytes(SECRET), host, port)

        /** Null for anything that isn't a Due North pairing code. */
        fun parse(text: String): PairingCode? = runCatching {
            if (!text.startsWith(PREFIX)) return null
            val body = text.removePrefix(PREFIX)
            val at = body.lastIndexOf('@')
            val colon = body.lastIndexOf(':')
            val keys = Base64.getUrlDecoder().decode(body.substring(0, at))
            if (keys.size != 64 + SECRET) return null
            PairingCode(
                keys.copyOfRange(0, 32),
                keys.copyOfRange(32, 64),
                keys.copyOfRange(64, 64 + SECRET),
                body.substring(at + 1, colon),
                body.substring(colon + 1).toInt()
            )
        }.getOrNull()
    }
}

/**
 * Length-prefixed frames for Noise messages over a TCP stream: a 4-byte big-endian length, then
 * the bytes. Anything longer than [MAX] is refused before it is read.
 */
object Frames {
    const val MAX = 6 * 1024 * 1024

    fun write(out: OutputStream, bytes: ByteArray) {
        val d = DataOutputStream(out)
        d.writeInt(bytes.size)
        d.write(bytes)
        d.flush()
    }

    /** Throws [IOException] when the stream ends or the length is out of range. */
    fun read(input: InputStream): ByteArray {
        val d = DataInputStream(input)
        val size = try {
            d.readInt()
        } catch (e: EOFException) {
            throw IOException("link closed", e)
        }
        if (size !in 0..MAX) throw IOException("frame of $size bytes")
        return ByteArray(size).also { d.readFully(it) }
    }
}

/** The starting phone's side of a stream: each message out, then the reply back. */
class StreamReaderLink(private val input: InputStream, private val output: OutputStream) : ReaderLink {
    override suspend fun exchange(request: ByteArray): ByteArray {
        Frames.write(output, request)
        return Frames.read(input)
    }
}

/**
 * The answering phone's side of a stream: reads each message, hands it to [session], writes the
 * reply, until the session is over. Blocks; run it off the main thread. Throws [IOException] when
 * the link breaks and [SecurityException] when a message doesn't check out.
 */
fun serveStream(input: InputStream, output: OutputStream, session: CardSession) {
    while (!session.isFinished) {
        val request = Frames.read(input)
        Frames.write(output, session.handle(request))
    }
}

/**
 * When paired phones look for each other in the background (spec 013 FR-1307). Both wake on the
 * same wall-clock slots (:00, :15, :30, :45), so two phones that each run for [WINDOW_MS] meet
 * without either listening all day.
 */
object WifiSlots {
    const val SLOT_MS = 15 * 60_000L
    const val WINDOW_MS = 90_000L

    /** At least this long from now, so a run that just ended doesn't start again at once. */
    private const val MIN_DELAY_MS = 60_000L

    /** Milliseconds from [nowMs] to the start of the next slot. */
    fun delayToNext(nowMs: Long, slotMs: Long = SLOT_MS): Long {
        var next = (nowMs / slotMs + 1) * slotMs
        if (next - nowMs < MIN_DELAY_MS) next += slotMs
        return next - nowMs
    }
}
