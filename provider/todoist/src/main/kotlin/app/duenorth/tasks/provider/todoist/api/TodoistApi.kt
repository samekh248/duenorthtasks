package app.duenorth.tasks.provider.todoist.api

import app.duenorth.tasks.provider.api.ProviderError
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

internal val todoistJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    isLenient = true
}

/** Supplies OAuth access tokens; with `forceRefresh` after Todoist turned one down. */
internal fun interface TokenSource {
    suspend fun accessToken(forceRefresh: Boolean): String
}

/**
 * Todoist's sync endpoint (`POST /api/v1/sync`). One request can both write (commands) and read
 * (everything changed since a sync token), which is how the provider keeps its copy current.
 */
internal class TodoistApi(
    private val baseUrl: HttpUrl,
    private val tokens: TokenSource,
    private val http: OkHttpClient = defaultHttp()
) {
    suspend fun sync(
        syncToken: String,
        resourceTypes: List<String>,
        commands: List<Command> = emptyList()
    ): SyncResponse = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("sync_token", syncToken)
            .add("resource_types", JsonArray(resourceTypes.map(::JsonPrimitive)).toString())
        if (commands.isNotEmpty()) form.add("commands", encode(commands).toString())
        val body = form.build()
        try {
            var response = post(body, tokens.accessToken(forceRefresh = false))
            if (response.first == 401) response = post(body, tokens.accessToken(forceRefresh = true))
            val (status, text, retryAfter) = response
            if (status !in 200..299) {
                val error = text?.let { runCatching { todoistJson.decodeFromString<ErrorDto>(it) }.getOrNull() }
                throw TodoistErrors.forRequest(status, error, retryAfter)
            }
            todoistJson.decodeFromString<SyncResponse>(text.orEmpty())
        } catch (e: Throwable) {
            throw TodoistErrors.wrap(e)
        }
    }

    private fun post(body: FormBody, token: String): Triple<Int, String?, String?> {
        val request = Request.Builder()
            .url(baseUrl.newBuilder().addPathSegments("api/v1/sync").build())
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        return http.newCall(request).execute().use { response ->
            Triple(response.code, response.body.string(), response.header("Retry-After"))
        }
    }

    private fun encode(commands: List<Command>) = buildJsonArray {
        commands.forEach { command ->
            add(
                buildJsonObject {
                    put("type", command.type)
                    put("uuid", command.uuid)
                    command.tempId?.let { put("temp_id", it) }
                    put("args", command.args)
                }
            )
        }
    }

    companion object {
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** Throws the first refused command's error; `ignore` lets a caller accept some refusals. */
internal fun SyncResponse.checkCommands(
    commands: List<Command>,
    ignore: (Command, ProviderError) -> Boolean = { _, _ -> false }
) {
    for (command in commands) {
        val status = syncStatus[command.uuid] ?: continue
        if (status is JsonPrimitive && status.content == "ok") continue
        val error = runCatching { todoistJson.decodeFromJsonElement(ErrorDto.serializer(), status) }.getOrNull()
            ?: ErrorDto(error = status.toString())
        val mapped = TodoistErrors.forCommand(error, command.target)
        if (!ignore(command, mapped)) throw mapped
    }
}
