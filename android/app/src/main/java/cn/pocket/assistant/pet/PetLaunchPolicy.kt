package cn.pocket.assistant.pet

import java.util.UUID

/** Only the foreground settings button creates a session. It deliberately never survives process death. */
internal class PetOverlaySession {
    @Volatile private var current: String? = null

    @Synchronized fun begin(): String = UUID.randomUUID().toString().also { current = it }
    @Synchronized fun cancel() { current = null }
    @Synchronized fun end(token: String?) { if (owns(token)) current = null }
    fun owns(token: String?): Boolean = token != null && token == current

    enum class Command { START, PAUSE, STOP, IGNORE }

    fun command(action: String?, token: String?, active: String?): Command = when {
        !owns(token) -> Command.IGNORE
        action == START && active == null -> Command.START
        active != token -> Command.IGNORE
        action == PAUSE -> Command.PAUSE
        action == STOP -> Command.STOP
        else -> Command.IGNORE
    }

    companion object {
        const val START = "pet.start"
        const val PAUSE = "pet.pause"
        const val STOP = "pet.stop"
    }
}

internal object PetLaunchPolicy {
    // Alias class names are resolved from the manifest namespace, even in a suffixed application ID.
    const val ENTRY = "cn.pocket.assistant.PetEntry"

    fun canOpenVoice(component: String?, restored: Boolean, fromHistory: Boolean, requested: Boolean) =
        component == ENTRY && requested && !restored && !fromHistory

    fun canInteractWithWallpaper(mode: String, visible: Boolean, available: Boolean, preview: Boolean) =
        mode == "wallpaper" && visible && available && !preview
}
