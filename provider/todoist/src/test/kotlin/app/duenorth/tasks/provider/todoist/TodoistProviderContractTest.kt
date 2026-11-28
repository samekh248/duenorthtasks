package app.duenorth.tasks.provider.todoist

import app.duenorth.tasks.provider.api.TaskPatch
import app.duenorth.tasks.provider.api.TaskProvider
import app.duenorth.tasks.provider.api.TaskProviderContractTest
import org.junit.jupiter.api.AfterEach

/** The shared provider contract (constitution Principle V), run against the fake Todoist server. */
class TodoistProviderContractTest : TaskProviderContractTest() {
    private val servers = mutableListOf<FakeTodoistServer>()

    override suspend fun newProvider(): TaskProvider {
        val server = FakeTodoistServer(withInbox = false).also { servers += it }
        return todoistProvider(server)
    }

    override suspend fun editRemotely(provider: TaskProvider, listId: String, taskId: String, patch: TaskPatch) {
        servers.last().editOnWeb(taskId, content = patch.title)
    }

    @AfterEach
    fun closeServers() = servers.forEach { it.close() }
}
