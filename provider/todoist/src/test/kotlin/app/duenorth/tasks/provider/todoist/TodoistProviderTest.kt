package app.duenorth.tasks.provider.todoist

import app.duenorth.tasks.provider.api.ProviderError
import app.duenorth.tasks.provider.api.StepDraft
import app.duenorth.tasks.provider.api.StepPatch
import app.duenorth.tasks.provider.api.TaskDraft
import app.duenorth.tasks.provider.api.TaskPatch
import app.duenorth.tasks.provider.todoist.mirror.MemoryMirrorStore
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TodoistProviderTest {
    private val server = FakeTodoistServer()

    @AfterEach
    fun close() = server.close()

    @Test
    fun signInNamesTheAccountAndTheInboxIsTheDefaultList() = runTest {
        val auth = TestAuth(server)
        val provider = TodoistProvider.create(auth, server.baseUrl, MemoryMirrorStore(), reuseMillis = 0)

        val account = provider.signIn(TestHost)

        assertEquals("Dana", account.displayName)
        assertEquals("dana@example.com", account.email)
        val lists = provider.getLists()
        assertEquals(listOf("Inbox"), lists.map { it.title })
        assertTrue(lists.single().isDefault)
    }

    @Test
    fun tasksCompletedOnTheWebArriveAsCompleted() = runTest {
        val provider = todoistProvider(server)
        val task = provider.createTask("inbox", TaskDraft("Water plants"))
        val cursor = provider.getTaskChanges("inbox", null).nextCursor

        server.editOnWeb(task.id, checked = true)
        val page = provider.getTaskChanges("inbox", cursor)

        assertTrue(page.changed.single().completed)
        assertTrue(page.deletedIds.isEmpty())
    }

    @Test
    fun aTaskMovedToAnotherProjectLeavesOneListAndJoinsTheOther() = runTest {
        val provider = todoistProvider(server)
        val errands = provider.createList("Errands")
        val task = provider.createTask("inbox", TaskDraft("Post a letter"))
        val inboxCursor = provider.getTaskChanges("inbox", null).nextCursor
        val errandsCursor = provider.getTaskChanges(errands.id, null).nextCursor

        server.editOnWeb(task.id, projectId = errands.id)

        assertEquals(listOf(task.id), provider.getTaskChanges("inbox", inboxCursor).deletedIds)
        assertEquals(listOf(task.id), provider.getTaskChanges(errands.id, errandsCursor).changed.map { it.id })
    }

    @Test
    fun aSubtaskChangedOnTheWebIsAChangeToItsTask() = runTest {
        val provider = todoistProvider(server)
        val task = provider.createTask("inbox", TaskDraft("Pack", steps = listOf(StepDraft("Socks"))))
        val cursor = provider.getTaskChanges("inbox", null).nextCursor

        server.editOnWeb(task.steps.single().id, content = "Wool socks")
        val grandchild = server.addOnWeb("inbox", "Spare pair", parentId = task.steps.single().id)
        val changed = provider.getTaskChanges("inbox", cursor).changed.single()

        assertEquals(task.id, changed.id)
        assertEquals(listOf("Wool socks", "Spare pair"), changed.steps.map { it.title })
        assertEquals(grandchild, changed.steps.last().id)
    }

    @Test
    fun aSubtaskDeletedOnTheWebLeavesItsTasksSteps() = runTest {
        val provider = todoistProvider(server)
        val task = provider.createTask("inbox", TaskDraft("Pack", steps = listOf(StepDraft("Socks"), StepDraft("Hat"))))
        val cursor = provider.getTaskChanges("inbox", null).nextCursor

        server.deleteOnWeb(task.steps.first().id)
        val page = provider.getTaskChanges("inbox", cursor)

        assertEquals(listOf("Hat"), page.changed.single().steps.map { it.title })
        assertTrue(page.deletedIds.isEmpty())
    }

    @Test
    fun completedStepsStayStepsAfterAFullFetch() = runTest {
        val provider = todoistProvider(server)
        provider.createTask(
            "inbox",
            TaskDraft("Pack", steps = listOf(StepDraft("Socks", done = true), StepDraft("Hat")))
        )

        val task = provider.getTaskChanges("inbox", null).changed.single()

        assertEquals(listOf("Socks" to true, "Hat" to false), task.steps.map { it.title to it.done })
    }

    @Test
    fun movingATaskRenumbersItsList() = runTest {
        val provider = todoistProvider(server)
        val a = provider.createTask("inbox", TaskDraft("A"))
        val b = provider.createTask("inbox", TaskDraft("B"))
        val c = provider.createTask("inbox", TaskDraft("C"))

        provider.moveTask("inbox", c.id, afterId = null)
        provider.moveTask("inbox", a.id, afterId = b.id)

        val order = provider.getTaskChanges("inbox", null).changed.sortedBy { it.position }.map { it.title }
        assertEquals(listOf("C", "B", "A"), order)
        assertEquals(1, server.childOrder(c.id))
    }

    @Test
    fun stepsMoveWithinTheirTask() = runTest {
        val provider = todoistProvider(server)
        val task = provider.createTask("inbox", TaskDraft("Pack", steps = listOf(StepDraft("Socks"), StepDraft("Hat"))))
        val (socks, hat) = task.steps

        val moved = provider.updateTask(
            "inbox",
            task.id,
            TaskPatch(steps = listOf(StepPatch.Move(hat.id, afterId = null)))
        )

        assertEquals(listOf(hat.id, socks.id), moved.steps.map { it.id })
    }

    @Test
    fun theStarIsTodoistsTopPriority() = runTest {
        val provider = todoistProvider(server)
        val task = provider.createTask("inbox", TaskDraft("Call the bank", important = true))
        assertEquals(4, server.item(task.id)?.third)
        assertTrue(task.important)

        val cleared = provider.updateTask("inbox", task.id, TaskPatch(important = false))

        assertFalse(cleared.important)
        assertEquals(1, server.item(task.id)?.third)
    }

    @Test
    fun oneSyncRequestServesEveryListInAPass() = runTest {
        val provider = todoistProvider(server, reuseMillis = 60_000)
        provider.createList("Errands")
        provider.createList("Home")
        val before = server.requests.size

        val lists = provider.getLists()
        lists.forEach { provider.getTaskChanges(it.id, null) }

        assertEquals(0, server.requests.size - before)
    }

    @Test
    fun aCursorFromBeforeSignInHasExpired() = runTest {
        val provider = todoistProvider(server)
        val cursor = provider.getTaskChanges("inbox", null).nextCursor
        provider.signOut()
        provider.signIn(TestHost)

        assertThrows<ProviderError.CursorExpired> { provider.getTaskChanges("inbox", cursor) }
        assertThrows<ProviderError.CursorExpired> { provider.getTaskChanges("inbox", "u:2026") }
    }

    @Test
    fun theCopyOutlivesTheProviderSoCursorsKeepWorking() = runTest {
        val store = MemoryMirrorStore()
        val auth = TestAuth(server)
        val first = TodoistProvider.create(auth, server.baseUrl, store, reuseMillis = 0).also { it.signIn(TestHost) }
        val task = first.createTask("inbox", TaskDraft("Old title"))
        val cursor = first.getTaskChanges("inbox", null).nextCursor

        server.editOnWeb(task.id, content = "New title")
        val second = TodoistProvider.create(auth, server.baseUrl, store, reuseMillis = 0)

        assertEquals(listOf("New title"), second.getTaskChanges("inbox", cursor).changed.map { it.title })
    }

    @Test
    fun aRejectedTokenIsRefreshedOnceAndTheRequestRetried() = runTest {
        val auth = TestAuth(server)
        val provider = TodoistProvider.create(auth, server.baseUrl, MemoryMirrorStore(), reuseMillis = 0)
        provider.signIn(TestHost)
        server.failNext(401, """{"error_tag":"UNAUTHORIZED","http_code":401}""")

        provider.getLists()

        assertEquals(1, auth.refreshes)
    }

    @Test
    fun rateLimitsCarryTodoistsRetryAfter() = runTest {
        val provider = todoistProvider(server)
        server.failNext(429, """{"error_tag":"LIMITS_REACHED","http_code":429,"error_extra":{"retry_after":42}}""")

        val error = assertThrows<ProviderError.RateLimited> { provider.getLists() }

        assertEquals(42.seconds, error.retryAfter)
    }

    @Test
    fun clearingCompletedDeletesInOneRequestAndCountsMissingTasksAsGone() = runTest {
        val provider = todoistProvider(server)
        val ids = (1..3).map { provider.createTask("inbox", TaskDraft("Done $it")).id }
        server.deleteOnWeb(ids[1])
        val before = server.requests.size

        val result = provider.deleteTasks("inbox", ids)

        assertEquals(ids.toSet(), result.deleted)
        assertEquals(null, result.stoppedBy)
        assertEquals(1, server.requests.size - before)
    }

    @Test
    fun deletingAListThatIsGoneIsNotFound() = runTest {
        val provider = todoistProvider(server)
        assertThrows<ProviderError.NotFound> { provider.deleteList("nope") }
    }
}
