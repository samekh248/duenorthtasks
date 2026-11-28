package app.duenorth.tasks.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import app.duenorth.tasks.data.repo.RoomShareStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** This phone's place on the local network (spec 013). */
internal object LocalNetwork {
    /** The phone's IPv4 address on Wi-Fi or Ethernet, or null when it isn't on one. */
    fun address(context: Context): Inet4Address? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val net = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(net) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        ) {
            return null
        }
        return cm.getLinkProperties(net)?.linkAddresses
            ?.map { it.address }
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
    }

    /** Only private addresses: a code can't send this phone off to the internet. */
    fun isLocal(address: InetAddress): Boolean = address.isSiteLocalAddress || address.isLinkLocalAddress
}

/** The page on the phone showing a code (spec 013 US1). */
sealed interface CodeState {
    data object Idle : CodeState

    /** Not on Wi-Fi: there is nowhere for the other phone to reach. */
    data object NoWifi : CodeState

    /** Showing [code] (the QR text). [retry] after a scan that broke off; a fresh code each time. */
    data class Showing(val code: String, val retry: Boolean = false) : CodeState

    /** Someone scanned it. [tiles] is null when the phones were paired before. */
    data class Meeting(val name: String, val tiles: List<TileFace>?, val answered: Boolean = false) : CodeState

    data class Done(val result: TapResult) : CodeState
}

/** The page on the phone that scans (spec 013 US1). The invite itself is [TapController.card]. */
sealed interface ScanState {
    data object Idle : ScanState

    data object Connecting : ScanState

    /** The scanned code isn't a Due North pairing code. */
    data object NotACode : ScanState

    /** The phone in the code didn't answer: another Wi-Fi, or it closed the page. */
    data object Unreachable : ScanState

    /** Whatever answered wasn't the phone in the code, so nothing was sent. */
    data object WrongPhone : ScanState
}

/**
 * Pairing by QR code (spec 013 FR-1301 to FR-1304). The sharer's phone shows a code with its
 * public keys, a one-time secret and its Wi-Fi address, and waits; the other phone scans it and
 * connects. The handshake binds the secret, so only the phone that saw the code gets in, and the
 * scanner checks it reached the phone whose keys are in the code. After that it's the same invite
 * as a tap: the same tiles, the same "add", the same pairing.
 */
@Singleton
class CodePairing @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: RoomShareStore,
    private val identity: ShareIdentity,
    private val tap: TapController
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sharer: Job? = null

    private val codeState = MutableStateFlow<CodeState>(CodeState.Idle)
    val code: StateFlow<CodeState> = codeState.asStateFlow()

    private val scanState = MutableStateFlow<ScanState>(ScanState.Idle)
    val scan: StateFlow<ScanState> = scanState.asStateFlow()

    @Volatile private var myAnswer: Boolean? = null

    // The phone showing the code

    /** Shows a code for [listId] until a share finishes or [stop]. */
    fun start(listId: String) {
        stop()
        sharer = scope.launch { runSharer(listId) }
    }

    fun stop() {
        sharer?.cancel()
        sharer = null
        codeState.value = CodeState.Idle
    }

    /** "add" (true) or "cancel" (false) once someone has scanned. */
    fun answer(yes: Boolean) {
        myAnswer = yes
        (codeState.value as? CodeState.Meeting)?.let { codeState.value = it.copy(answered = true) }
    }

    private suspend fun runSharer(listId: String) {
        val address = LocalNetwork.address(context) ?: run {
            codeState.value = CodeState.NoWifi
            return
        }
        var failures = 0
        var retry = false
        ServerSocket(0, 4, address).use { server ->
            server.soTimeout = 1_000
            while (currentCoroutineContext().isActive) {
                // A new secret for every code shown and every connection tried (FR-1301).
                val code = PairingCode.create(identity.get(), address.hostAddress!!, server.localPort)
                myAnswer = null
                codeState.value = CodeState.Showing(code.encode(), retry)
                val socket = accept(server, System.currentTimeMillis() + CODE_LIFETIME_MS) ?: continue
                val result = socket.use { s ->
                    s.soTimeout = IO_TIMEOUT_MS
                    ReaderSession(
                        store,
                        identity.get(),
                        identity.nameOrDevice(),
                        sharerHost,
                        mode = LinkMode.qrSharer(code.secret)
                    ).share(StreamReaderLink(s.getInputStream(), s.getOutputStream()), listId)
                }
                when (result) {
                    // A phone without the secret (or a broken one): show a fresh code, a few times.
                    is TapResult.Failed -> if (++failures >= MAX_FAILURES) {
                        codeState.value = CodeState.Done(result)
                        return
                    }
                    TapResult.Lost -> retry = true
                    else -> {
                        codeState.value = CodeState.Done(result)
                        return
                    }
                }
            }
        }
    }

    /** Waits for one connection until [until], checking for cancellation every second. */
    private suspend fun accept(server: ServerSocket, until: Long): Socket? {
        while (currentCoroutineContext().isActive && System.currentTimeMillis() < until) {
            try {
                return server.accept()
            } catch (e: SocketTimeoutException) {
                // check again
            }
        }
        return null
    }

    private val sharerHost = object : ReaderHost {
        override fun peerFound(name: String, tiles: List<TileFace>?) {
            codeState.value = CodeState.Meeting(name, tiles)
        }

        override fun myAnswer(): Boolean? = myAnswer
    }

    // The phone that scans

    /** The scanner read [text]: connect to the phone in it and wait for its invite. */
    fun scanned(text: String) {
        val code = PairingCode.parse(text) ?: run {
            scanState.value = ScanState.NotACode
            return
        }
        scope.launch {
            scanState.value = ScanState.Connecting
            val host = runCatching { InetAddress.getByName(code.host) }.getOrNull()
            if (host == null || !LocalNetwork.isLocal(host)) {
                scanState.value = ScanState.Unreachable
                return@launch
            }
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, code.port), CONNECT_TIMEOUT_MS)
                    s.soTimeout = IO_TIMEOUT_MS
                    serveStream(s.getInputStream(), s.getOutputStream(), tap.codeCardSession(code))
                }
                scanState.value = ScanState.Idle
            } catch (e: IOException) {
                if (tap.card.value is CardState.Invite) tap.cardParted() else scanState.value = ScanState.Unreachable
            } catch (e: SecurityException) {
                if (tap.card.value is CardState.Invite) tap.cardParted()
                scanState.value = ScanState.WrongPhone
            }
        }
    }

    fun resetScan() {
        scanState.value = ScanState.Idle
    }

    private companion object {
        const val CODE_LIFETIME_MS = 5 * 60_000L
        const val MAX_FAILURES = 3
        const val CONNECT_TIMEOUT_MS = 5_000
        const val IO_TIMEOUT_MS = 20_000
    }
}

/**
 * Sync over Wi-Fi between paired phones (spec 013 FR-1305 to FR-1307). While someone [hold]s it,
 * the phone listens on a random port, advertises itself with NSD (mDNS, `_duenorth._tcp`) under a
 * random name that says nothing about who it is, and connects to every other Due North it finds.
 * Each connection is a Noise handshake that both phones drop unless the other is a saved peer;
 * then it's the same sync as a tap.
 */
@Singleton
class WifiSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: RoomShareStore,
    private val identity: ShareIdentity
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var holders = 0
    private var job: Job? = null
    private val outgoing = Mutex()
    private val resolving = Mutex()
    private val lastSyncAt = ConcurrentHashMap<String, Long>()
    private val random = java.security.SecureRandom()

    private val runningState = MutableStateFlow(false)

    /** True while the phone is listening and looking. */
    val running: StateFlow<Boolean> = runningState.asStateFlow()

    fun hold() = synchronized(this) {
        if (holders++ == 0) job = scope.launch { run() }
    }

    fun release() = synchronized(this) {
        if (holders > 0 && --holders == 0) {
            job?.cancel()
            job = null
        }
    }

    /** Starts over (the network changed, or a phone was paired) if anyone is holding. */
    fun refresh() = synchronized(this) {
        if (holders > 0) {
            job?.cancel()
            job = scope.launch { run() }
        }
    }

    /** Holds for [ms]: the background worker's window. */
    suspend fun window(ms: Long) {
        hold()
        try {
            delay(ms)
        } finally {
            release()
        }
    }

    /** "this phone only", at least one paired phone, and at least one shared list. Blocks. */
    fun worthRunning(): Boolean =
        store.isLocalOnly() && store.peers().isNotEmpty() && store.sharedLists().any { !it.left }

    private suspend fun run() {
        if (!worthRunning()) return
        val address = LocalNetwork.address(context) ?: return
        val nsd = context.getSystemService(NsdManager::class.java) ?: return
        // Some phones drop mDNS replies without it.
        val multicast = context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createMulticastLock("due-north")
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
        runningState.value = true
        try {
            ServerSocket(0, 8, address).use { server ->
                coroutineScope {
                    launch { acceptLoop(server) }
                    val myName = SERVICE_PREFIX + "%06x".format(random.nextInt(0x1000000))
                    val registration = register(nsd, myName, server.localPort)
                    try {
                        discover(nsd).collect { found ->
                            if (found.serviceName != myName && found.serviceName.startsWith(SERVICE_PREFIX)) {
                                launch { resolveAndSync(nsd, found, address) }
                            }
                        }
                    } finally {
                        registration?.let { runCatching { nsd.unregisterService(it) } }
                        runCatching { server.close() }
                    }
                }
            }
        } finally {
            runningState.value = false
            multicast?.release()
        }
    }

    private suspend fun acceptLoop(server: ServerSocket) = coroutineScope {
        while (isActive) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                break
            }
            launch {
                socket.use { s ->
                    lastSyncAt[s.inetAddress.hostAddress.orEmpty()] = System.currentTimeMillis()
                    runCatching {
                        s.soTimeout = IO_TIMEOUT_MS
                        val session = CardSession(
                            store,
                            identity.get(),
                            identity::nameOrDevice,
                            quietCard,
                            mode = LinkMode.WIFI
                        )
                        serveStream(s.getInputStream(), s.getOutputStream(), session)
                    }
                }
            }
        }
    }

    private suspend fun resolveAndSync(nsd: NsdManager, found: NsdServiceInfo, me: InetAddress) {
        val info = resolving.withLock { withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(nsd, found) } } ?: return

        @Suppress("DEPRECATION")
        val host = info.host ?: return
        if (host == me || !LocalNetwork.isLocal(host)) return
        val key = host.hostAddress.orEmpty()
        val last = lastSyncAt[key]
        if (last != null && System.currentTimeMillis() - last < RECENT_MS) return
        // Two phones that find each other at once: one sync does both directions, so the second
        // waits its turn and then sees "recent" above.
        outgoing.withLock {
            val again = lastSyncAt[key]
            if (again != null && System.currentTimeMillis() - again < RECENT_MS) return
            lastSyncAt[key] = System.currentTimeMillis()
            runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, info.port), CONNECT_TIMEOUT_MS)
                    s.soTimeout = IO_TIMEOUT_MS
                    ReaderSession(store, identity.get(), identity.nameOrDevice(), quietReader, mode = LinkMode.WIFI)
                        .sync(StreamReaderLink(s.getInputStream(), s.getOutputStream()))
                }
            }
        }
    }

    private suspend fun register(nsd: NsdManager, name: String, port: Int): NsdManager.RegistrationListener? {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE
            setPort(port)
        }
        return withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val listener = object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(this)
                    }

                    override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

                    override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                }
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }
    }

    private fun discover(nsd: NsdManager) = callbackFlow {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                trySend(serviceInfo)
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        awaitClose { runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(nsd: NsdManager, found: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { cont ->
            nsd.resolveService(
                found,
                object : NsdManager.ResolveListener {
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(serviceInfo)
                    }

                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }

    /** Wi-Fi syncs are quiet (constitution II): no pages and no tiles, only the lists catching up. */
    private val quietReader = object : ReaderHost {
        override fun peerFound(name: String, tiles: List<TileFace>?) = Unit

        override fun myAnswer(): Boolean? = null
    }

    private val quietCard = object : CardHost {
        override fun invite(fromName: String, preview: InvitePreview, tiles: List<TileFace>?) = Unit

        override fun answer(): Answer? = null

        override fun finished(outcome: CardOutcome) = Unit
    }

    fun close() = scope.cancel()

    private companion object {
        const val SERVICE_TYPE = "_duenorth._tcp"
        const val SERVICE_PREFIX = "dn-"
        const val RESOLVE_TIMEOUT_MS = 5_000L
        const val CONNECT_TIMEOUT_MS = 3_000
        const val IO_TIMEOUT_MS = 15_000
        const val RECENT_MS = 60_000L
    }
}
