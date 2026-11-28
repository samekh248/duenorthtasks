package app.duenorth.tasks.ui.share

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.duenorth.tasks.data.repo.RoomShareStore
import app.duenorth.tasks.data.repo.TaskRepository
import app.duenorth.tasks.share.CodePairing
import app.duenorth.tasks.share.CodeState
import app.duenorth.tasks.share.Roster
import app.duenorth.tasks.share.ScanState
import app.duenorth.tasks.share.ShareEngine
import app.duenorth.tasks.share.ShareIdentity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** "share by code" for the `list` argument. */
@HiltViewModel
class CodeShareViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val pairing: CodePairing,
    private val identity: ShareIdentity,
    tasks: TaskRepository
) : ViewModel() {
    val listId: String = checkNotNull(savedState["list"]) { "share by code needs a list" }

    val state: StateFlow<CodeState> = pairing.code

    val listTitle: StateFlow<String> = tasks.list(listId).map { it?.title.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    val savedName: String? get() = identity.name

    fun saveName(name: String) {
        identity.name = name
    }

    fun start() = pairing.start(listId)

    fun stop() = pairing.stop()

    fun answer(yes: Boolean) = pairing.answer(yes)
}

/** "scan code". */
@HiltViewModel
class ScanViewModel @Inject constructor(private val pairing: CodePairing, private val identity: ShareIdentity) :
    ViewModel() {
    val state: StateFlow<ScanState> = pairing.scan

    val savedName: String? get() = identity.name

    fun saveName(name: String) {
        identity.name = name
    }

    fun scanned(text: String) = pairing.scanned(text)

    fun reset() = pairing.resetScan()
}

@Immutable
data class PairedPhone(
    val id: String,
    val name: String,
    /** The shared lists (groups) both phones are in. */
    val groups: List<String>,
    /** Of those, the ones this phone started: unpairing takes them out of these. */
    val startedByMe: List<String>,
    /** When the two last synced, by tap, code or Wi-Fi (millis). */
    val lastSync: Long?
)

@Immutable
data class PairGroup(val id: String, val title: String, val lists: List<String>, val members: List<String>)

@Immutable
data class PairedPhonesState(val phones: List<PairedPhone> = emptyList(), val groups: List<PairGroup> = emptyList())

/** spec 013 US3: the paired phones and the groups (shared lists) this phone is in. */
@HiltViewModel
class PairedPhonesViewModel @Inject constructor(
    private val store: RoomShareStore,
    private val identity: ShareIdentity
) : ViewModel() {
    private val engine by lazy { ShareEngine(store, identity.get()) }
    private val tick = MutableStateFlow(0)

    val state: StateFlow<PairedPhonesState> =
        combine(store.observePeers(), store.observeSharedLists(), tick) { peers, lists, _ -> peers to lists }
            .map { (peers, lists) ->
                val me = identity.get().id
                val groups = lists.filter { !it.left }.map { shared ->
                    val roster = engine.roster(shared.listId)
                    val title = store.read(shared.listId)?.title ?: "a list"
                    Triple(shared.listId, title, roster)
                }
                fun nameOf(id: String) = if (id ==
                    me
                ) {
                    "you"
                } else {
                    groups.firstNotNullOfOrNull { it.third.name(id) } ?: "someone"
                }
                // Real groups (spec 013), then lists shared on their own before groups, each its own group.
                val real = engine.groups()
                val grouped = real.flatMap { it.lists }.toSet()
                val pairGroups = real.map { g ->
                    PairGroup(
                        g.tag.id,
                        g.tag.name,
                        g.lists.map { id -> groups.firstOrNull { it.first == id }?.second ?: "a list" },
                        g.members.keys.map(::nameOf)
                    )
                } + groups.filter { it.first !in grouped }.map { (id, title, roster) ->
                    PairGroup(id, title, listOf(title), roster.members.map(::nameOf))
                }
                PairedPhonesState(
                    phones = peers.map { peer ->
                        val theirs = groups.filter { peer.id in it.third.members }
                        PairedPhone(
                            id = peer.id,
                            name = peer.name.ifBlank { "a phone" },
                            groups = pairGroups.filter { g ->
                                peer.id in
                                    real.firstOrNull { it.tag.id == g.id }?.members.orEmpty() ||
                                    theirs.any { it.first == g.id }
                            }
                                .map { it.title },
                            startedByMe = theirs.filter { it.third.owner == me }.map { it.second },
                            lastSync = peer.lastTapAt
                        )
                    }.sortedBy { it.name.lowercase() },
                    groups = pairGroups.map { g ->
                        g.copy(members = g.members.sortedWith(compareBy({ it != "you" }, { it.lowercase() })))
                    }.sortedBy { it.title.lowercase() }
                )
            }
            .flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PairedPhonesState())

    fun unpair(peerId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { engine.unpair(peerId) }
            tick.value++
        }
    }
}
