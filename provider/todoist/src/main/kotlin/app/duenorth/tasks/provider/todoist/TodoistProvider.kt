package app.duenorth.tasks.provider.todoist

import android.content.Context
import app.duenorth.tasks.provider.api.AccountInfo
import app.duenorth.tasks.provider.api.BulkDelete
import app.duenorth.tasks.provider.api.ListPatch
import app.duenorth.tasks.provider.api.Patch
import app.duenorth.tasks.provider.api.ProviderCapabilities
import app.duenorth.tasks.provider.api.ProviderError
import app.duenorth.tasks.provider.api.ProviderKind
import app.duenorth.tasks.provider.api.RemoteList
import app.duenorth.tasks.provider.api.RemoteTask
import app.duenorth.tasks.provider.api.SignInHost
import app.duenorth.tasks.provider.api.StepPatch
import app.duenorth.tasks.provider.api.TaskChangePage
import app.duenorth.tasks.provider.api.TaskDraft
import app.duenorth.tasks.provider.api.TaskPatch
import app.duenorth.tasks.provider.api.TaskProvider
import app.duenorth.tasks.provider.todoist.api.Command
import app.duenorth.tasks.provider.todoist.api.SyncResponse
import app.duenorth.tasks.provider.todoist.api.TodoistApi
import app.duenorth.tasks.provider.todoist.api.checkCommands
import app.duenorth.tasks.provider.todoist.auth.AndroidTodoistAuth
import app.duenorth.tasks.provider.todoist.auth.TodoistAuth
import app.duenorth.tasks.provider.todoist.auth.TodoistConfig
import app.duenorth.tasks.provider.todoist.mirror.FileMirrorStore
import app.duenorth.tasks.provider.todoist.mirror.MirrorItem
import app.duenorth.tasks.provider.todoist.mirror.MirrorProject
import app.duenorth.tasks.provider.todoist.mirror.MirrorState
import app.duenorth.tasks.provider.todoist.mirror.MirrorStore
import java.io.File
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * [TaskProvider] for Todoist, through its unified API v1 sync endpoint (specs/013-todoist-provider).
 *
 * - Projects are lists; the Inbox is the default list. Sections are not shown: their tasks sit in
 *   the list after the tasks outside any section.
 * - Subtasks are steps. Todoist nests subtasks deeper than the app does, so every subtask under a
 *   task, at any depth, is one of its steps, in Todoist's order.
 * - The star is Todoist's top priority (P1). Clearing the star sets normal priority.
 * - Every read and write goes through one sync request, whose answer is merged into the
 *   provider's own copy of the account ([MirrorState]). A list's change cursor is the version of
 *   that copy, so one Todoist sync serves every list.
 * - Completing a recurring task moves it to its next date, as it does in Todoist.
 */
class TodoistProvider internal constructor(
    private val api: TodoistApi,
    private val auth: TodoistAuth,
    private val store: MirrorStore,
    private val clock: Clock = Clock.systemUTC(),
    /** A copy refreshed this recently is fresh enough for the next list in the same sync. */
    private val reuseMillis: Long = REUSE_MILLIS
) : TaskProvider {
    override val kind = ProviderKind.TODOIST
    override val capabilities = ProviderCapabilities(importance = true, manualOrder = true, dueTime = false)

    private val mutex = Mutex()
    private var cached: MirrorState? = null
    private var refreshedAt: Long? = null

    override suspend fun signIn(host: SignInHost): AccountInfo {
        auth.authorize(host)
        return mutex.withLock {
            reset()
            val response = api.sync(MirrorState.FULL_SYNC, listOf("user") + RESOURCES)
            commit(MirrorState().merge(response, clock.millis()))
            val user = response.user ?: throw ProviderError.Transient("Todoist sent no account details")
            AccountInfo(
                id = user.id,
                displayName = user.fullName?.ifBlank {
                    null
                } ?: user.email ?: "Todoist",
                email = user.email
            )
        }
    }

    override suspend fun signOut() {
        mutex.withLock { reset() }
        auth.signOut()
    }

    // Lists

    override suspend fun getLists(): List<RemoteList> = fresh().projects.values.sortedWith(
        compareByDescending<MirrorProject> {
            it.inbox
        }.thenBy { it.childOrder }
    ).map { it.toRemote() }

    override suspend fun createList(title: String): RemoteList {
        val temp = tempId()
        val (response, state) = write(
            listOf(
                Command(
                    "project_add",
                    buildJsonObject {
                        put("name", title)
                    },
                    tempId = temp
                )
            )
        )
        val id =
            response.tempIdMapping[temp] ?: throw ProviderError.Transient("Todoist didn't say what it named the list")
        return list(state, id)
    }

    override suspend fun updateList(id: String, patch: ListPatch): RemoteList {
        val title = patch.title ?: return list(fresh(), id)
        val (_, state) = write(
            listOf(
                Command(
                    "project_update",
                    buildJsonObject {
                        put("id", id)
                        put("name", title)
                    }
                )
            )
        )
        return list(state, id)
    }

    override suspend fun deleteList(id: String) {
        write(listOf(Command("project_delete", buildJsonObject { put("id", id) })))
    }

    private suspend fun list(state: MirrorState, id: String): RemoteList {
        val project = state.projects[id] ?: refresh().projects[id] ?: throw ProviderError.NotFound(id)
        return project.toRemote()
    }

    // Tasks

    override suspend fun getTaskChanges(listId: String, cursor: String?): TaskChangePage {
        val state = fresh()
        val next = CURSOR_PREFIX + state.epoch + ":" + state.version
        if (cursor == null) {
            return TaskChangePage(state.tasksIn(listId).map { state.remote(it) }, emptyList(), next, hasMore = false)
        }
        val (epoch, version) = parseCursor(listId, cursor)
        if (!state.accepts(epoch, version)) throw ProviderError.CursorExpired(listId)
        return TaskChangePage(
            changed = state.changedIn(listId, version).map { state.remote(it) },
            deletedIds = state.departedFrom(listId, version),
            nextCursor = next,
            hasMore = false
        )
    }

    override suspend fun getOpenTasks(listId: String): List<RemoteTask> {
        val state = fresh()
        return state.tasksIn(listId).filterNot { it.checked }.map { state.remote(it) }
    }

    override suspend fun createTask(listId: String, draft: TaskDraft): RemoteTask {
        val temp = tempId()
        val commands = mutableListOf(
            Command(
                "item_add",
                buildJsonObject {
                    put("content", draft.title)
                    put("project_id", listId)
                    draft.notes?.let { put("description", it) }
                    draft.dueDate?.let { put("due", dueObject(it)) }
                    if (draft.important) put("priority", PRIORITY_IMPORTANT)
                },
                tempId = temp
            )
        )
        draft.steps.forEachIndexed { index, step ->
            val stepTemp = tempId()
            commands += addStep(listId, temp, step.title, order = index + 1, stepTemp)
            if (step.done) commands += Command("item_close", buildJsonObject { put("id", stepTemp) }, target = stepTemp)
        }
        val (response, state) = write(commands)
        val id =
            response.tempIdMapping[temp] ?: throw ProviderError.Transient("Todoist didn't say what it named the task")
        return task(state, id)
    }

    override suspend fun updateTask(listId: String, id: String, patch: TaskPatch): RemoteTask {
        val before = fresh()
        val commands = mutableListOf<Command>()
        val fields = buildJsonObject {
            put("id", id)
            patch.title?.let { put("content", it) }
            patch.notes?.let { put("description", if (it is Patch.Set) it.value else "") }
            patch.dueDate?.let { put("due", if (it is Patch.Set) dueObject(it.value) else noDue) }
            patch.important?.let { put("priority", if (it) PRIORITY_IMPORTANT else PRIORITY_NORMAL) }
        }
        if (fields.size > 1) commands += Command("item_update", fields)
        patch.completed?.let { done -> commands += Command(if (done) "item_close" else "item_uncomplete", idArgs(id)) }
        patch.steps?.let { commands += stepCommands(before, listId, id, it) }

        val state = if (commands.isEmpty()) {
            before
        } else {
            write(commands) { command, error ->
                // A step already gone is as good as removed.
                command.type == "item_delete" && command.target != id && error is ProviderError.NotFound
            }.second
        }
        return task(state, id)
    }

    override suspend fun moveTask(listId: String, id: String, afterId: String?) {
        val state = fresh()
        val siblings = state.tasksIn(listId).map { it.id }
        reorder(siblings, id, afterId)?.let { write(listOf(it)) }
    }

    override suspend fun deleteTask(listId: String, id: String) {
        write(listOf(Command("item_delete", idArgs(id))))
    }

    /** Up to [BATCH] deletes per request, so "clear completed" takes a request or two. */
    override suspend fun deleteTasks(listId: String, ids: List<String>): BulkDelete {
        val deleted = mutableSetOf<String>()
        val refused = mutableSetOf<String>()
        for (chunk in ids.chunked(BATCH)) {
            val commands = chunk.map { Command("item_delete", idArgs(it)) }
            try {
                write(commands) { command, error ->
                    when (error) {
                        is ProviderError.NotFound -> true
                        is ProviderError.NotAllowed -> {
                            refused += command.target
                            true
                        }
                        else -> false
                    }
                }
            } catch (e: ProviderError) {
                return BulkDelete(deleted, refused, e)
            }
            deleted += chunk - refused
        }
        return BulkDelete(deleted, refused)
    }

    // Steps

    private fun stepCommands(
        state: MirrorState,
        listId: String,
        taskId: String,
        patches: List<StepPatch>
    ): List<Command> {
        val commands = mutableListOf<Command>()
        var order = state.childrenOf(taskId).maxOfOrNull { it.childOrder } ?: 0
        var children = state.childrenOf(taskId).map { it.id }
        for (patch in patches) {
            when (patch) {
                is StepPatch.Add -> {
                    val temp = tempId()
                    commands += addStep(listId, taskId, patch.title, order = ++order, temp)
                    if (patch.done) commands += Command("item_close", idArgs(temp), target = temp)
                    children = children + temp
                }
                is StepPatch.Update -> {
                    patch.title?.let {
                        commands += Command(
                            "item_update",
                            buildJsonObject {
                                put("id", patch.id)
                                put("content", it)
                            }
                        )
                    }
                    patch.done?.let { done ->
                        commands +=
                            Command(if (done) "item_close" else "item_uncomplete", idArgs(patch.id))
                    }
                }
                is StepPatch.Remove -> {
                    commands += Command("item_delete", idArgs(patch.id))
                    children = children - patch.id
                }
                is StepPatch.Move -> {
                    // Only direct subtasks have an order of their own to change.
                    if (patch.id in children) {
                        reorder(children, patch.id, patch.afterId)?.let { commands += it }
                        children = moved(children, patch.id, patch.afterId)
                    }
                }
            }
        }
        return commands
    }

    private fun addStep(listId: String, parent: String, title: String, order: Int, temp: String) = Command(
        "item_add",
        buildJsonObject {
            put("content", title)
            put("project_id", listId)
            put("parent_id", parent)
            put("child_order", order)
        },
        tempId = temp
    )

    /** An `item_reorder` that puts [id] right after [afterId] (first when null) among [siblings]. */
    private fun reorder(siblings: List<String>, id: String, afterId: String?): Command? {
        if (id !in siblings) return null
        val order = moved(siblings, id, afterId).filterNot { it.startsWith(TEMP) }
        val items = buildJsonArray {
            order.forEachIndexed { index, sibling ->
                add(
                    buildJsonObject {
                        put("id", sibling)
                        put("child_order", index + 1)
                    }
                )
            }
        }
        return Command("item_reorder", buildJsonObject { put("items", items) }, target = id)
    }

    private fun moved(siblings: List<String>, id: String, afterId: String?): List<String> {
        val rest = siblings - id
        val at = afterId?.let { rest.indexOf(it) + 1 } ?: 0
        return rest.toMutableList().apply { add(at.coerceIn(0, size), id) }
    }

    // The copy of the account

    private suspend fun task(state: MirrorState, id: String): RemoteTask {
        state.items[id]?.takeIf(state::isTopLevel)?.let { return state.remote(it) }
        // Not in the write's answer: read once more before calling it gone.
        val again = refresh()
        again.items[id]?.takeIf(again::isTopLevel)?.let { return again.remote(it) }
        throw ProviderError.NotFound(id)
    }

    private fun MirrorState.remote(item: MirrorItem): RemoteTask = item.toRemote(stepsOf(item.id))

    /** The copy, brought up to date unless that was done a moment ago. */
    private suspend fun fresh(): MirrorState = mutex.withLock {
        val state = load()
        val last = refreshedAt
        if (last != null && clock.millis() - last < reuseMillis) state else pull(state)
    }

    private suspend fun refresh(): MirrorState = mutex.withLock { pull(load()) }

    private suspend fun pull(state: MirrorState): MirrorState =
        commit(state.merge(api.sync(state.syncToken, RESOURCES), clock.millis()))

    /** Sends [commands] and reads what changed in the same request. */
    private suspend fun write(
        commands: List<Command>,
        ignore: (Command, ProviderError) -> Boolean = { _, _ -> false }
    ): Pair<SyncResponse, MirrorState> = mutex.withLock {
        val state = load()
        val response = api.sync(state.syncToken, RESOURCES, commands)
        val next = commit(state.merge(response, clock.millis()))
        response.checkCommands(commands, ignore)
        response to next
    }

    private suspend fun load(): MirrorState =
        cached ?: withContext(Dispatchers.IO) { store.load() ?: MirrorState() }.also { cached = it }

    private suspend fun commit(state: MirrorState): MirrorState {
        if (state !== cached) withContext(Dispatchers.IO) { store.save(state) }
        cached = state
        refreshedAt = clock.millis()
        return state
    }

    private suspend fun reset() {
        cached = null
        refreshedAt = null
        withContext(Dispatchers.IO) { store.clear() }
    }

    private fun parseCursor(listId: String, cursor: String): Pair<String, Long> {
        val parts = cursor.removePrefix(CURSOR_PREFIX).split(':')
        val version = parts.getOrNull(1)?.toLongOrNull()
        if (!cursor.startsWith(CURSOR_PREFIX) || parts.size != 2 ||
            version == null
        ) {
            throw ProviderError.CursorExpired(listId)
        }
        return parts[0] to version
    }

    private fun idArgs(id: String): JsonObject = buildJsonObject { put("id", JsonPrimitive(id)) }

    private fun tempId() = TEMP + UUID.randomUUID()

    companion object {
        const val BASE_URL = "https://api.todoist.com/"
        private val RESOURCES = listOf("projects", "items")
        private const val CURSOR_PREFIX = "td:"
        private const val TEMP = "tmp-"
        private const val REUSE_MILLIS = 3_000L

        /** Todoist takes up to 100 commands in one request. */
        private const val BATCH = 100

        /**
         * Builds the provider for the app. [config] comes from local.properties or CI secrets,
         * never from git.
         */
        fun create(context: Context, config: TodoistConfig): TodoistProvider {
            val app = context.applicationContext
            val auth = AndroidTodoistAuth(app, config)
            return create(
                auth,
                BASE_URL.toHttpUrl(),
                FileMirrorStore(File(app.noBackupFilesDir, "todoist/account.json"))
            )
        }

        internal fun create(
            auth: TodoistAuth,
            baseUrl: HttpUrl,
            store: MirrorStore,
            clock: Clock = Clock.systemUTC(),
            reuseMillis: Long = REUSE_MILLIS
        ): TodoistProvider = TodoistProvider(
            TodoistApi(baseUrl, { force -> auth.accessToken(force) }),
            auth,
            store,
            clock,
            reuseMillis
        )
    }
}
