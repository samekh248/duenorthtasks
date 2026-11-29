package app.duenorth.tasks.ui.share

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.duenorth.tasks.data.repo.TaskRepository
import app.duenorth.tasks.design.components.MetroButton
import app.duenorth.tasks.design.components.MetroProgressDots
import app.duenorth.tasks.design.components.MetroRadio
import app.duenorth.tasks.design.components.MetroTextField
import app.duenorth.tasks.design.theme.MetroDimens
import app.duenorth.tasks.share.GroupStanding
import app.duenorth.tasks.share.ShareGroups
import app.duenorth.tasks.share.ShareIdentity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A group to pick, as the group step shows it. */
@Immutable
data class GroupOption(val id: String, val name: String, val caption: String)

@Immutable
data class GroupStepState(
    /** Null while loading. */
    val standing: GroupStanding? = null,
    val options: List<GroupOption> = emptyList(),
    val listTitle: String = "",
    val saving: Boolean = false,
    val error: String? = null
)

/** Spec 013: puts a list in a group before it's shared, or from its sharing page. */
@HiltViewModel
class GroupStepViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val groups: ShareGroups,
    private val identity: ShareIdentity,
    tasks: TaskRepository
) : ViewModel() {
    val savedName: String? get() = identity.name

    fun saveName(name: String) {
        identity.name = name
    }

    private val listId: String? =
        (savedState.get<String>("list") ?: savedState.get<String>("id"))?.takeIf { it.isNotBlank() }
    private val inner = MutableStateFlow(GroupStepState())

    val state: StateFlow<GroupStepState> = inner.asStateFlow()

    val listTitle: StateFlow<String> =
        (listId?.let { id -> tasks.list(id).map { it?.title.orEmpty() } } ?: MutableStateFlow(""))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    init {
        reload()
    }

    private fun reload() {
        val id = listId ?: run {
            inner.value = GroupStepState(GroupStanding.OnItsOwn)
            return
        }
        viewModelScope.launch {
            val standing = groups.standing(id)
            val options = groups.groups().map { g ->
                val n = g.lists.size
                GroupOption(
                    g.tag.id,
                    g.tag.name,
                    "$n ${if (n == 1) "list" else "lists"} · " + g.members.values.joinToString(", ")
                )
            }
            inner.value = GroupStepState(standing, options)
        }
    }

    /** [existing] by id, or a new group called [newName]. */
    fun choose(existing: String?, newName: String, then: () -> Unit) {
        val id = listId ?: return
        inner.value = inner.value.copy(saving = true, error = null)
        viewModelScope.launch {
            val tag = existing?.let { e -> groups.groups().firstOrNull { it.tag.id == e }?.tag }
            val ok = runCatching { groups.putIn(id, tag, newName) }
            if (ok.isSuccess) {
                inner.value = inner.value.copy(saving = false)
                reload()
                then()
            } else {
                inner.value = inner.value.copy(saving = false, error = ok.exceptionOrNull()?.message)
            }
        }
    }
}

/**
 * Shows [content] once the list is in a group (or shared on its own from before); until then,
 * asks which group it goes in. Used by "share by tap" and "share by code".
 */
@Composable
fun GroupGate(
    title: String,
    overline: String,
    content: @Composable () -> Unit,
    viewModel: GroupStepViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listTitle by viewModel.listTitle.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf(viewModel.savedName.orEmpty()) }
    var named by rememberSaveable { mutableStateOf(viewModel.savedName != null) }
    val standing = state.standing
    when {
        standing == null -> TapPage(title, overline) { MetroProgressDots(Modifier.padding(vertical = 8.dp)) }
        // The name goes in the group's roster, so it comes first.
        standing == GroupStanding.NeedsGroup && !named -> TapPage(title, overline) {
            NameStep(name, { name = it }) {
                viewModel.saveName(name)
                named = true
            }
        }
        standing == GroupStanding.NeedsGroup -> TapPage(title, overline) {
            GroupStep(state.copy(listTitle = listTitle), next = "next", onChoose = { existing, groupName ->
                viewModel.choose(existing, groupName) {}
            })
        }
        else -> content()
    }
}

/** "put in a group" from a list's sharing page (spec 013 FR-1310). */
@Composable
fun GroupScreen(onDone: () -> Unit, viewModel: GroupStepViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listTitle by viewModel.listTitle.collectAsStateWithLifecycle()
    TapPage("put in a group", "DUE NORTH · ${listTitle.uppercase()}") {
        when (state.standing) {
            null -> MetroProgressDots(Modifier.padding(vertical = 8.dp))
            GroupStanding.NeedsGroup -> GroupStep(
                state.copy(listTitle = listTitle),
                next = "put it there",
                onChoose = { existing, name -> viewModel.choose(existing, name, onDone) }
            )
            is GroupStanding.InGroup -> {
                Big("“$listTitle” is in ${(state.standing as GroupStanding.InGroup).tag.name}.")
                Spacer(Modifier.height(MetroDimens.Grid))
                MetroButton("done", onDone)
            }
            GroupStanding.OnItsOwn -> {
                Big("Only the person who shared “$listTitle” can put it in a group.")
                Spacer(Modifier.height(MetroDimens.Grid))
                MetroButton("done", onDone)
            }
        }
    }
}

/** Pick a group for the list: one of this phone's groups, or a new one. */
@Composable
fun GroupStep(state: GroupStepState, next: String, onChoose: (existing: String?, newName: String) -> Unit) {
    var picked by rememberSaveable { mutableStateOf(state.options.firstOrNull()?.id) }
    var name by rememberSaveable { mutableStateOf("") }
    Big("Which group is “${state.listTitle}” for?")
    Note(
        "A group is a set of people who share several lists. Everyone in it gets every list in it, " +
            "and lists you add later reach them by themselves."
    )
    state.options.forEach { g ->
        MetroRadio(
            picked == g.id,
            { picked = g.id },
            g.name,
            caption = g.caption
        )
    }
    MetroRadio(picked == null, { picked = null }, "new group", caption = "you choose who's in it as you share")
    if (picked == null) {
        MetroTextField(
            name,
            { name = it },
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            placeholder = "family, work, book club…"
        )
    }
    state.error?.let { Note(it) }
    Spacer(Modifier.height(MetroDimens.Grid))
    MetroButton(
        next,
        { onChoose(picked, name) },
        enabled = !state.saving && (picked != null || name.isNotBlank()),
        primary = true
    )
}
