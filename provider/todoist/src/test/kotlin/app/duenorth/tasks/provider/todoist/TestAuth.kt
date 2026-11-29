package app.duenorth.tasks.provider.todoist

import app.duenorth.tasks.provider.api.SignInHost
import app.duenorth.tasks.provider.todoist.auth.TodoistAuth

/** Signs in without a browser; hands out whatever token the fake server currently accepts. */
class TestAuth(private val server: FakeTodoistServer) : TodoistAuth {
    var signedIn = false
    var refreshes = 0

    override suspend fun authorize(host: SignInHost) {
        signedIn = true
    }

    override suspend fun signOut() {
        signedIn = false
    }

    override suspend fun accessToken(forceRefresh: Boolean): String {
        if (forceRefresh) refreshes++
        return server.validToken
    }
}

object TestHost : SignInHost

internal suspend fun todoistProvider(server: FakeTodoistServer, reuseMillis: Long = 0): TodoistProvider =
    TodoistProvider.create(
        TestAuth(server),
        server.baseUrl,
        app.duenorth.tasks.provider.todoist.mirror.MemoryMirrorStore(),
        reuseMillis = reuseMillis
    )
        .also { it.signIn(TestHost) }
