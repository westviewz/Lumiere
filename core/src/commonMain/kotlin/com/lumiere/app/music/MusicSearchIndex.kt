package com.lumiere.app.music

/** Cached, immutable search keys for the active Music library snapshot. */
internal class MusicSearchIndex(
    val tracks: Map<MusicMessageId, MusicLibraryTrack>,
    val sources: List<MusicSourceSpec>,
    previous: MusicSearchIndex? = null,
    private val artists: List<MusicArtistGroup> = emptyList(),
    private val albums: List<MusicAlbumGroup> = emptyList(),
) {
    private data class Entry(
        val track: MusicLibraryTrack,
        val source: String,
        val sourceKey: String,
        val primaryTitle: String,
        val title: String,
        val artist: String,
        val album: String,
        val all: String,
    )

    private val bySource = sources.associate { it.key to listOfNotNull(it.title, it.topicName).joinToString(" ") }
    private val byChat = sources.groupBy { it.chatId }
        .mapValues { (_, group) -> group.joinToString(" ") { it.title } }
    private val sameSources = previous?.sources == sources

    private fun key(vararg fields: String): String =
        fields.asSequence().filter { it.isNotBlank() }
            .map(MusicMetadataNormalizer::normalizeSearchKey).filter { it.isNotEmpty() }.joinToString(" ")

    private val entries: Map<MusicMessageId, Entry> = LinkedHashMap<MusicMessageId, Entry>(tracks.size).apply {
        for ((id, track) in tracks) {
            val old: Entry? = previous?.entries?.get(id)
            if (old != null && old.track === track && sameSources) {
                put(id, old)
                continue
            }
            val source = track.sourceKeys.mapNotNull(bySource::get)
                .ifEmpty { listOfNotNull(byChat[track.chatId]) }.joinToString(" ")
            if (old != null && old.track === track && old.source == source) {
                put(id, old)
                continue
            }
            val primary = key(track.title)
            val title = key(track.title, track.rawTitle, track.fileName, track.rawFileName)
            val artist = key(track.artist, track.performer, track.albumArtist, track.rawPerformer)
            val album = key(track.album, track.rawAlbum)
            val sourceKey = key(source)
            put(id, Entry(track, source, sourceKey, primary, title, artist, album,
                listOf(title, artist, album, key(track.rawCaption, track.genre), sourceKey).joinToString(" ")))
        }
    }

    private val artistEntries: List<Pair<MusicArtistGroup, String>> =
        if (previous != null && previous.artists === artists) previous.artistEntries
        else artists.map { it to key(it.displayName) }
    private val albumEntries: List<Pair<MusicAlbumGroup, String>> =
        if (previous != null && previous.albums === albums) previous.albumEntries
        else albums.map { it to key(it.displayName, it.artistDisplayName) }

    private fun contains(field: String, needle: String, tokens: List<String>): Boolean =
        field.contains(needle) || tokens.size > 1 && tokens.all(field::contains)

    fun matching(needle: String, scope: MusicSearchScope, ranked: Boolean = false): List<MusicLibraryTrack> {
        val tokens = needle.split(' ').filter { it.isNotEmpty() }
        val matched = entries.values.filter { entry ->
            val field = when (scope) {
                MusicSearchScope.All -> entry.all
                MusicSearchScope.Title -> entry.title
                MusicSearchScope.Artist -> entry.artist
                MusicSearchScope.Album -> entry.album
                MusicSearchScope.Source -> entry.sourceKey
            }
            contains(field, needle, tokens)
        }
        val ordered = if (!ranked) matched else matched.sortedWith(compareBy<Entry> {
            val field = when (scope) {
                MusicSearchScope.All, MusicSearchScope.Title -> it.primaryTitle
                MusicSearchScope.Artist -> it.artist
                MusicSearchScope.Album -> it.album
                MusicSearchScope.Source -> it.sourceKey
            }
            when {
                field == needle -> 0
                field.startsWith(needle) -> 1
                field.contains(needle) -> 2
                scope == MusicSearchScope.All && it.artist.contains(needle) -> 3
                scope == MusicSearchScope.All && it.album.contains(needle) -> 4
                else -> 5
            }
        }.thenBy { it.primaryTitle })
        return ordered.map { it.track }
    }

    fun matchingArtists(needle: String): List<MusicArtistGroup> {
        val tokens = needle.split(' ').filter { it.isNotEmpty() }
        return artistEntries.filter { contains(it.second, needle, tokens) }.map { it.first }
    }

    fun matchingAlbums(needle: String): List<MusicAlbumGroup> {
        val tokens = needle.split(' ').filter { it.isNotEmpty() }
        return albumEntries.filter { contains(it.second, needle, tokens) }.map { it.first }
    }
}
