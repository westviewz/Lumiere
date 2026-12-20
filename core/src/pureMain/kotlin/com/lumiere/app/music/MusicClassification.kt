package com.lumiere.app.music

/** Optional inferred music attributes, kept separate from the original media tags. */
data class MusicClassification(
    val language: String = "",
    val genre: String = "",
    val mood: String = "",
    val year: Int = 0,
    val artist: String = "",
    val album: String = "",
) {
    companion object {
        val languages = listOf("Tamil", "Malayalam", "Hindi", "Telugu", "Kannada", "Bengali", "Punjabi", "Marathi", "English", "Arabic", "Korean", "Japanese", "Urdu", "Gujarati", "Spanish", "French", "Chinese", "Other")
        val genres = listOf("Classical", "Pop", "Rock", "Jazz", "Hip Hop", "Indie", "Devotional", "Instrumental", "Soundtrack", "Folk", "Electronic", "Remix", "Lo-fi", "Melody", "Dance", "Rap", "R&B", "Blues")
        val moods = listOf("Romantic", "Sad", "Energetic", "Relaxing", "Happy", "Nostalgic", "Focus", "Party", "Peaceful", "Inspirational")
    }
}
