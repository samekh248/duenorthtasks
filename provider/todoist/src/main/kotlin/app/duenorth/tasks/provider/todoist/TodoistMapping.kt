package app.duenorth.tasks.provider.todoist

import app.duenorth.tasks.provider.api.RemoteList
import app.duenorth.tasks.provider.api.RemoteStep
import app.duenorth.tasks.provider.api.RemoteTask
import app.duenorth.tasks.provider.todoist.mirror.MirrorItem
import app.duenorth.tasks.provider.todoist.mirror.MirrorProject
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/* Todoist <-> Due North field mapping, the counterpart of the Google and Microsoft modules' mappings. */

/** Todoist's top priority ("P1", sent as 4) is the star; the others are not. */
internal const val PRIORITY_IMPORTANT = 4
internal const val PRIORITY_NORMAL = 1

internal fun MirrorProject.toRemote() = RemoteList(
    id = id,
    title = name,
    isDefault = inbox,
    etag = null,
    updatedAt = parseInstant(updatedAt) ?: Instant.ofEpochMilli(seenAt),
    // Shared projects sync like any other; Todoist doesn't say who owns one, so all are editable.
    isShared = false,
    isOwner = true
)

internal fun MirrorItem.toRemote(steps: List<MirrorItem>) = RemoteTask(
    id = id,
    listId = projectId,
    title = content,
    notes = description.ifEmpty { null },
    dueDate = parseDue(due),
    completed = checked,
    completedAt = if (checked) parseInstant(completedAt) ?: Instant.ofEpochMilli(seenAt) else null,
    important = priority == PRIORITY_IMPORTANT,
    position = position,
    rawStatus = null,
    steps = steps.map { RemoteStep(it.id, it.content, it.checked) },
    etag = null,
    updatedAt = latest(this, steps),
    createdAt = parseInstant(addedAt)
)

/** A task changes when one of its steps does, so its time is the latest of them all. */
private fun latest(task: MirrorItem, steps: List<MirrorItem>): Instant =
    (listOf(task) + steps).maxOf { parseInstant(it.updatedAt) ?: Instant.ofEpochMilli(it.seenAt) }

/** Todoist sends a date, or a date and time; the app keeps only the date. */
internal fun parseDue(value: String?): LocalDate? =
    value?.takeIf { it.length >= 10 }?.let { runCatching { LocalDate.parse(it.substring(0, 10)) }.getOrNull() }

/** A due date with no time, which Todoist shows as an all-day task. */
internal fun dueObject(date: LocalDate): JsonObject = buildJsonObject { put("date", date.toString()) }

internal val noDue = JsonNull

internal fun parseInstant(value: String?): Instant? = value?.let {
    runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull()
        ?: runCatching { Instant.parse(it) }.getOrNull()
}
