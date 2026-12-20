package com.lumiere.app.music

data class MusicBrowseCategory(val id: String, val label: String, val trackIds: List<MusicMessageId>)

object MusicBrowseCategories {
    private data class Language(val label: String, val aliases: List<String>, val script: CharRange?)
    private val languages = listOf(
        Language("Tamil", listOf("tamil", "kollywood", "masstamilan", "tamiltunes"), '\u0B80'..'\u0BFF'),
        Language("Malayalam", listOf("malayalam", "mollywood", "malayali"), '\u0D00'..'\u0D7F'),
        Language("Hindi", listOf("hindi", "bollywood"), null),
        Language("Telugu", listOf("telugu", "tollywood"), '\u0C00'..'\u0C7F'),
        Language("Kannada", listOf("kannada", "sandalwood"), '\u0C80'..'\u0CFF'),
        Language("Bengali", listOf("bengali", "bangla"), '\u0980'..'\u09FF'),
        Language("Punjabi", listOf("punjabi", "punjab"), '\u0A00'..'\u0A7F'),
        Language("Marathi", listOf("marathi"), null),
        Language("English", listOf("english"), null),
        Language("Arabic", listOf("arabic"), '\u0600'..'\u06FF'),
        Language("Korean", listOf("korean", "kpop"), '\uAC00'..'\uD7AF'),
        Language("Japanese", listOf("japanese", "jpop"), '\u3040'..'\u30FF'),
    )
    private val words = Regex("[^\\p{L}\\p{N}]+")
    private val years = Regex("(?<!\\d)(19\\d{2}|20[0-3]\\d)(?!\\d)")
    private val genres = listOf("Classical", "Pop", "Rock", "Jazz", "Hip Hop", "Indie", "Devotional",
        "Instrumental", "Soundtrack", "Folk", "Electronic", "Remix", "Lo-fi")

    private fun languageHints(text: String): List<String> {
        val tokens = text.lowercase().split(words).toHashSet()
        return languages.filter { language ->
            language.aliases.any { it in tokens } ||
                language.script?.let { range -> text.any { it in range } } == true
        }.map { it.label }
    }

    /**
     * Categories come from actual song tags, filenames, writing systems and unambiguous
     * selected-source labels. Upload dates are never treated as release years.
     */
    fun build(
        tracks: Collection<MusicLibraryTrack>,
        sources: List<MusicSourceSpec>,
        classifications: Map<MusicMessageId, MusicClassification> = emptyMap(),
        checkCancelled: () -> Unit = {},
    ): List<MusicBrowseCategory> {
        val sourceHints = sources.filter { it.enabled }.associate {
            it.key to languageHints(listOfNotNull(it.title, it.topicName).joinToString(" "))
        }
        val genreKeys = genres.associateWith(MusicMetadataNormalizer::normalizeSearchKey)
        val buckets = linkedMapOf<String, Pair<String, MutableList<MusicMessageId>>>()
        fun add(id: String, label: String, track: MusicLibraryTrack) {
            buckets.getOrPut(id) { label to mutableListOf() }.second.add(track.stableId)
        }
        data class Evidence(val track: MusicLibraryTrack, val languages: List<String>, val year: Int?)
        val evidence = tracks.asSequence().filter { it.isActiveInLibrary }.map { track ->
            checkCancelled()
            val text = listOf(track.title, track.rawTitle, track.album, track.rawAlbum,
                track.fileName, track.rawFileName, track.genre).joinToString(" ")
            val hints = languageHints(text)
            val fromSources = track.sourceKeys.flatMap { sourceHints[it].orEmpty() }.distinct()
                .ifEmpty { sourceHints[MusicSourceKey(track.chatId, 0)].orEmpty() }
            val year = track.year.takeIf { it in 1900..2039 }
                ?: years.findAll(text).mapNotNull { it.value.toIntOrNull() }.distinct().toList().singleOrNull()
            val analysis = classifications[track.stableId]
            val inferredLanguage = analysis?.language?.takeIf { it in MusicClassification.languages && it != "Other" }
            Evidence(track, hints.ifEmpty { listOfNotNull(inferredLanguage).ifEmpty { fromSources.takeIf { it.size == 1 }.orEmpty() } },
                year ?: analysis?.year?.takeIf { it in 1900..2039 })
        }.toList()
        val albumEvidence = evidence.filter { it.track.albumKey != MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY }
            .groupBy { it.track.albumKey }
        val albumLanguages = albumEvidence.mapValues { (_, entries) ->
            entries.flatMap { it.languages }.distinct().takeIf { it.size == 1 }.orEmpty()
        }
        val albumYears = albumEvidence.mapValues { (_, entries) -> entries.mapNotNull { it.year }.distinct().singleOrNull() }
        for (item in evidence) {
            checkCancelled()
            val track = item.track
            val classified = item.languages.ifEmpty { albumLanguages[track.albumKey].orEmpty() }
            if (classified.isEmpty()) add("language:other", "Other music", track)
            else for (language in classified) add("language:$language", language, track)

            val year = item.year ?: albumYears[track.albumKey]
            if (year != null) add("year:$year", "$year in music", track)

            val normalizedGenre = MusicMetadataNormalizer.normalizeSearchKey(track.genre)
            val knownGenres = genreKeys.filterValues { " $normalizedGenre ".contains(" $it ") }.keys
            val analysis = classifications[track.stableId]
            val inferredGenre = analysis?.genre?.takeIf { it in MusicClassification.genres }
            for (genre in knownGenres.ifEmpty { listOfNotNull(inferredGenre).toSet() }) add("genre:$genre", genre, track)
            analysis?.mood?.takeIf { it in MusicClassification.moods }?.let { add("mood:$it", it, track) }
            if (classifications.isNotEmpty()) {
                val artist = track.artist.takeIf { track.artistKey != MusicMetadataNormalizer.UNKNOWN_ARTIST_KEY } ?: analysis?.artist.orEmpty()
                val album = track.album.takeIf { track.albumKey != MusicMetadataNormalizer.UNKNOWN_ALBUM_KEY } ?: analysis?.album.orEmpty()
                if (artist.isNotBlank()) add("artist:${MusicMetadataNormalizer.normalizeSearchKey(artist)}", artist, track)
                if (album.isNotBlank()) add("album:${MusicMetadataNormalizer.normalizeSearchKey(album)}", album, track)
            }
        }
        val all = buckets.map { (id, value) -> MusicBrowseCategory(id, value.first, value.second) }
        val grouped = all.filter { it.id.startsWith("artist:") || it.id.startsWith("album:") }
            .filter { it.trackIds.size >= 3 }.groupBy { it.id.substringBefore(':') }
            .values.flatMap { it.sortedByDescending { group -> group.trackIds.size }.take(20) }
        return (all.filterNot { it.id.startsWith("artist:") || it.id.startsWith("album:") } + grouped)
            .sortedWith(compareBy<MusicBrowseCategory> {
                when {
                    it.id.startsWith("year:") -> 0
                    it.id == "language:other" -> 5
                    it.id.startsWith("language:") -> 1
                    it.id.startsWith("genre:") || it.id.startsWith("mood:") -> 2
                    else -> 3
                }
            }.thenByDescending { if (it.id.startsWith("year:")) it.id.substringAfter(':').toInt() else it.trackIds.size })
    }
}
