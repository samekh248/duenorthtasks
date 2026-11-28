package app.duenorth.tasks.provider.todoist.auth

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import app.duenorth.tasks.provider.api.ProviderError
import app.duenorth.tasks.provider.api.SignInHost
import java.security.SecureRandom
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Todoist sign-in with OAuth 2 (authorization code): Todoist's consent page opens in a Custom Tab,
 * Todoist redirects to [TodoistConfig.redirectUri], which [TodoistRedirectActivity] catches, and the
 * code is traded for tokens. Tokens stay encrypted in [KeystoreTokenStore].
 */
class AndroidTodoistAuth internal constructor(
    private val config: TodoistConfig,
    private val tokens: TodoistTokens,
    private val authorizeUrl: HttpUrl = AUTHORIZE_URL.toHttpUrl()
) : TodoistAuth {
    constructor(context: Context, config: TodoistConfig) : this(
        config,
        TodoistTokens(TodoistOAuth(TOKEN_URL.toHttpUrl(), config), KeystoreTokenStore(context.applicationContext))
    )

    override suspend fun authorize(host: SignInHost) {
        val screen = host as? TodoistSignInHost
            ?: error("Todoist sign-in needs a TodoistSignInHost, got ${host::class.simpleName}")
        check(config.isComplete) { "todoist.clientId and todoist.clientSecret are not set in local.properties" }

        val state = randomState()
        val page = authorizeUrl.newBuilder()
            .addQueryParameter("client_id", config.clientId)
            .addQueryParameter("scope", TODOIST_SCOPES)
            .addQueryParameter("state", state)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("redirect_uri", config.redirectUri)
            .build()
        val redirect = TodoistRedirects.await(screen.activity) {
            try {
                CustomTabsIntent.Builder().setShowTitle(
                    true
                ).build().launchUrl(screen.activity, Uri.parse(page.toString()))
            } catch (e: ActivityNotFoundException) {
                throw ProviderError.AuthRequired(IllegalStateException("No browser to show Todoist's sign-in page", e))
            }
        } ?: throw ProviderError.AuthRequired(IllegalStateException("Todoist sign-in was closed"))

        redirect.getQueryParameter("error")?.let { error ->
            throw ProviderError.AuthRequired(IllegalStateException("Todoist said: $error"))
        }
        if (redirect.getQueryParameter("state") != state) {
            throw ProviderError.AuthRequired(IllegalStateException("Todoist's answer didn't match this sign-in"))
        }
        val code = redirect.getQueryParameter("code")
            ?: throw ProviderError.AuthRequired(IllegalStateException("Todoist sent no sign-in code"))
        tokens.exchange(code)
    }

    override suspend fun signOut() = tokens.clear()

    override suspend fun accessToken(forceRefresh: Boolean): String = tokens.accessToken(forceRefresh)

    private fun randomState(): String {
        val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    companion object {
        const val AUTHORIZE_URL = "https://app.todoist.com/oauth/authorize"
        const val TOKEN_URL = "https://api.todoist.com/oauth/access_token"
    }
}
