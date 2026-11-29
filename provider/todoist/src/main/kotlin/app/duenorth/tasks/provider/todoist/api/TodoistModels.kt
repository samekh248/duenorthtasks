package app.duenorth.tasks.provider.todoist.api

import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * The parts of Todoist's unified API v1 (https://developer.todoist.com/api/v1/) the app uses:
 * the sync endpoint's projects, items (tasks) and user, and its write commands. Unknown fields are
 * ignored, and every field has a default, so a field Todoist drops or adds never breaks a sync.
 */

@Serializable
internal data class SyncResponse(
    @SerialName("sync_token") val syncToken: String? = null,
    @SerialName("full_sync") val fullSync: Boolean = false,
    val items: List<ItemDto> = emptyList(),
    val projects: List<ProjectDto> = emptyList(),
    val user: UserDto? = null,
    /** Command uuid to the string "ok" or an error object. */
    @SerialName("sync_status") val syncStatus: Map<String, JsonElement> = emptyMap(),
    /** A create command's temp_id to the id Todoist gave it. */
    @SerialName("temp_id_mapping") val tempIdMapping: Map<String, String> = emptyMap()
)

@Serializable
internal data class ItemDto(
    val id: String,
    @SerialName("project_id") val projectId: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
    @SerialName("section_id") val sectionId: String? = null,
    val content: String = "",
    val description: String = "",
    val checked: Boolean = false,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
    @SerialName("child_order") val childOrder: Int = 0,
    /** 1 (normal) to 4 (urgent, shown as "P1" in Todoist). */
    val priority: Int = 1,
    val due: DueDto? = null,
    @SerialName("completed_at") val completedAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("added_at") val addedAt: String? = null
)

@Serializable
internal data class DueDto(
    /** "YYYY-MM-DD", or a date and time ("YYYY-MM-DDTHH:MM:SS", with a Z when fixed to UTC). */
    val date: String,
    @SerialName("is_recurring") val isRecurring: Boolean = false,
    val string: String? = null
)

@Serializable
internal data class ProjectDto(
    val id: String,
    val name: String = "",
    @SerialName("inbox_project") val inboxProject: Boolean = false,
    @SerialName("is_archived") val isArchived: Boolean = false,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
    @SerialName("child_order") val childOrder: Int = 0,
    @SerialName("updated_at") val updatedAt: String? = null,
    /** Older responses name it `shared`, newer ones `is_shared`. */
    val shared: Boolean = false,
    @SerialName("is_shared") val isShared: Boolean = false
)

@Serializable
internal data class UserDto(
    val id: String,
    val email: String? = null,
    @SerialName("full_name") val fullName: String? = null
)

/** A sync write command. [tempId] names a created object so later commands in the batch can refer to it. */
internal data class Command(
    val type: String,
    val args: JsonObject,
    val tempId: String? = null,
    val uuid: String = UUID.randomUUID().toString(),
    /** The list, task or step the command is about, named in errors. */
    val target: String = tempId ?: args["id"]?.toString()?.trim('"').orEmpty()
)

/** The error object in `sync_status`, and the body of a failed request. */
@Serializable
internal data class ErrorDto(
    val error: String? = null,
    @SerialName("error_tag") val errorTag: String? = null,
    @SerialName("error_code") val errorCode: Int? = null,
    @SerialName("http_code") val httpCode: Int? = null,
    @SerialName("error_extra") val errorExtra: JsonObject? = null
)
