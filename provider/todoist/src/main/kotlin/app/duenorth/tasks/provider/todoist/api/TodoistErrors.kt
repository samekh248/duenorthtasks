package app.duenorth.tasks.provider.todoist.api

import app.duenorth.tasks.provider.api.ProviderError
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Maps Todoist failures to [ProviderError] (contracts/task-provider.md, "Errors"), so nothing above
 * the provider sees HTTP.
 */
internal object TodoistErrors {
    private val DEFAULT_BACKOFF = 30.seconds

    /** A whole request that failed with [status]. */
    fun forRequest(status: Int, body: ErrorDto?, retryAfterHeader: String?): ProviderError = when (status) {
        // A 403 on the whole request means the token lacks a scope: only signing in again fixes it.
        401, 403 -> ProviderError.AuthRequired(IllegalStateException(describe(status, body)))
        429 -> ProviderError.RateLimited(retryAfter(body, retryAfterHeader))
        else -> ProviderError.Transient(describe(status, body))
    }

    /** One command that Todoist refused, while the rest of the request went through. */
    fun forCommand(error: ErrorDto, target: String): ProviderError {
        val tag = error.errorTag.orEmpty()
        return when {
            error.httpCode == 401 -> ProviderError.AuthRequired(IllegalStateException(describe(401, error)))
            error.httpCode == 404 || tag.endsWith("NOT_FOUND") -> ProviderError.NotFound(target)
            error.httpCode == 403 || tag == "FORBIDDEN" || tag.startsWith("NOT_ALLOWED") ->
                ProviderError.NotAllowed(target)
            error.httpCode == 409 -> ProviderError.Conflict(target)
            error.httpCode == 429 -> ProviderError.RateLimited(retryAfter(error, null))
            else -> ProviderError.Transient("Todoist refused a change to $target: ${describe(error.httpCode, error)}")
        }
    }

    /** Wraps transport failures; [ProviderError]s pass through untouched. */
    fun wrap(error: Throwable): Throwable = when (error) {
        is ProviderError -> error
        is IOException -> ProviderError.Transient("Network error talking to Todoist", error)
        is SerializationException -> ProviderError.Transient("Unexpected response from Todoist", error)
        is IllegalArgumentException -> ProviderError.Transient("Unexpected response from Todoist", error)
        else -> error
    }

    private fun retryAfter(body: ErrorDto?, header: String?): Duration {
        val fromBody = runCatching { body?.errorExtra?.get("retry_after")?.jsonPrimitive?.intOrNull }.getOrNull()
        val seconds = fromBody ?: header?.trim()?.toIntOrNull()
        return seconds?.takeIf { it >= 0 }?.seconds ?: DEFAULT_BACKOFF
    }

    private fun describe(status: Int?, body: ErrorDto?): String = buildString {
        append("Todoist answered ")
        append(status ?: "an error")
        body?.errorTag?.let { append(" ($it)") }
        body?.error?.let { append(": $it") }
    }
}
