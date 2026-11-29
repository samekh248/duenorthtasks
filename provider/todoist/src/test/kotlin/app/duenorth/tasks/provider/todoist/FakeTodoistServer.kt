package app.duenorth.tasks.provider.todoist

import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers

/**
 * A small, stateful stand-in for Todoist's API v1 sync endpoint and OAuth token endpoint, behind
 * MockWebServer. It behaves the way the real one is documented to: one sync token for the whole
 * account, a full sync (`*`) that leaves out completed items, incremental syncs that report
 * completed and deleted items (`checked`, `is_deleted`), commands with `uuid` and `temp_id`
 * answered in `sync_status` and `temp_id_mapping`, completing or deleting a task taking its
 * subtasks with it, and errors as `error_tag` / `http_code` objects.
 */
class FakeTodoistServer(withInbox: Boolean = true) : AutoCloseable {
    private val server = MockWebServer()
    private val json = Json { ignoreUnknownKeys = true }

    private var clock = 0L
    private var nextId = 1000
    private val projects = linkedMapOf<String, ProjectRow>()
    private val items = linkedMapOf<String, ItemRow>()
    private val failures = ArrayDeque<MockResponse>()

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val tokens = CopyOnWriteArrayList<String?>()

    /** The access token the sync endpoint accepts; others get a 401. */
    @Volatile
    var validToken: String = "access-1"

    private data class ProjectRow(
        val id: String,
        var name: String,
        val inbox: Boolean,
        var changed: Long,
        var deleted: Boolean = false
    )

    private data class ItemRow(
        val id: String,
        var projectId: String,
        var parentId: String?,
        var content: String,
        var description: String = "",
        var checked: Boolean = false,
        var priority: Int = 1,
        var due: JsonElement? = null,
        var childOrder: Int,
        var changed: Long,
        var deleted: Boolean = false,
        var completedAt: String? = null
    )

    init {
        if (withInbox) projects["inbox"] = ProjectRow("inbox", "Inbox", inbox = true, changed = tick())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@FakeTodoistServer) {
                requests += request
                tokens += request.headers["Authorization"]
                failures.removeFirstOrNull()?.let { return it }
                when (request.url.encodedPath) {
                    "/api/v1/sync" -> sync(request)
                    "/oauth/access_token" -> token(request)
                    else -> MockResponse(404, Headers.headersOf(), "")
                }
            }
        }
        server.start()
    }

    val baseUrl get() = server.url("/")

    fun failNext(
        code: Int,
        body: String = """{"error_tag":"ERR","http_code":$code}""",
        headers: Map<String, String> = emptyMap()
    ) {
        failures +=
            MockResponse(code, Headers.Builder().apply { headers.forEach { (k, v) -> add(k, v) } }.build(), body)
    }

    /** A change made in Todoist itself, bypassing the app. */
    fun editOnWeb(id: String, content: String? = null, checked: Boolean? = null, projectId: String? = null) =
        synchronized(this) {
            val row = checkNotNull(items[id])
            content?.let { row.content = it }
            checked?.let { row.checked = it }
            projectId?.let { row.projectId = it }
            row.changed = tick()
        }

    fun deleteOnWeb(id: String) = synchronized(this) { delete(id) }

    fun addOnWeb(projectId: String, content: String, parentId: String? = null): String = synchronized(this) {
        val id = newId()
        items[id] = ItemRow(id, projectId, parentId, content, childOrder = items.size + 1, changed = tick())
        id
    }

    fun item(id: String) = synchronized(this) { items[id] }?.let { Triple(it.content, it.checked, it.priority) }

    fun childOrder(id: String) = synchronized(this) { items[id]?.childOrder }

    fun projectNames() = synchronized(this) { projects.values.filterNot { it.deleted }.map { it.name } }

    private fun tick() = ++clock

    private fun newId() = (nextId++).toString()

    private fun form(request: RecordedRequest): Map<String, String> =
        request.body?.utf8().orEmpty().split('&').filter { it.isNotEmpty() }.associate { pair ->
            val (k, v) = pair.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    private fun token(request: RecordedRequest): MockResponse {
        val form = form(request)
        return when (form["grant_type"]) {
            "authorization_code" ->
                if (form["code"] == "good-code") {
                    ok(
                        """{"access_token":"$validToken","token_type":"Bearer","expires_in":3600,"refresh_token":"refresh-1"}"""
                    )
                } else {
                    MockResponse(400, Headers.headersOf(), """{"error":"bad_authorization_code"}""")
                }
            "refresh_token" -> {
                val n = (form["refresh_token"]?.removePrefix("refresh-")?.toIntOrNull() ?: 0) + 1
                if (form["refresh_token"]?.startsWith("refresh-") == true) {
                    validToken = "access-$n"
                    ok(
                        """{"access_token":"access-$n","token_type":"Bearer","expires_in":3600,"refresh_token":"refresh-$n"}"""
                    )
                } else {
                    MockResponse(400, Headers.headersOf(), """{"error":"invalid_grant"}""")
                }
            }
            else -> MockResponse(400, Headers.headersOf(), """{"error":"unsupported_grant_type"}""")
        }
    }

    private fun sync(request: RecordedRequest): MockResponse {
        if (request.headers["Authorization"] != "Bearer $validToken") {
            return MockResponse(
                401,
                Headers.headersOf(),
                """{"error_tag":"UNAUTHORIZED","error_code":477,"http_code":401}"""
            )
        }
        val form = form(request)
        val since = form["sync_token"].orEmpty().let {
            if (it ==
                "*"
            ) {
                null
            } else {
                it.removePrefix("t").toLongOrNull() ?: 0
            }
        }
        val status = mutableMapOf<String, JsonElement>()
        val mapping = mutableMapOf<String, String>()
        form["commands"]?.let { json.parseToJsonElement(it).jsonArray }?.forEach { element ->
            val command = element.jsonObject
            val uuid = command.str("uuid")!!
            status[uuid] = try {
                run(command.str("type")!!, command["args"]!!.jsonObject, command.str("temp_id"), mapping)
                JsonPrimitive("ok")
            } catch (e: NotFound) {
                buildJsonObject {
                    put("error_tag", e.tag)
                    put("error_code", 22)
                    put("error", "Not found")
                    put("http_code", 404)
                    putJsonObject("error_extra") {}
                }
            }
        }
        val types = form["resource_types"]?.let {
            json.parseToJsonElement(it).jsonArray.map { t -> t.jsonPrimitive.content }
        }.orEmpty()
        val body = buildJsonObject {
            put("sync_token", "t$clock")
            put("full_sync", since == null)
            if ("projects" in types) {
                put(
                    "projects",
                    buildJsonArray {
                        projects.values.filter {
                            if (since ==
                                null
                            ) {
                                !it.deleted
                            } else {
                                it.changed > since
                            }
                        }.forEach { add(it.toJson()) }
                    }
                )
            }
            if ("items" in types) {
                put(
                    "items",
                    buildJsonArray {
                        items.values
                            .filter { if (since == null) !it.deleted && !it.checked else it.changed > since }
                            .forEach { add(it.toJson()) }
                    }
                )
            }
            if ("user" in types) {
                putJsonObject("user") {
                    put("id", "42")
                    put("email", "dana@example.com")
                    put("full_name", "Dana")
                }
            }
            put("sync_status", JsonObject(status))
            put("temp_id_mapping", JsonObject(mapping.mapValues { JsonPrimitive(it.value) }))
        }
        return ok(body.toString())
    }

    private class NotFound(val tag: String) : Exception(tag)

    private fun run(type: String, args: JsonObject, tempId: String?, mapping: MutableMap<String, String>) {
        fun id(key: String = "id") = args.str(key)?.let { mapping[it] ?: it }
        fun item(key: String = "id") =
            id(key)?.let { items[it] }?.takeIf { !it.deleted } ?: throw NotFound("ITEM_NOT_FOUND")
        fun project(key: String) =
            id(key)?.let { projects[it] }?.takeIf { !it.deleted } ?: throw NotFound("PROJECT_NOT_FOUND")
        when (type) {
            "project_add" -> {
                val newId = newId()
                projects[newId] = ProjectRow(newId, args.str("name")!!, inbox = false, changed = tick())
                tempId?.let { mapping[it] = newId }
            }
            "project_update" -> project("id").apply {
                args.str("name")?.let { name = it }
                changed = tick()
            }
            "project_delete" -> project("id").apply {
                deleted = true
                changed = tick()
                items.values.filter { it.projectId == id }.forEach {
                    it.deleted = true
                    it.changed = clock
                }
            }
            "item_add" -> {
                val projectId = project("project_id").id
                val parentId = args.str("parent_id")?.let { item("parent_id").id }
                val newId = newId()
                items[newId] = ItemRow(
                    id = newId,
                    projectId = projectId,
                    parentId = parentId,
                    content = args.str("content")!!,
                    description = args.str("description").orEmpty(),
                    priority = args["priority"]?.jsonPrimitive?.intOrNull ?: 1,
                    due = args["due"]?.takeIf { it !is JsonNull },
                    childOrder = args["child_order"]?.jsonPrimitive?.intOrNull
                        ?: (
                            (
                                items.values.filter {
                                    it.projectId == projectId && it.parentId == parentId
                                }.maxOfOrNull { it.childOrder }
                                    ?: 0
                                ) +
                                1
                            ),
                    changed = tick()
                )
                tempId?.let { mapping[it] = newId }
            }
            "item_update" -> item().apply {
                args.str("content")?.let { content = it }
                args.str("description")?.let { description = it }
                args["priority"]?.jsonPrimitive?.intOrNull?.let { priority = it }
                if ("due" in args) due = args["due"]?.takeIf { it !is JsonNull }
                changed = tick()
            }
            "item_close", "item_complete" -> {
                val row = item()
                val t = tick()
                (listOf(row) + descendants(row.id)).forEach {
                    it.checked = true
                    it.completedAt = "2026-11-28T12:00:00Z"
                    it.changed = t
                }
            }
            "item_uncomplete" -> item().apply {
                checked = false
                completedAt = null
                changed = tick()
            }
            "item_delete" -> delete(item().id)
            "item_reorder" -> {
                val t = tick()
                args["items"]!!.jsonArray.forEach {
                    val entry = it.jsonObject
                    val row = items[entry.str("id")?.let { i -> mapping[i] ?: i }] ?: throw NotFound("ITEM_NOT_FOUND")
                    row.childOrder = entry["child_order"]!!.jsonPrimitive.intOrNull!!
                    row.changed = t
                }
            }
            else -> error("Unknown command $type")
        }
    }

    private fun delete(id: String) {
        val row = items[id]?.takeIf { !it.deleted } ?: throw NotFound("ITEM_NOT_FOUND")
        val t = tick()
        (listOf(row) + descendants(id)).forEach {
            it.deleted = true
            it.changed = t
        }
    }

    private fun descendants(id: String): List<ItemRow> =
        items.values.filter { it.parentId == id && !it.deleted }.flatMap { listOf(it) + descendants(it.id) }

    private fun ProjectRow.toJson() = buildJsonObject {
        put("id", id)
        put("name", name)
        put("inbox_project", inbox)
        put("is_deleted", deleted)
        put("is_archived", false)
        put("child_order", id.toIntOrNull() ?: 0)
    }

    private fun ItemRow.toJson() = buildJsonObject {
        put("id", id)
        put("project_id", projectId)
        put("parent_id", parentId?.let(::JsonPrimitive) ?: JsonNull)
        put("section_id", JsonNull)
        put("content", content)
        put("description", description)
        put("checked", checked)
        put("is_deleted", deleted)
        put("child_order", childOrder)
        put("priority", priority)
        put("due", due ?: JsonNull)
        put("completed_at", completedAt?.let(::JsonPrimitive) ?: JsonNull)
        put("updated_at", "2026-11-28T12:00:${(changed % 60).toString().padStart(2, '0')}Z")
        put("added_at", "2026-11-28T11:00:00Z")
        put("labels", JsonArray(emptyList()))
    }

    private fun ok(body: String) = MockResponse(200, Headers.headersOf("Content-Type", "application/json"), body)

    private fun JsonObject.str(key: String) = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

    override fun close() = server.close()
}
