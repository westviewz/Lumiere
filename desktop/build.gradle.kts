import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// TMPlayer for Windows and Linux (Part B of the 2026-10-03 plan): a Compose Desktop front
// end over :core, playing through libmpv (mediamp).
//
// Release packaging: the MSI comes straight from the Compose plugin (jpackage). The Linux AppImage
// and tarball are built by desktop/packaging/linux/package.sh over createDistributable's app
// image, because jpackage's own .desktop file cannot carry StartupWMClass or the full category
// list. The plugin's deb and rpm still work for local builds, but are not released.

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.test.retry)
}

kotlin { jvmToolchain(21) }

// The release passes the tag's x.y.z (-PdesktopVersion=1.18.0). Anything else is a development
// build, numbered below every release so that its MSI never blocks the upgrade to a real one.
val desktopVersion: String = providers.gradleProperty("desktopVersion").getOrElse("1.0.0-dev")

// The version the installers carry, under the release numbering (docs/RELEASING.md, and
// ReleaseVersion.installerVersion in :core, which a desktop test holds this to): major.minor and
// patch*100 + stage, where a test version vX.Y.Z-beta.N is stage N, the release 99 and anything
// else (-dev, -ci.N, -test.N) 0. 1.28.2-beta.1 is 1.28.201 and 1.28.2 is 1.28.299, so Windows
// Installer, which compares only three fields, the third up to 65535, orders a test version
// between the release before it and its own release. jpackage wants a plain x.y.z.
val installerVersion: String = run {
    val name = desktopVersion.trim().removePrefix("v").substringBefore('+')
    val fields = name.substringBefore('-').split('.').map { it.toIntOrNull() }
    require(fields.size == 3 && fields.all { it != null }) { "desktopVersion $desktopVersion is not x.y.z or x.y.z-suffix" }
    val (major, minor, patch) = fields.map { it!! }
    val suffix = name.substringAfter('-', "")
    val stage = when {
        suffix.isEmpty() -> 99
        else -> Regex("""beta\.(\d+)""").matchEntire(suffix)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..98 } ?: 0
    }
    require(major <= 255 && minor <= 255 && patch * 100 + stage <= 65535) { "desktopVersion $desktopVersion does not fit an MSI version" }
    "$major.$minor.${patch * 100 + stage}"
}
val packagingDir = layout.projectDirectory.dir("packaging")

// The same local.properties the Android build reads, for the same Telegram API credentials.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Which runtime this build ships in ~/.local/share/TMPlayer/natives (os/NativeRefresh): the SHA-256 of
// the pinned natives' lines in natives/linux-2-35/PINS.txt, so it changes exactly when a shipped
// library does, not with the app version. Blank for a build that swaps none in (nothing is refreshed).
// Set below, where the pins are read; the build info task reads it lazily.
var linuxNativesId = ""

// Credentials and version reach the app as a generated object, the desktop's BuildConfig.
val generateBuildInfo = tasks.register("generateBuildInfo") {
    val out = layout.buildDirectory.dir("generated/buildinfo")
    val apiId = localProps.getProperty("TG_API_ID") ?: "0"
    val apiHash = localProps.getProperty("TG_API_HASH") ?: ""
    // Optional: without it the desktop hides online subtitles, as the Android build does.
    val openSubtitlesKey = localProps.getProperty("OPENSUBTITLES_API_KEY") ?: System.getenv("OPENSUBTITLES_API_KEY") ?: ""
    inputs.property("apiId", apiId)
    inputs.property("apiHash", apiHash)
    inputs.property("openSubtitlesKey", openSubtitlesKey)
    // Optional: without it the desktop does not offer MSone's subtitles, as on Android.
    val msoneKey = localProps.getProperty("MSONE_GATEWAY_KEY") ?: System.getenv("MSONE_GATEWAY_KEY") ?: ""
    inputs.property("msoneKey", msoneKey)
    // Optional: without it films get no posters, as on Android; shows still come from TVmaze.
    val tmdbKey = localProps.getProperty("TMDB_API_KEY") ?: System.getenv("TMDB_API_KEY") ?: ""
    inputs.property("tmdbKey", tmdbKey)
    // Optional: without it a detail page shows the provider's own score alone, as on Android.
    val omdbKey = localProps.getProperty("OMDB_API_KEY") ?: System.getenv("OMDB_API_KEY") ?: ""
    inputs.property("omdbKey", omdbKey)
    // Optional: without it the desktop has nowhere to send a crash report, and Settings and the
    // setup never offer the switch, as on Android. The desktop's own Sentry project first
    // (tmplayer-desktop), else the phone's; a blank value counts as none.
    val sentryDsn = listOf("SENTRY_DSN_DESKTOP", "SENTRY_DSN")
        .flatMap { listOf(localProps.getProperty(it), System.getenv(it)) }
        .firstOrNull { !it.isNullOrBlank() }
        .orEmpty()
    inputs.property("sentryDsn", sentryDsn)
    // Optional: the log inbox's address (workers/log-inbox), as on Android. Empty hides "Wrong title?"
    // and the question after a rename; an address that is not https counts as none.
    val logUploadUrl = (localProps.getProperty("LOG_UPLOAD_URL") ?: System.getenv("LOG_UPLOAD_URL") ?: "").trim()
    inputs.property("logUploadUrl", logUploadUrl)
    inputs.property("version", desktopVersion)
    inputs.property("installerVersion", installerVersion)
    inputs.property("nativesId", providers.provider { linuxNativesId })
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile.resolve("com/lumiere/app/desktop").apply { mkdirs() }
        dir.resolve("BuildInfo.kt").writeText(
            """
            |package com.lumiere.app.desktop
            |
            |internal object BuildInfo {
            |    const val VERSION = "$desktopVersion"
            |    const val INSTALLER_VERSION = "$installerVersion"
            |    const val TG_API_ID = $apiId
            |    const val TG_API_HASH = "$apiHash"
            |    const val OPENSUBTITLES_API_KEY = "$openSubtitlesKey"
            |    const val MSONE_GATEWAY_KEY = "$msoneKey"
            |    const val TMDB_API_KEY = "$tmdbKey"
            |    const val OMDB_API_KEY = "$omdbKey"
            |    const val SENTRY_DSN = "$sentryDsn"
            |    const val LOG_UPLOAD_URL = "$logUploadUrl"
            |    const val NATIVES_ID = "$linuxNativesId"
            |}
            |""".trimMargin(),
        )
    }
}
kotlin.sourceSets.main { kotlin.srcDir(generateBuildInfo) }

// The Android promo build's demo library (plain Kotlin over :core), for the desktop's promo shots.
kotlin.sourceSets.test { kotlin.srcDir("../app/src/promo/shared") }

// The tests ask for less motion themselves (Motion.reduced); the machine's own setting stays out
// of them, since the macOS and Windows CI runners have animations off and Linux has none.
tasks.withType<Test>().configureEach {
    systemProperty("tmplayer.systemReducedMotion", "false")
    // On CI only, a failed test runs again (twice at most) before the run is red: a frame that came
    // late on a loaded runner is not a bug. Over 25 failures is a real break and is not retried.
    if (System.getenv("CI") != null) {
        retry {
            maxRetries.set(2)
            maxFailures.set(25)
            failOnPassedAfterRetry.set(false)
        }
    }
}

val mpvRuntime = libs.mediamp.runtime.windows.x64
val tdlibKeep = "windows/x64/"
// The name is the transform's cache identity: change it whenever the transform's output changes.
val jarsStored: Attribute<Boolean> = Attribute.of("com.lumiere.app.jarsStoredV3", Boolean::class.javaObjectType)

abstract class StoreRuntimeJars : TransformAction<StoreRuntimeJars.Params> {
    interface Params : TransformParameters {
        @get:Input
        val keep: Property<String>
    }

    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val input: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val jar = input.get().asFile
        if (!jar.name.endsWith(".jar")) {
            outputs.file(input)
            return
        }
        val tdlib = jar.name.startsWith("tdl-coroutines-jvm")
        val keep = parameters.keep.get()
        ZipFile(jar).use { zin ->
            ZipOutputStream(outputs.file(jar.name).outputStream().buffered()).use { zout ->
                zout.setLevel(Deflater.NO_COMPRESSION)
                for (entry in zin.entries()) {
                    if (tdlib && Regex("^(linux|macos|windows)/").containsMatchIn(entry.name) && !entry.isDirectory && !entry.name.startsWith(keep)) continue
                    val bytes = if (entry.isDirectory) ByteArray(0) else zin.getInputStream(entry).use { it.readBytes() }
                    val crc = CRC32().apply { update(bytes) }
                    zout.putNextEntry(
                        ZipEntry(entry.name).apply {
                            time = entry.time
                            method = ZipEntry.STORED
                            if (!entry.isDirectory) {
                                size = bytes.size.toLong()
                                compressedSize = bytes.size.toLong()
                                this.crc = crc.value
                            } else {
                                size = 0
                                compressedSize = 0
                                this.crc = 0
                            }
                        },
                    )
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
        }
    }
}

dependencies {
    attributesSchema { attribute(jarsStored) }
    artifactTypes.getByName("jar") { attributes.attribute(jarsStored, false) }
    registerTransform(StoreRuntimeJars::class) {
        from.attribute(jarsStored, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
        to.attribute(jarsStored, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
        parameters.keep.set(tdlibKeep)
    }
}
configurations.named("runtimeClasspath") {
    attributes.attribute(jarsStored, true)
    // The extended icon set (38 MB) only arrives through mediamp, which never touches it. The app
    // draws its own icons, TmIcons.
    exclude(group = "org.jetbrains.compose.material", module = "material-icons-extended")
    exclude(group = "org.jetbrains.compose.material", module = "material-icons-extended-desktop")
    exclude(group = "androidx.compose.material", module = "material-icons-extended")
    exclude(group = "androidx.compose.material", module = "material-icons-extended-desktop")
    // mediamp's published desktop modules also list Compose's UI test kit as a runtime dependency,
    // which drags JUnit, Hamcrest and kotlinx-coroutines-test into the package. None of its classes
    // reference them, and coroutines-test registers a ServiceLoader handler that, once ProGuard has
    // removed its class, kills the app on the first uncaught coroutine error. The tests resolve
    // their own copies through testRuntimeClasspath.
    exclude(group = "org.jetbrains.compose.ui", module = "ui-test")
    exclude(group = "org.jetbrains.compose.ui", module = "ui-test-desktop")
    exclude(group = "org.jetbrains.compose.ui", module = "ui-test-junit4")
    exclude(group = "org.jetbrains.compose.ui", module = "ui-test-junit4-desktop")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-test")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-test-jvm")
    exclude(group = "junit", module = "junit")
    exclude(group = "org.hamcrest")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":ui"))
    implementation(compose.desktop.currentOs)
    implementation(libs.cmp.material3)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.appdirs)
    implementation(libs.zxing.core)
    implementation(libs.mediamp.api)
    implementation(libs.mediamp.mpv)
    // libmpv and its FFmpeg for the OS being built on, and only that one: installers are made on
    // the matching host anyway, and each runtime is 30 to 75 MB the other two would never load.
    runtimeOnly(mpvRuntime)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    implementation(libs.filekit.dialogs.compose)
    // In-app trailers (ui/TrailerEngine.kt): JCEF's Java API and loader only. Chromium is
    // downloaded on the first trailer, with consent. JOGL and GlueGen serve JCEF's off-screen
    // mode, which TMPlayer does not use (its browser is a windowed one), so they stay out: 5.5 MB.
    implementation(libs.jcefmaven) {
        exclude(group = "me.friwi", module = "jogl-all")
        exclude(group = "me.friwi", module = "gluegen-rt")
    }
    // The Cast protocol's messages are JSON (CP73). Already on the runtime classpath through
    // :core's jvm target; named here so the cast client compiles against it.
    implementation(libs.json)
    // Crash reports, only once the viewer turns them on (DesktopCrashReports): the plain JVM SDK,
    // with no integration of its own beyond the uncaught exception handler.
    implementation(libs.sentry)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // ComposeUiTest: the browse keyboard and the player's mouse driven off screen.
    testImplementation(libs.cmp.ui.test.junit4)
}

// The player on its own, over a file on disk, for working on it without a Telegram account:
// ./gradlew :desktop:runPlayerDev --args="--file /path/to/clip.mkv"
tasks.register<JavaExec>("runPlayerDev") {
    group = "application"
    description = "Plays a local video through the desktop PlayerScreen (pass --args=\"--file <path>\")."
    mainClass.set("com.lumiere.app.desktop.player.DevPlayerMainKt")
    classpath = project.extensions.getByType<JavaPluginExtension>().sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("-Dsun.java2d.uiScale.enabled=true")
}

// The trailer player on its own (trailer/DevTrailerMain.kt), for a real Windows, Linux or Mac:
// ./gradlew :desktop:runTrailerSmoke --args="--dir /tmp/tm-browser [--natives <jar>] [--key <id>]"
tasks.register<JavaExec>("runTrailerSmoke") {
    group = "application"
    description = "Installs the trailer player into --dir, plays a trailer and ends 0 once it plays."
    mainClass.set("com.lumiere.app.desktop.trailer.DevTrailerMainKt")
    classpath = project.extensions.getByType<JavaPluginExtension>().sourceSets["main"].runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("--add-opens=java.desktop/sun.awt=ALL-UNNAMED", "--add-opens=java.desktop/java.awt.peer=ALL-UNNAMED")
    providers.gradleProperty("cefLog").orNull?.let { jvmArgs("-Dtmplayer.cefLog=$it") }
}

// ProGuard writes every jar it produces deflated again, which would undo StoreRuntimeJars for the
// release image. So each output jar is rewritten with its entries stored, as the transform does.
tasks.matching { it.name == "proguardReleaseJars" }.configureEach {
    doLast {
        outputs.files.asFileTree.matching { include("**/*.jar") }.forEach { jar ->
            val tmp = File(jar.path + ".stored")
            ZipFile(jar).use { zin ->
                ZipOutputStream(tmp.outputStream().buffered()).use { zout ->
                    for (entry in zin.entries()) {
                        val bytes = if (entry.isDirectory) ByteArray(0) else zin.getInputStream(entry).use { it.readBytes() }
                        zout.putNextEntry(
                            ZipEntry(entry.name).apply {
                                time = entry.time
                                method = ZipEntry.STORED
                                size = bytes.size.toLong()
                                compressedSize = bytes.size.toLong()
                                crc = CRC32().apply { update(bytes) }.value
                            },
                        )
                        zout.write(bytes)
                        zout.closeEntry()
                    }
                }
            }
            Files.move(tmp.toPath(), jar.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

// Every class of the app's own code in ProGuard's jars must load and link with the verifier on
// (ClassLinkCheck). ProGuard computes each method's stack map frames again, and in 1.28.1 it wrote
// frames the JVM refused for SeriesKt (HX1): the desktop app crashed on the first show it drew.
// Run on the jars alone, as the app's classpath, before any release image or installer is made;
// the packaged app's --self-test checks the same again on its bundled runtime.
val verifyReleaseClasses = tasks.register<JavaExec>("verifyReleaseClasses") {
    group = "verification"
    description = "Links every com.lumiere.app class of the ProGuard output with the bytecode verifier on."
    dependsOn("proguardReleaseJars")
    mainClass.set("com.lumiere.app.desktop.ClassLinkCheck")
    classpath(provider { tasks.getByName("proguardReleaseJars").outputs.files.asFileTree.matching { include("**/*.jar") } })
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("-Djava.awt.headless=true")
    val marker = layout.buildDirectory.file("verify-release-classes/passed")
    outputs.file(marker)
    doLast { marker.get().asFile.writeText("passed\n") }
}
tasks.matching { it.name == "createReleaseDistributable" || it.name.startsWith("packageRelease") }.configureEach {
    dependsOn(verifyReleaseClasses)
}

// LICENSE, the OpenSSL permission, the third-party notices and the fonts' OFL travel inside the
// app image, so the MSI, the tarball, the AppImage and the AUR package all carry them without each
// packaging step copying them again. Compose copies appResourcesRootDir/common into the image's app/resources
// (lib/app/resources on Linux) and names that folder in the compose.application.resources.dir
// system property, which is where the About screen reads them from.
val legalResources = layout.buildDirectory.dir("legal-resources")
val syncLegalResources = tasks.register<Sync>("syncLegalResources") {
    from(
        rootProject.file("LICENSE"),
        rootProject.file("LICENSE-OPENSSL-EXCEPTION.md"),
        rootProject.file("THIRD_PARTY_NOTICES.md"),
    )
    // The OFL text and copyright lines of the Noto fonts :ui bundles for scripts the system lacks.
    from(project(":ui").file("src/jvmMain/resources/fonts/OFL.txt")) { rename { "OFL-Noto.txt" } }
    into(legalResources.map { it.dir("common") })
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(syncLegalResources) }

compose.desktop {
    application {
        mainClass = "com.lumiere.app.desktop.MainKt"
        jvmArgs += listOf("-Dsun.java2d.uiScale.enabled=true")
        // The trailer player (JCEF, trailer/CefTrailerEngine) reaches AWT's peers for its native window.
        jvmArgs += listOf("--add-opens=java.desktop/sun.awt=ALL-UNNAMED", "--add-opens=java.desktop/java.awt.peer=ALL-UNNAMED")
        // The release image (createReleaseDistributable, packageReleaseMsi) runs ProGuard over the
        // classpath to drop code nothing reaches: Compose, Material, coroutines and the big
        // libraries are mostly unused. Names are kept and optimisation is off, because the risk is in
        // reflection and JNI, not in size. desktop/proguard-rules.pro says what must survive.
        buildTypes.release.proguard {
            isEnabled.set(true)
            obfuscate.set(false)
            optimize.set(false)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "Lumiere"
            packageVersion = desktopVersion.removePrefix("v").substringBefore('-').substringBefore('+')
            vendor = "Lumiere"
            description = "Unofficial Telegram media player"
            copyright = "GPL-3.0-or-later"
            licenseFile.set(rootProject.file("LICENSE"))
            appResourcesRootDir.set(legalResources)
            modules("jdk.unsupported", "jdk.net")
            windows {
                iconFile.set(packagingDir.file("icons/lumiere.ico"))
                // Start menu folder, desktop shortcut, installed under %LOCALAPPDATA% without an
                // administrator prompt. The upgrade code never changes: it is what lets a newer
                // MSI replace an older one instead of installing beside it.
                menu = true
                menuGroup = "Lumiere"
                shortcut = true
                perUserInstall = true
                // %LOCALAPPDATA%\Lumiere App, not %LOCALAPPDATA%\Lumiere: that one is where the
                // app keeps its sign in, settings and cache, and jpackage's MSI deletes its whole
                // install folder on uninstall, which every upgrade runs first (issue #7). One level:
                // jpackage cannot make a per user MSI into a nested folder such as Programs\Lumiere.
                installationPath = "Lumiere App"
                dirChooser = false
                upgradeUuid = "6f1d3c0e-2b8a-4b7e-9d2c-7a1e5f4c3b21"
                // The ProductVersion that orders a test version between the release before it and
                // its own release, so every step (stable to test, test to test, test to stable) is
                // an upgrade. msi-update.ps1 and the CI self-test check for this number.
                msiPackageVersion = installerVersion
                exePackageVersion = installerVersion
            }
        }
    }
}

// Windows MSI cab compression. The jars inside the app image are stored uncompressed, so the
// cabinet inside the MSI is the only place the bytes get squeezed. jpackage's own main.wxs has no
// CompressionLevel on its Media element, which leaves WiX at the mszip default, and jpackage
// offers no hook to change it. Its --resource-dir does let a main.wxs of our own replace the
// built-in one, and Compose passes extra arguments through freeArgs after its own, so desktop/packaging/windows/main.wxs is the stock file for the JDK we build
// with plus CompressionLevel="high" (LZX). Only the MSI tasks get it, and only on a Windows
// host, because that is the only place the WiX step runs.
if (org.gradle.internal.os.OperatingSystem.current().isWindows) {
    tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>()
        .matching { it.targetFormat == TargetFormat.Msi }
        .configureEach {
            freeArgs.addAll(
                "--resource-dir",
                layout.projectDirectory.dir("packaging/windows").asFile.absolutePath,
            )
        }
}
