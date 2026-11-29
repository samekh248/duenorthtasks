package app.duenorth.tasks.provider.todoist.auth

import android.app.Activity
import app.duenorth.tasks.provider.api.SignInHost

/** The OAuth scopes the app asks for: read and change tasks and projects, and delete them. */
const val TODOIST_SCOPES = "data:read_write,data:delete"

/**
 * The app's Todoist registration, from local.properties or CI secrets, never git. Todoist only
 * signs in registered apps with their client secret, so it ships inside the app.
 */
data class TodoistConfig(val clientId: String, val clientSecret: String, val redirectUri: String) {
    val isComplete: Boolean get() = clientId.isNotBlank() && clientSecret.isNotBlank() && redirectUri.isNotBlank()
}

/** The [SignInHost] the app passes when signing in to Todoist: the sign-in page opens from this Activity. */
interface TodoistSignInHost : SignInHost {
    val activity: Activity
}

/**
 * Signs in to Todoist and hands out access tokens. The real one is [AndroidTodoistAuth]; tests use
 * a fake so they never need a Todoist account.
 */
interface TodoistAuth {
    /** Interactive: shows Todoist's consent page and keeps the tokens it grants. */
    suspend fun authorize(host: SignInHost)

    suspend fun signOut()

    /**
     * A current access token, without UI, refreshed when it has run out. With [forceRefresh] it is
     * refreshed even if it looks current (after a 401). Throws
     * [app.duenorth.tasks.provider.api.ProviderError.AuthRequired] when the user has to sign in again.
     */
    suspend fun accessToken(forceRefresh: Boolean = false): String
}
