package app.duenorth.tasks.provider.todoist.auth

import app.duenorth.tasks.provider.api.ProviderError
import app.duenorth.tasks.provider.todoist.api.todoistJson
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** The tokens kept for the signed-in account. [expiresAt] is in epoch milliseconds. */
@Serializable
internal data class StoredTokens(val access: String, val refresh: String? = null, val expiresAt: Long = Long.MAX_VALUE)

/** Where tokens live between launches. The app's is encrypted with a key in the Android Keystore. */
internal interface TokenStore {
    fun load(): StoredTokens?

    fun save(tokens: StoredTokens?)
}

internal class MemoryTokenStore : TokenStore {
    @Volatile
    private var tokens: StoredTokens? = null

    override fun load() = tokens

    override fun save(tokens: StoredTokens?) {
        this.tokens = tokens
    }
}

@Serializable
internal data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    @SerialName("refresh_token") val refreshToken: String? = null
)

/** Todoist refused the code or refresh token: only signing in again helps. */
internal class OAuthRejected(message: String) : Exception(message)

/** Todoist's token endpoint: trades a sign-in code for tokens, and refreshes them. */
internal class TodoistOAuth(
    private val tokenUrl: HttpUrl,
    private val config: TodoistConfig,
    private val http: OkHttpClient = OkHttpClient()
) {
    suspend fun exchange(code: String): TokenResponse = post(
        FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", config.clientId)
            .add("client_secret", config.clientSecret)
            .add("code", code)
            .add("redirect_uri", config.redirectUri)
            .build()
    )

    suspend fun refresh(refreshToken: String): TokenResponse = post(
        FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", config.clientId)
            .add("client_secret", config.clientSecret)
            .add("refresh_token", refreshToken)
            .build()
    )

    private suspend fun post(body: FormBody): TokenResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(tokenUrl).post(body).build()
        val (status, text) = try {
            http.newCall(request).execute().use { it.code to it.body.string() }
        } catch (e: IOException) {
            throw ProviderError.Transient("Network error talking to Todoist", e)
        }
        when {
            status in 200..299 -> runCatching { todoistJson.decodeFromString<TokenResponse>(text) }
                .getOrElse { throw ProviderError.Transient("Unexpected answer from Todoist sign-in", it) }
            status in 400..499 -> throw OAuthRejected("Todoist sign-in answered $status: ${text.take(200)}")
            else -> throw ProviderError.Transient("Todoist sign-in answered $status")
        }
    }
}

/**
 * Hands out a current access token, refreshing it with the refresh token when it has run out.
 * Todoist rotates refresh tokens on every use, so each new one is stored before it is used.
 */
internal class TodoistTokens(
    private val oauth: TodoistOAuth,
    private val store: TokenStore,
    private val clock: Clock = Clock.systemUTC()
) {
    private val mutex = Mutex()

    suspend fun accept(response: TokenResponse) = mutex.withLock { store.save(response.toStored(previous = null)) }

    suspend fun exchange(code: String) {
        val response = try {
            oauth.exchange(code)
        } catch (e: OAuthRejected) {
            throw ProviderError.AuthRequired(e)
        }
        accept(response)
    }

    fun clear() = store.save(null)

    suspend fun accessToken(forceRefresh: Boolean): String = mutex.withLock {
        val tokens = store.load() ?: throw ProviderError.AuthRequired()
        val fresh = tokens.expiresAt - clock.millis() > EARLY_MS
        if (fresh && !forceRefresh) return@withLock tokens.access
        val refresh = tokens.refresh
            // A long-lived token with nothing to refresh it: after a 401 it is simply revoked.
            ?: if (forceRefresh || !fresh) throw ProviderError.AuthRequired() else return@withLock tokens.access
        val response = try {
            oauth.refresh(refresh)
        } catch (e: OAuthRejected) {
            store.save(null)
            throw ProviderError.AuthRequired(e)
        }
        val next = response.toStored(previous = tokens)
        store.save(next)
        next.access
    }

    private fun TokenResponse.toStored(previous: StoredTokens?) = StoredTokens(
        access = accessToken,
        refresh = refreshToken ?: previous?.refresh,
        expiresAt = expiresIn?.let { clock.millis() + it * 1000 } ?: Long.MAX_VALUE
    )

    private companion object {
        /** Refresh a minute early, so a token never runs out mid-request. */
        const val EARLY_MS = 60_000L
    }
}
