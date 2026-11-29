package app.duenorth.tasks.provider.todoist.mirror

import app.duenorth.tasks.provider.todoist.api.todoistJson
import java.io.File

/** Where the provider keeps its copy of the account between launches. */
internal interface MirrorStore {
    fun load(): MirrorState?

    fun save(state: MirrorState)

    fun clear()
}

/** In the app's private files; it holds task text, like the database does. */
internal class FileMirrorStore(private val file: File) : MirrorStore {
    override fun load(): MirrorState? = runCatching {
        if (!file.exists()) return null
        todoistJson.decodeFromString(MirrorState.serializer(), file.readText())
    }.getOrNull()

    override fun save(state: MirrorState) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(todoistJson.encodeToString(MirrorState.serializer(), state))
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }

    override fun clear() {
        file.delete()
    }
}

internal class MemoryMirrorStore : MirrorStore {
    @Volatile
    private var state: MirrorState? = null

    override fun load() = state

    override fun save(state: MirrorState) {
        this.state = state
    }

    override fun clear() {
        state = null
    }
}
