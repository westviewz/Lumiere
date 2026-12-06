package com.lumiere.app.data

import com.lumiere.app.i18n.L
import com.lumiere.app.platform.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale

/** A failure the viewer can be told about in words, rather than as "something went wrong". */
internal class UpdateFailure(val text: String) : java.io.IOException(text)

/** One downloadable file of a release. [sha256] is null when the source did not say. */
data class ReleaseAsset(
    val url: String,
    val sha256: String? = null,
    val size: Long = 0,
) {
    val name: String get() = url.substringBefore('#').substringBefore('?').substringAfterLast('/')
}

/**
 * The newest TMPlayer release, as every target reads it.
 *
 * [assets] is keyed the way `site/public/latest.json` keys it ("android-universal", "windows-x64-msi",
 * "linux-x64-appimage" and so on, see [UpdateFeed.keyFor]), whichever source it came from, so
 * picking a package is the same lookup on the phone and on a computer. A key is simply absent when
 * a release does not carry that file, as the per-ABI APKs, the portable zip, the deb, the rpm and
 * the Flatpak are absent from every release after 1.21.0.
 */
data class Release(
    val version: String,
    val pageUrl: String,
    val notes: String = "",
    /**
     * The same notes as a list, one change per item: `latest.json`'s `changes`, or the leading
     * "- " list of the GitHub release page. Empty from a feed written before 1.27.1, which only
     * has [notes]; [points] reads those instead.
     */
    val changes: List<String> = emptyList(),
    val assets: Map<String, ReleaseAsset> = emptyMap(),
    /** The release's `SHA256SUMS` file, for an asset whose own hash is not known. */
    val checksumsUrl: String? = null,
)

/**
 * Where a new version is learned of, and how two versions are put in order. One of each for the
 * phone, the TV and the desktop.
 *
 * The first place asked is `latest.json` on the project's site: a static file on a CDN, with no
 * quota. The GitHub API is the fallback, for when the site cannot be reached: it allows an
 * anonymous caller sixty requests an hour per address, shared by everything behind the same router,
 * and a conditional request answered with 304 still counts, so it cannot be the first call of
 * every launch on every device.
 *
 * Neither ever names a pre-release: the site's feed is written by stable tags alone, and GitHub's
 * `releases/latest` passes over pre-releases by definition. An install with "Get test versions"
 * on also reads GitHub's release list, pre-releases included ([newest]).
 */
object UpdateFeed {

    private const val REPO = "westviewz/tm-player"
    private const val GITHUB_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    const val FEED_URL = GITHUB_LATEST

    /** The newest releases, pre-releases included (and drafts, which only the owner is shown). */
    const val GITHUB_RELEASES = "https://api.github.com/repos/$REPO/releases?per_page=10"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"

    /** What an HTTP GET answered: the status and, for a 2xx, the body. */
    data class Answer(val code: Int, val body: String)

    /**
     * Asks GitHub Releases for the latest stable release. Throws [UpdateFailure] when unreachable.
     */
    fun latest(userAgent: String, get: (url: String, headers: Map<String, String>) -> Answer = ::httpGet): Release {
        val headers = mapOf("User-Agent" to userAgent)
        return parseGitHub(askGitHub(GITHUB_LATEST, headers, get)) ?: throw UpdateFailure(L.updateNoVersion)
    }

    /** A GET to GitHub's API: its body, or [UpdateFailure] with the sentence for the viewer. */
    private fun askGitHub(
        url: String,
        headers: Map<String, String>,
        get: (url: String, headers: Map<String, String>) -> Answer,
    ): String {
        // GitHub asks every caller to name itself and answers 403 to some that do not.
        val answer = runCatching {
            get(url, headers + ("Accept" to "application/vnd.github+json"))
        }.getOrElse { throw UpdateFailure(L.updateUnreachable) }
        if (answer.code !in 200..299) {
            // An anonymous caller gets sixty requests an hour per address, and a household behind
            // one address can spend them, so rate limiting is worth naming rather than reporting
            // as a network that is down.
            throw UpdateFailure(
                if (answer.code == 403 || answer.code == 429) {
                    L.updateRateLimited
                } else {
                    L.updateGithubAnswered(answer.code.toString())
                },
            )
        }
        return answer.body
    }

    /** `latest.json`, schema 1. Null when it is not that. */
    fun parseFeed(json: String): Release? = runCatching {
        val root = JSONObject(json)
        if (root.optInt("schema", 0) != 1) return null
        val version = root.optString("version").removePrefix("v")
        if (version.isBlank()) return null
        val assets = buildMap {
            val list = root.optJSONObject("assets") ?: return@buildMap
            for (key in list.keys()) {
                val asset = list.optJSONObject(key) ?: continue
                val url = asset.optString("url").takeIf { it.isNotBlank() } ?: continue
                put(
                    key,
                    ReleaseAsset(
                        url = url,
                        sha256 = asset.optString("sha256").takeIf(::isValidSha256),
                        size = asset.optLong("size"),
                    ),
                )
            }
        }
        Release(
            version = version,
            pageUrl = root.optString("releaseUrl").ifBlank { "$RELEASES_PAGE/tag/v$version" }, // i18n-ok: a JSON field
            notes = root.optString("notes").trim(),
            changes = buildList {
                val list = root.optJSONArray("changes") ?: return@buildList
                for (i in 0 until list.length()) list.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
            },
            assets = assets,
        )
    }.getOrNull()

    /**
     * The API's `releases/latest` answer, reduced to the same shape. Its assets carry a `digest`
     * ("sha256:...") these days, which is used when present; the checksum file covers the rest.
     */
    fun parseGitHub(json: String): Release? = runCatching { parseGitHub(JSONObject(json)) }.getOrNull()

    /**
     * The API's release list, pre-releases included: the newest by version of those that are
     * published and carry at least one package. Drafts are left out, and so is a file still being
     * uploaded, so a release the workflow is publishing at this moment is not offered half there.
     */
    fun parseGitHubList(json: String): Release? = runCatching {
        val list = JSONArray(json)
        var best: Release? = null
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optBoolean("draft")) continue
            val release = parseGitHub(item) ?: continue
            if (release.assets.isEmpty()) continue
            if (best == null || compare(release.version, best.version) > 0) best = release
        }
        best
    }.getOrNull()

    private fun parseGitHub(root: JSONObject): Release? = runCatching {
        val tag = root.optString("tag_name")
        val version = tag.removePrefix("v")
        if (version.isBlank()) return null
        var checksums: String? = null
        val assets = buildMap {
            val list = root.optJSONArray("assets") ?: return@buildMap
            for (i in 0 until list.length()) {
                val asset = list.optJSONObject(i) ?: continue
                val url = asset.optString("browser_download_url").takeIf { it.isNotBlank() } ?: continue
                // "starter" while it is still being uploaded; older answers leave the field out.
                if (asset.optString("state", "uploaded") != "uploaded") continue
                val name = asset.optString("name").ifBlank {
                    url.substringBefore('#').substringBefore('?').substringAfterLast('/')
                }
                if (name.startsWith("SHA256SUMS") && name.endsWith(".txt")) checksums = url
                val key = keyFor(name) ?: continue
                if (containsKey(key)) continue
                put(
                    key,
                    ReleaseAsset(
                        url = url,
                        sha256 = asset.optString("digest").removePrefix("sha256:").takeIf(::isValidSha256),
                        size = asset.optLong("size"),
                    ),
                )
            }
        }
        Release(
            version = version,
            pageUrl = root.optString("html_url").ifBlank { "$RELEASES_PAGE/tag/$tag" },
            notes = "",
            changes = leadingList(root.optString("body")),
            assets = assets,
            checksumsUrl = checksums,
        )
    }.getOrNull()

    /**
     * The "- " list a release page opens with, one item per change. Stops at the first other line
     * after it, so the page's table of files and its links are left out.
     */
    fun leadingList(markdown: String): List<String> {
        val items = mutableListOf<String>()
        for (raw in markdown.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("- ") || line.startsWith("* ") -> line.drop(2).trim().takeIf { it.isNotEmpty() }?.let(items::add)
                line.isEmpty() -> Unit
                items.isNotEmpty() -> break
            }
        }
        return items
    }

    /**
     * Notes written as one paragraph (a feed from before `changes`) cut back into points, a
     * sentence each, without the closing full stop a list item does not carry.
     */
    fun sentences(notes: String): List<String> =
        notes.split(SENTENCE_BREAK).map { it.trim().removeSuffix(".") }.filter { it.isNotEmpty() }

    /** A full stop, question or exclamation mark, then space, then a capital or a digit. */
    private val SENTENCE_BREAK = Regex("""(?<=[.!?])\s+(?=[\p{Lu}\d])""")

    /**
     * The feed key a release file name stands for, by the names CI gives them. The names CI no
     * longer makes are still recognised, so the GitHub fallback reads an older release the same way.
     */
    fun keyFor(fileName: String): String? {
        val name = fileName.lowercase()
        return when {
            name.endsWith(".apk") -> when {
                "universal" in name -> "android-universal"
                else -> ANDROID_ABIS.firstOrNull { name.endsWith("-$it.apk") }?.let { "android-$it" }
            }
            name.endsWith("-windows-x64.msi") -> "windows-x64-msi-v2"
            name.endsWith("-windows-x64-portable.zip") -> "windows-x64-portable"
            name.endsWith(".appimage") -> "linux-x64-appimage"
            name.endsWith("_amd64.deb") -> "linux-x64-deb"
            name.endsWith(".x86_64.rpm") -> "linux-x64-rpm"
            name.endsWith(".flatpak") -> "linux-x64-flatpak"
            name.endsWith("-linux-x64.tar.gz") || name.endsWith("-linux-x64.tar.xz") -> "linux-x64-tarball"
            else -> null
        }
    }

    /** x86_64 before x86, so the longer name is matched first. */
    private val ANDROID_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    /**
     * The APK for a device with [abis] (Android's `Build.SUPPORTED_ABIS`, most preferred first):
     * the one-file release first, then a per-architecture file for older releases.
     */
    fun androidAsset(release: Release, abis: List<String>): ReleaseAsset? =
        release.assets["android-universal"] ?: abis.firstNotNullOfOrNull { release.assets["android-$it"] }

    /**
     * Whether [release] carries something a computer on [os] ("windows", "linux", "macos") can
     * install: a release made for the phone alone is no news on a computer.
     */
    fun hasDesktopPackage(release: Release, os: String): Boolean =
        release.assets.keys.any { it.startsWith("$os-") }

    fun isNewer(candidate: String, installed: String): Boolean = compare(candidate, installed) > 0

    /**
     * Semantic version order with pre-releases: 2.0.0 is newer than 2.0.0-beta.1, which is newer
     * than 2.0.0-alpha.2. A leading "v" (the tag) and build metadata are ignored, and a missing
     * piece counts as zero, so 1.0 and 1.0.0 are the same. Text order would put 2.0.10 before
     * 2.0.9, which is exactly the release where it would start mattering.
     */
    fun compare(a: String, b: String): Int {
        val (coreA, preA) = split(a)
        val (coreB, preB) = split(b)
        for (i in 0 until maxOf(coreA.size, coreB.size)) {
            val c = coreA.getOrElse(i) { 0 }.compareTo(coreB.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        // A release outranks any of its own pre-releases.
        if (preA.isEmpty() || preB.isEmpty()) return preB.size.coerceAtMost(1) - preA.size.coerceAtMost(1)
        for (i in 0 until maxOf(preA.size, preB.size)) {
            val x = preA.getOrNull(i) ?: return -1
            val y = preB.getOrNull(i) ?: return 1
            val nx = x.toIntOrNull()
            val ny = y.toIntOrNull()
            val c = when {
                nx != null && ny != null -> nx.compareTo(ny)
                nx != null -> -1
                ny != null -> 1
                else -> x.compareTo(y)
            }
            if (c != 0) return c
        }
        return 0
    }

    private fun split(version: String): Pair<List<Int>, List<String>> {
        val clean = version.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val core = clean.substringBefore('-')
        val pre = clean.substringAfter('-', "")
        return core.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 } to
            (if (pre.isEmpty()) emptyList() else pre.split('.'))
    }

    /** True when [value] is a 64-character hexadecimal SHA-256 digest. */
    fun isValidSha256(value: String): Boolean = SHA256_HEX.matches(value)

    /**
     * The hash `sha256sum` wrote for [name] ("<hash>  <name>", or "<hash> *<name>" in binary mode).
     * Returns null when missing, malformed, or conflicting hashes appear for [name].
     */
    fun expectedSha256(sums: String, name: String): String? {
        val matches = sums.lineSequence()
            .map { it.trim() }
            .mapNotNull { line ->
                val sep = line.indexOf(' ')
                if (sep <= 0) return@mapNotNull null
                val hash = line.substring(0, sep)
                if (!isValidSha256(hash)) return@mapNotNull null
                val file = line.substring(sep).trim().removePrefix("*")
                if (file == name) hash else null
            }
            .toList()
        if (matches.isEmpty()) return null
        val distinct = matches.distinctBy { it.lowercase(Locale.ROOT) }
        return if (distinct.size == 1) matches.first() else null
    }

    /**
     * Validates a single file-name component derived from release metadata (`version`, `asset.name`)
     * so malformed feed responses cannot traverse outside the download folder or hit reserved Windows names.
     */
    fun requireSafeFilePart(raw: String, label: String = "name"): String {
        val clean = raw.trim()
        val baseName = clean.substringBefore('.').uppercase(Locale.ROOT)
        require(
            clean.isNotEmpty() &&
                !clean.startsWith(".") &&
                !clean.endsWith(".") &&
                ".." !in clean &&
                '/' !in clean &&
                '\\' !in clean &&
                SAFE_FILE_PART.matches(clean) &&
                baseName !in WINDOWS_RESERVED_NAMES,
        ) { "Unsafe update $label: $raw" }
        return clean
    }

    /** Validates that [uri] uses HTTPS, has no userinfo, is not an IP literal, and matches [allowedHosts]. */
    internal fun validateUpdateUri(
        uri: URI,
        allowedHosts: Set<String> = ALLOWED_HOSTS,
    ): URI {
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw IOException("Refused non-HTTPS update URL: ${uri.scheme}")
        }
        if (uri.userInfo != null || uri.rawUserInfo != null) {
            throw IOException("Refused update URL with userinfo")
        }
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')
            ?.takeIf { it.isNotEmpty() }
            ?: throw IOException("Refused update URL without host")
        if (':' in host || '[' in host || ']' in host || IPV4_LITERAL.matches(host) || host.all(Char::isDigit)) {
            throw IOException("Refused IP literal update host: $host")
        }
        if (host !in allowedHosts) {
            throw IOException("Refused untrusted update host: $host")
        }
        return uri
    }

    /** Reads UTF-8 text from [input], failing if more than [maxBytes] are sent. */
    fun readTextLimited(input: InputStream, maxBytes: Int = MAX_CHECKSUM_BYTES): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("Update metadata exceeded $maxBytes bytes")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /**
     * Opens an HTTPS connection without automatic redirects, following at most [MAX_REDIRECTS]
     * redirects and refusing any non-HTTPS URL, HTTP downgrade, or untrusted host.
     */
    fun openHttps(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): HttpURLConnection = openHttps(
        url = url,
        headers = headers,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        allowedHosts = ALLOWED_HOSTS,
        connectionFactory = { uri -> uri.toURL().openConnection() as HttpURLConnection },
    )

    internal fun openHttps(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowedHosts: Set<String> = ALLOWED_HOSTS,
        connectionFactory: (URI) -> HttpURLConnection,
    ): HttpURLConnection {
        var address = validateUpdateUri(URI(url), allowedHosts)
        var activeHeaders = headers
        for (hop in 0..MAX_REDIRECTS) {
            val connection = connectionFactory(address)
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            activeHeaders.forEach(connection::setRequestProperty)
            val code = try {
                connection.responseCode
            } catch (e: Throwable) {
                connection.disconnect()
                throw e
            }
            if (code in REDIRECT_CODES) {
                if (hop >= MAX_REDIRECTS) {
                    connection.disconnect()
                    throw IOException("Too many redirects for $url")
                }
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                val nextRaw = location?.let { runCatching { address.resolve(it) }.getOrNull() }
                    ?: throw IOException("Bad redirect from ${address.host}")
                val next = validateUpdateUri(nextRaw, allowedHosts)
                if (!next.host.equals(address.host, ignoreCase = true) || next.port != address.port) {
                    activeHeaders = activeHeaders.filterKeys { key ->
                        SAFE_CROSS_ORIGIN_HEADERS.any { it.equals(key, ignoreCase = true) }
                    }
                }
                address = next
                continue
            }
            return connection
        }
        throw IOException("Too many redirects for $url")
    }

    private fun httpGet(url: String, headers: Map<String, String>): Answer {
        val connection = openHttps(url, headers, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
        try {
            // The status before the stream, or a 403 arrives as an empty IOException.
            val code = connection.responseCode
            if (code !in 200..299) {
                connection.errorStream?.close()
                return Answer(code, "")
            }
            return Answer(code, readTextLimited(connection.inputStream, MAX_FEED_BYTES))
        } finally {
            connection.disconnect()
        }
    }

    private const val TAG = "UpdateFeed"
    internal const val MAX_REDIRECTS = 5
    internal const val MAX_CHECKSUM_BYTES = 256 * 1024
    internal const val MAX_FEED_BYTES = 2 * 1024 * 1024
    internal const val CONNECT_TIMEOUT_MS = 8_000
    internal const val READ_TIMEOUT_MS = 20_000
    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    private val SAFE_FILE_PART = Regex("^[A-Za-z0-9._+-]{1,128}$")
    private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private val SAFE_CROSS_ORIGIN_HEADERS = setOf("User-Agent", "Accept")
    private val WINDOWS_RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )
    internal val ALLOWED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )
}

/** What the update popup lists under What's new: [Release.changes], or the notes cut into sentences. */
val Release.points: List<String> get() = changes.ifEmpty { UpdateFeed.sentences(notes) }
