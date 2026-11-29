package app.duenorth.tasks.provider.todoist

import app.duenorth.tasks.provider.api.ProviderError
import app.duenorth.tasks.provider.todoist.auth.MemoryTokenStore
import app.duenorth.tasks.provider.todoist.auth.StoredTokens
import app.duenorth.tasks.provider.todoist.auth.TodoistConfig
import app.duenorth.tasks.provider.todoist.auth.TodoistOAuth
import app.duenorth.tasks.provider.todoist.auth.TodoistTokens
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TodoistTokensTest {
    private val server = FakeTodoistServer()
    private val config = TodoistConfig("client", "secret", "duenorth-todoist://auth")
    private var now = Instant.parse("2026-11-28T12:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this

        override fun instant() = now
    }
    private val store = MemoryTokenStore()
    private val tokens =
        TodoistTokens(TodoistOAuth(server.baseUrl.resolve("/oauth/access_token")!!, config), store, clock)

    @AfterEach
    fun close() = server.close()

    @Test
    fun aSignInCodeBecomesTokens() = runTest {
        tokens.exchange("good-code")

        assertEquals("access-1", tokens.accessToken(forceRefresh = false))
        val form = server.requests.last().body!!.utf8()
        assertTrue("client_secret=secret" in form)
        assertTrue("redirect_uri=duenorth-todoist" in form)
    }

    @Test
    fun aBadCodeMeansSignInAgain() = runTest {
        assertThrows<ProviderError.AuthRequired> { tokens.exchange("stale") }
    }

    @Test
    fun anExpiredTokenIsRefreshedAndTheNewRefreshTokenKept() = runTest {
        tokens.exchange("good-code")
        now = now.plusSeconds(3_600)

        assertEquals("access-2", tokens.accessToken(forceRefresh = false))
        assertEquals("refresh-2", store.load()?.refresh)
        // Still current: no second refresh.
        assertEquals("access-2", tokens.accessToken(forceRefresh = false))
    }

    @Test
    fun aRefusedRefreshForgetsTheTokens() = runTest {
        store.save(StoredTokens("old", refresh = "revoked", expiresAt = 0))

        assertThrows<ProviderError.AuthRequired> { tokens.accessToken(forceRefresh = false) }
        assertNull(store.load())
    }

    @Test
    fun aLongLivedTokenThatIsTurnedDownMeansSignInAgain() = runTest {
        store.save(StoredTokens("legacy"))

        assertEquals("legacy", tokens.accessToken(forceRefresh = false))
        assertThrows<ProviderError.AuthRequired> { tokens.accessToken(forceRefresh = true) }
    }
}
