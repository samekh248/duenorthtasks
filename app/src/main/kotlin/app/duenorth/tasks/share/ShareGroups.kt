package app.duenorth.tasks.share

import app.duenorth.tasks.data.repo.RoomShareStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Where a list stands with groups (spec 013), for the pages that ask before sharing it. */
sealed interface GroupStanding {
    /** In [tag]'s group already: sharing it shares the whole group. */
    data class InGroup(val tag: GroupTag) : GroupStanding

    /** Not in a group and this phone may put it in one: ask first. */
    data object NeedsGroup : GroupStanding

    /** Shared before groups, by someone else: shared on its own, as before. */
    data object OnItsOwn : GroupStanding
}

/** Groups for the app's pages: the engine's group calls, off the main thread. */
@Singleton
class ShareGroups @Inject constructor(private val store: RoomShareStore, private val identity: ShareIdentity) {
    private val engine by lazy { ShareEngine(store, identity.get()) }

    suspend fun standing(listId: String): GroupStanding = io {
        engine.group(listId)?.let { return@io GroupStanding.InGroup(it) }
        val shared = store.sharedList(listId)?.takeIf { !it.left }
        if (shared == null || engine.roster(listId).owner == identity.get().id) {
            GroupStanding.NeedsGroup
        } else {
            GroupStanding.OnItsOwn
        }
    }

    suspend fun groups(): List<Group> = io { engine.groups() }

    /** Puts [listId] in [existing], or in a new group called [newName]. */
    suspend fun putIn(listId: String, existing: GroupTag?, newName: String) = io {
        engine.addToGroup(listId, existing ?: engine.newGroup(newName), identity.nameOrDevice())
    }

    suspend fun removeFromGroup(groupId: String, memberId: String) = io { engine.removeFromGroup(groupId, memberId) }

    suspend fun leaveGroup(groupId: String) = io { engine.leaveGroup(groupId) }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}
