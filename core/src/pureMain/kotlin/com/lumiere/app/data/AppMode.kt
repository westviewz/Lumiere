package com.lumiere.app.data

/**
 * Which experience Lumiere shows at the top level: Video (the default) or Music.
 *
 * Stored by [name] in [SettingsStore] so future reordering never shifts an existing preference.
 */
enum class AppMode {
    Video,
    Music,
    ;

    companion object {
        val Default: AppMode = Video

        fun from(stored: String?): AppMode =
            entries.firstOrNull { it.name.equals(stored, ignoreCase = true) } ?: Default
    }
}
