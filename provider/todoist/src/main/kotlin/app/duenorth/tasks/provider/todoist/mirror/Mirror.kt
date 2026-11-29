package app.duenorth.tasks.provider.todoist.mirror

import app.duenorth.tasks.provider.todoist.api.ItemDto
import app.duenorth.tasks.provider.todoist.api.ProjectDto
import app.duenorth.tasks.provider.todoist.api.SyncResponse
import java.util.UUID
import kotlinx.serialization.Serializable

/**
 * The provider's own copy of the Todoist account, kept current with the sync endpoint.
 *
 * Todoist hands out one sync token for the whole account, while the app asks for changes one list
 * at a time, each with its own cursor. So every sync answer is merged in here under a new
 * [version], every item remembers the version that last changed it, and a list's cursor is just
 * the version it was last read at. The copy also remembers completed tasks and steps it has seen,
 * which a full Todoist sync leaves out.
 *
 * [epoch] changes whenever the copy starts over (a full sync after sign-in, or one Todoist asks
 * for), so cursors from before it are refused and the lists are fetched in full again.
 */
@Serializable
internal data class MirrorState(
    val epoch: String = newEpoch(),
    val syncToken: String = FULL_SYNC,
    val version: Long = 0,
    /** Departures older than this were forgotten, so cursors older than it have expired. */
    val horizon: Long = 0,
    val items: Map<String, MirrorItem> = emptyMap(),
    val projects: Map<String, MirrorProject> = emptyMap(),
    val departures: List<Departure> = emptyList()
) {
    /** Folds one sync answer in. Returns this same object when nothing changed. */
    fun merge(response: SyncResponse, nowMillis: Long): MirrorState {
        val token = response.syncToken ?: syncToken
        if (response.items.isEmpty() && response.projects.isEmpty() && !response.fullSync) {
            return if (token == syncToken) this else copy(syncToken = token)
        }
        val v = version + 1
        val restart = response.fullSync && syncToken != FULL_SYNC
        // A full sync lists every open item and project. Completed items are not in it, so the
        // ones already seen are kept.
        val before = if (response.fullSync) items.filterValues { it.checked } else items
        val nextItems = before.toMutableMap()
        val nextDepartures = if (restart) mutableListOf() else departures.toMutableList()

        for (dto in response.items) {
            val old = items[dto.id]
            val formerTop = old?.let { if (isTop(it, items)) null else topOf(it, items) }
            if (dto.isDeleted || dto.projectId == null) {
                if (nextItems.remove(dto.id) != null && old != null) {
                    nextDepartures += Departure(dto.id, old.projectId, formerTop, v)
                }
                continue
            }
            val item = dto.toMirror(v, nowMillis)
            if (old != null) {
                val leftList = old.projectId != item.projectId
                val changedRole = (old.parentId == null) != (item.parentId == null)
                val changedParent = old.parentId != null && old.parentId != item.parentId
                if (leftList || changedRole || changedParent) {
                    nextDepartures += Departure(dto.id, old.projectId, formerTop, v)
                }
            }
            nextItems[dto.id] = item
        }

        val nextProjects = (if (response.fullSync) mutableMapOf() else projects.toMutableMap())
        for (dto in response.projects) {
            if (dto.isDeleted ||
                dto.isArchived
            ) {
                nextProjects.remove(dto.id)
            } else {
                nextProjects[dto.id] = dto.toMirror(nowMillis)
            }
        }
        // Items of a project that is gone go with it.
        nextItems.values.removeAll { it.projectId !in nextProjects }

        var nextHorizon = if (restart) v else horizon
        if (nextDepartures.size > MAX_DEPARTURES) {
            val dropped = nextDepartures.subList(0, nextDepartures.size - MAX_DEPARTURES)
            nextHorizon = maxOf(nextHorizon, dropped.maxOf { it.version })
            dropped.clear()
        }
        return MirrorState(
            epoch = if (restart) newEpoch() else epoch,
            syncToken = token,
            version = v,
            horizon = nextHorizon,
            items = nextItems,
            projects = nextProjects,
            departures = nextDepartures
        )
    }

    /** Top-level tasks of [projectId]: items with no parent, or whose parent this copy doesn't have. */
    fun tasksIn(projectId: String): List<MirrorItem> =
        items.values.filter { it.projectId == projectId && isTop(it, items) }.sortedBy { it.position }

    /** Every subtask under [topId], at any depth, in Todoist's order (depth first). */
    fun stepsOf(topId: String): List<MirrorItem> {
        val children = items.values.filter { it.parentId != null }.groupBy { it.parentId }
        val out = mutableListOf<MirrorItem>()
        fun walk(id: String) {
            children[id].orEmpty().sortedBy { it.childOrder }.forEach {
                out += it
                walk(it.id)
            }
        }
        walk(topId)
        return out
    }

    /** Direct children of [parentId], in order. */
    fun childrenOf(parentId: String): List<MirrorItem> =
        items.values.filter { it.parentId == parentId }.sortedBy { it.childOrder }

    fun isTopLevel(item: MirrorItem): Boolean = isTop(item, items)

    /** Whether [cursorVersion] (from [epoch] [cursorEpoch]) can still be answered with changes. */
    fun accepts(cursorEpoch: String, cursorVersion: Long): Boolean =
        cursorEpoch == epoch && cursorVersion >= horizon && cursorVersion <= version

    /** Top-level tasks of [projectId] that changed after [since], their steps included. */
    fun changedIn(projectId: String, since: Long): List<MirrorItem> {
        val stepDepartures = departures.filter {
            it.version > since && it.formerTop != null
        }.map { it.formerTop }.toSet()
        return tasksIn(projectId).filter { top ->
            top.version > since || top.id in stepDepartures || stepsOf(top.id).any { it.version > since }
        }
    }

    /** Tasks that were top-level in [projectId] after [since] and no longer are there. */
    fun departedFrom(projectId: String, since: Long): List<String> {
        val here = tasksIn(projectId).map { it.id }.toSet()
        return departures
            .filter { it.version > since && it.projectId == projectId && it.formerTop == null && it.id !in here }
            .map { it.id }
            .distinct()
    }

    companion object {
        const val FULL_SYNC = "*"
        private const val MAX_DEPARTURES = 5_000

        fun newEpoch(): String = UUID.randomUUID().toString().take(8)

        private fun isTop(item: MirrorItem, items: Map<String, MirrorItem>): Boolean =
            item.parentId == null || items[item.parentId] == null

        private fun topOf(item: MirrorItem, items: Map<String, MirrorItem>): String {
            var current = item
            val seen = mutableSetOf(item.id)
            while (true) {
                val parent = current.parentId?.let(items::get) ?: return current.id
                if (!seen.add(parent.id)) return parent.id
                current = parent
            }
        }
    }
}

@Serializable
internal data class MirrorItem(
    val id: String,
    val projectId: String,
    val parentId: String? = null,
    val sectionId: String? = null,
    val content: String = "",
    val description: String = "",
    val checked: Boolean = false,
    val childOrder: Int = 0,
    val priority: Int = 1,
    val due: String? = null,
    val recurring: Boolean = false,
    val completedAt: String? = null,
    val updatedAt: String? = null,
    val addedAt: String? = null,
    val version: Long = 0,
    /** When this copy saw the change, for items Todoist gives no `updated_at`. */
    val seenAt: Long = 0
) {
    /**
     * Order key: tasks outside any section first, then Todoist's own order. Zero-padded so the
     * app's string comparison sorts it like a number.
     */
    val position: String
        get() = (if (sectionId == null) "0" else "1") + childOrder.coerceAtLeast(0).toString().padStart(10, '0')
}

@Serializable
internal data class MirrorProject(
    val id: String,
    val name: String,
    val inbox: Boolean = false,
    val shared: Boolean = false,
    val childOrder: Int = 0,
    val updatedAt: String? = null,
    val seenAt: Long = 0
)

/**
 * An item that stopped being a top-level task of [projectId] (deleted, moved, or made a subtask),
 * or a subtask that left [formerTop]'s steps, at [version].
 */
@Serializable
internal data class Departure(val id: String, val projectId: String, val formerTop: String?, val version: Long)

private fun ItemDto.toMirror(version: Long, now: Long) = MirrorItem(
    id = id,
    projectId = checkNotNull(projectId),
    parentId = parentId,
    sectionId = sectionId,
    content = content,
    description = description,
    checked = checked,
    childOrder = childOrder,
    priority = priority,
    due = due?.date,
    recurring = due?.isRecurring == true,
    completedAt = completedAt,
    updatedAt = updatedAt,
    addedAt = addedAt,
    version = version,
    seenAt = now
)

private fun ProjectDto.toMirror(now: Long) = MirrorProject(
    id = id,
    name = name,
    inbox = inboxProject,
    shared = shared || isShared,
    childOrder = childOrder,
    updatedAt = updatedAt,
    seenAt = now
)
