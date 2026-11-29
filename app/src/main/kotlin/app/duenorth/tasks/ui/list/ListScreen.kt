package app.duenorth.tasks.ui.list

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.duenorth.tasks.design.components.AppBarButton
import app.duenorth.tasks.design.components.AppBarMenuItem
import app.duenorth.tasks.design.components.ContextMenuItem
import app.duenorth.tasks.design.components.GroupPosition
import app.duenorth.tasks.design.components.MetroAppBar
import app.duenorth.tasks.design.components.MetroDialog
import app.duenorth.tasks.design.components.MetroIcon
import app.duenorth.tasks.design.components.MetroIconGlyph
import app.duenorth.tasks.design.components.MetroInputDialog
import app.duenorth.tasks.design.components.MetroPickerDialog
import app.duenorth.tasks.design.components.MetroQuickAddField
import app.duenorth.tasks.design.components.MetroReorderList
import app.duenorth.tasks.design.components.MetroTaskPlaceholders
import app.duenorth.tasks.design.components.MetroText
import app.duenorth.tasks.design.motion.metroTilt
import app.duenorth.tasks.design.motion.rememberContinuumState
import app.duenorth.tasks.design.theme.ListAccent
import app.duenorth.tasks.design.theme.MetroDimens
import app.duenorth.tasks.design.theme.MetroTheme
import app.duenorth.tasks.design.theme.listAccent
import app.duenorth.tasks.ui.common.GroupHeader
import app.duenorth.tasks.ui.common.ListSharing
import app.duenorth.tasks.ui.common.OrderNoteDialog
import app.duenorth.tasks.ui.common.PageHeader
import app.duenorth.tasks.ui.common.ReorderFooter
import app.duenorth.tasks.ui.common.ReorderHint
import app.duenorth.tasks.ui.common.ReorderRow
import app.duenorth.tasks.ui.common.TaskRow
import app.duenorth.tasks.ui.common.TaskRowUi
import app.duenorth.tasks.ui.common.clearCompletedMessage
import app.duenorth.tasks.ui.common.deleteListMessage
import app.duenorth.tasks.ui.common.deleteListTitle
import app.duenorth.tasks.ui.common.frozen
import app.duenorth.tasks.ui.common.importanceItem
import app.duenorth.tasks.ui.common.rememberTouchHold
import app.duenorth.tasks.ui.common.touchHold
import app.duenorth.tasks.ui.home.EmptyNote
import app.duenorth.tasks.ui.home.TemplatePicker
import kotlinx.coroutines.launch

/** One list (contracts/ui-screens.md "List page"): header, open tasks, collapsible "completed". */
@Composable
fun ListScreen(
    onOpenTask: (String) -> Unit,
    onClosed: () -> Unit,
    onShade: (String) -> Unit = {},
    onInfo: (String) -> Unit = {},
    onTemplates: TemplateLinks = TemplateLinks(),
    /** "edit" on a task's menu: its page with the title and details open for typing. */
    onEditTask: (String) -> Unit = onOpenTask,
    onSettings: () -> Unit = {},
    onTap: TapLinks = TapLinks(),
    viewModel: ListViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.exists) { if (!state.exists) onClosed() }
    ListContent(state, viewModel, onOpenTask, onShade, onInfo, onTemplates, onEditTask, onSettings, onTap)
}

/** Share by tap's menu items (spec 011); a null one is hidden. */
class TapLinks(
    val shareByTap: (() -> Unit)? = null,
    val tapSync: (() -> Unit)? = null,
    /** "share by code" (spec 013): a QR code, then Wi-Fi. */
    val shareByCode: (() -> Unit)? = null
)

/** Where "make template" leads: the new template's editor (spec 004 US3). */
class TemplateLinks(val openListTemplate: (String) -> Unit = {}, val openTemplateTask: (String) -> Unit = {})

/** The whole page, check boxes and captions included, uses the list's shade of the accent. */
@Composable
fun ListContent(
    state: ListUiState,
    viewModel: ListViewModel,
    onOpenTask: (String) -> Unit,
    onShade: (String) -> Unit = {},
    onInfo: (String) -> Unit = {},
    onTemplates: TemplateLinks = TemplateLinks(),
    onEditTask: (String) -> Unit = onOpenTask,
    onSettings: () -> Unit = {},
    onTap: TapLinks = TapLinks()
) {
    ListAccent(viewModel.listId) {
        if (state.reordering) {
            ReorderTasksPage(
                state,
                viewModel
            )
        } else {
            ListPage(state, viewModel, onOpenTask, onEditTask, onShade, onInfo, onTemplates, onSettings, onTap)
        }
        // "This phone only" has no service to explain (spec 010).
        if (state.orderNote &&
            state.serviceName.isNotEmpty()
        ) {
            OrderNoteDialog(state.serviceName, viewModel::dismissOrderNote)
        }
    }
}

/** Reorder mode (specs/003-reordering US1): open tasks only, with grippers; done or back ends it. */
@Composable
private fun ReorderTasksPage(state: ListUiState, viewModel: ListViewModel) {
    BackHandler(onBack = viewModel::endReorder)
    LifecycleStartEffect(viewModel) {
        viewModel.holdForReorder(true)
        onStopOrDispose { viewModel.holdForReorder(false) }
    }
    Column(Modifier.fillMaxSize().background(MetroTheme.colors.background)) {
        Column(Modifier.weight(1f).statusBarsPadding()) {
            PageHeader(state.title)
            MetroReorderList(
                items = state.open,
                key = { it.id },
                onMove = viewModel::reorder,
                modifier = Modifier.fillMaxSize().testTag("reorder-tasks"),
                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                initialKey = state.reorderFrom,
                headerItems = 1,
                header = { item(key = "hint", contentType = "hint") { ReorderHint("drag a task to move it") } },
                footer = {
                    if (state.completed.isNotEmpty()) {
                        item(key = "footer", contentType = "footer") {
                            ReorderFooter("completed tasks stay where they are")
                        }
                    }
                }
            ) { task ->
                ReorderRow(
                    title = task.title,
                    caption = task.caption,
                    captionColor = if (task.overdue) MetroTheme.colors.overdue else listAccent(task.listId).text
                )
            }
        }
        MetroAppBar(buttons = listOf(AppBarButton(MetroIcon.Check, "done", onClick = viewModel::endReorder)))
    }
}

@Composable
private fun ListPage(
    state: ListUiState,
    viewModel: ListViewModel,
    onOpenTask: (String) -> Unit,
    onEditTask: (String) -> Unit,
    onShade: (String) -> Unit,
    onInfo: (String) -> Unit,
    onTemplates: TemplateLinks,
    onSettings: () -> Unit,
    onTap: TapLinks
) {
    val scope = rememberCoroutineScope()
    val continuum = rememberContinuumState()
    val addFocus = remember { FocusRequester() }
    val draft = rememberTextFieldState()
    var sorting by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var clearing by rememberSaveable { mutableStateOf(false) }
    var moving by remember { mutableStateOf<TaskRowUi?>(null) }
    val listState = rememberLazyListState()
    val hold = rememberTouchHold(listState, viewModel::holdSync)
    val open = hold.frozen(state.open, state.added)
    val completed = hold.frozen(state.completed)
    val layers = MetroTheme.style.layers

    val openTask: (String) -> Unit = { id ->
        scope.launch {
            continuum.flyOut(id)
            onOpenTask(id)
        }
    }
    val row: @Composable (TaskRowUi, GroupPosition, Boolean, Modifier) -> Unit = { task, position, putAway, modifier ->
        TaskRow(
            row = task,
            onToggle = { viewModel.setCompleted(task.id, it) },
            onOpen = { openTask(task.id) },
            // The one task menu order (open, organize, share, delete last), the same as on home.
            menuItems = listOfNotNull(
                ContextMenuItem("edit", MetroIcon.Edit) { onEditTask(task.id) },
                ContextMenuItem("reorder", MetroIcon.Reorder) { viewModel.startReorder(task.id) }
                    .takeIf { !task.completed },
                ContextMenuItem("move to list", MetroIcon.Move) { moving = task },
                importanceItem(state.importance, task) { viewModel.setImportant(task.id, it) },
                ContextMenuItem("make template") {
                    viewModel.saveTaskAsTemplate(task.id, onTemplates.openTemplateTask)
                },
                ContextMenuItem("delete", MetroIcon.Delete) { viewModel.deleteTask(task.id) }
            ),
            continuum = continuum,
            modifier = modifier,
            position = position,
            putAway = putAway,
            showList = false
        )
    }

    Column(Modifier.fillMaxSize().background(MetroTheme.colors.background).imePadding()) {
        Column(Modifier.weight(1f).statusBarsPadding()) {
            PageHeader(state.title)
            if (state.sharing.isShared) SharedLine(state.sharing) { onInfo(viewModel.listId) }
            LazyColumn(
                Modifier.fillMaxSize().touchHold(hold).testTag("list"),
                state = listState,
                contentPadding = PaddingValues(start = MetroDimens.Gutter, top = 8.dp, bottom = 24.dp)
            ) {
                item(key = "add", contentType = "add") {
                    MetroQuickAddField(
                        placeholder = "add a task",
                        onAdd = viewModel::addTask,
                        modifier = Modifier.padding(end = MetroDimens.Gutter, bottom = 4.dp).focusRequester(addFocus),
                        state = draft
                    )
                    if (draft.text.isEmpty()) {
                        Column(Modifier.padding(end = MetroDimens.Gutter)) {
                            TemplatePicker(state.taskTemplates, onUse = viewModel::addFromTemplate)
                        }
                    }
                }
                if (state.loading) {
                    item(key = "loading") { MetroTaskPlaceholders() }
                    return@LazyColumn
                }
                if (open.isEmpty()) {
                    item(key = "empty") { EmptyNote("nothing to do here") }
                }
                itemsIndexed(open, key = { _, task -> task.id }, contentType = { _, _ -> "task" }) { index, task ->
                    row(task, GroupPosition.of(index, open.size), false, Modifier.animateItem())
                }
                if (completed.isNotEmpty()) {
                    item(key = "completed", contentType = "header") {
                        GroupHeader(
                            "completed",
                            Modifier.animateItem(),
                            count = completed.size,
                            expanded = state.completedExpanded,
                            putAway = true,
                            onClick = viewModel::toggleCompletedGroup
                        )
                    }
                    if (state.completedExpanded) {
                        itemsIndexed(completed, key = { _, task ->
                            task.id
                        }, contentType = { _, _ -> "task" }) { index, task ->
                            // Under frost the header is the top of the card the completed tasks share.
                            val position = when {
                                !layers -> GroupPosition.of(index, completed.size)
                                index == completed.lastIndex -> GroupPosition.Last
                                else -> GroupPosition.Middle
                            }
                            row(task, position, true, Modifier.animateItem())
                        }
                    }
                }
            }
        }
        MetroAppBar(
            // Due North Budget's object page: add first, its verbs on the bar (captions the noun alone),
            // the rest in the menu, then settings under a rule, and delete last in the accent.
            buttons = listOf(
                AppBarButton(MetroIcon.Add, "add task", caption = "task") { addFocus.requestFocus() },
                AppBarButton(MetroIcon.Reorder, "reorder", enabled = state.open.size > 1) { viewModel.startReorder() },
                AppBarButton(MetroIcon.Sort, "sort") { sorting = true },
                AppBarButton(MetroIcon.People, "sharing") { onInfo(viewModel.listId) }
            ),
            // Only the owner can rename or delete a shared list (spec 002 FR-120).
            menuItems = listOfNotNull(
                AppBarMenuItem("rename list") { renaming = true }.takeIf { state.sharing.canManage },
                AppBarMenuItem(if (state.pinned) "unpin from home" else "pin to home") {
                    viewModel.setPinned(!state.pinned)
                },
                AppBarMenuItem("list shade") { onShade(viewModel.listId) },
                AppBarMenuItem("make template") { viewModel.saveAsTemplate(onTemplates.openListTemplate) },
                AppBarMenuItem("clear completed") { clearing = true }.takeIf { state.completed.isNotEmpty() },
                onTap.tapSync?.let { AppBarMenuItem("tap to sync", onClick = it) },
                onTap.shareByTap?.let { AppBarMenuItem("share by tap", onClick = it) },
                onTap.shareByCode?.let { AppBarMenuItem("share by code", onClick = it) },
                AppBarMenuItem("settings", rule = true, onClick = onSettings),
                AppBarMenuItem("delete list", destructive = true) { deleting = true }.takeIf { state.sharing.canManage }
            )
        )
    }

    if (sorting) {
        MetroPickerDialog(
            title = "sort by",
            options = ListSort.entries,
            selected = state.sort,
            label = { it.label },
            onPick = {
                viewModel.setSort(it)
                sorting = false
            },
            onDismiss = { sorting = false }
        )
    }
    if (renaming) {
        MetroInputDialog(
            title = "rename list",
            initialValue = state.title,
            confirmLabel = "rename",
            onConfirm = {
                viewModel.rename(it)
                renaming = false
            },
            onDismiss = { renaming = false }
        )
    }
    if (deleting) {
        MetroDialog(
            title = deleteListTitle(state.title, state.sharing),
            message = deleteListMessage(state.title, state.open.size, state.sharing, state.serviceName),
            confirmLabel = "delete",
            onConfirm = {
                deleting = false
                viewModel.delete()
            },
            onDismiss = { deleting = false }
        )
    }
    if (clearing) {
        MetroDialog(
            title = "clear completed?",
            message = clearCompletedMessage(state.completed.size, state.sharing, state.serviceName),
            confirmLabel = "clear",
            onConfirm = {
                clearing = false
                viewModel.clearCompleted()
            },
            onDismiss = { clearing = false }
        )
    }
    moving?.let { task ->
        MetroPickerDialog(
            title = "move to list",
            options = state.lists,
            selected = state.lists.firstOrNull { it.id == task.listId },
            label = { it.title },
            onPick = {
                viewModel.moveTask(task.id, it.id)
                moving = null
            },
            onDismiss = { moving = null }
        )
    }
}

/** "shared with you · details" under the title, in the list's shade; opens the sharing page. */
@Composable
private fun SharedLine(sharing: ListSharing, onClick: () -> Unit) {
    Row(
        Modifier
            .padding(start = MetroDimens.Gutter, end = MetroDimens.Gutter)
            .heightIn(min = MetroDimens.TouchTarget)
            .metroTilt()
            .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick)
            .testTag("shared line"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        MetroIconGlyph(MetroIcon.People, color = MetroTheme.accent.text, size = 20.dp)
        MetroText("${sharing.caption} · details", MetroTheme.typography.body, color = MetroTheme.accent.text)
    }
}
