package com.lumiere.app.desktop

import com.lumiere.app.online.OnlineSubtitles
import com.lumiere.app.online.OnlineSubtitlesStore
import com.lumiere.app.online.SubtitleCache
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import com.lumiere.app.data.RemoveAfterWatching
import com.lumiere.app.data.SettingsStore
import com.lumiere.app.data.Td
import com.lumiere.app.data.ThemeChoice
import com.lumiere.app.desktop.os.AppExit
import com.lumiere.app.desktop.os.DesktopLog
import com.lumiere.app.desktop.os.DesktopTransferNotifier
import com.lumiere.app.desktop.os.NativeFullscreen
import com.lumiere.app.desktop.os.NativeInventory
import com.lumiere.app.desktop.os.SingleInstance
import com.lumiere.app.desktop.os.StartupFailure
import com.lumiere.app.desktop.os.WindowMemory
import com.lumiere.app.desktop.os.WindowsTitleBar
import com.lumiere.app.desktop.os.UndecoratedFrame
import com.lumiere.app.desktop.os.WindowChromeMode
import com.lumiere.app.desktop.ui.LocalWindowChrome
import com.lumiere.app.desktop.ui.ResizeEdges
import com.lumiere.app.desktop.ui.WindowChrome
import com.lumiere.app.desktop.ui.WindowControlsFallback
import com.lumiere.app.ui.theme.Tone
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import com.lumiere.app.desktop.ui.DesktopShell
import com.lumiere.app.desktop.ui.ShellState
import com.lumiere.app.i18n.Translator
import com.lumiere.app.online.MetadataCache
import com.lumiere.app.online.MetadataStore
import com.lumiere.app.online.OnlineMetadata
import com.lumiere.app.platform.Background
import com.lumiere.app.ui.components.AppLogo
import com.lumiere.app.ui.theme.TmMaterialTheme
import com.lumiere.app.desktop.ui.ProvideFocusVisibility
import com.lumiere.app.desktop.ui.idleCursor
import com.lumiere.app.desktop.ui.WindowDropKind
import com.lumiere.app.desktop.ui.trackFocusVisibility
import com.lumiere.app.desktop.ui.windowDropTarget
import com.lumiere.app.ui.theme.rememberUiScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

import java.util.Locale
import kotlin.system.exitProcess

private const val QUIT_GRACE_MS = 3_000L

/** How long a fullscreen change is given to land before the window asks for the keyboard again. */
private const val FULLSCREEN_SETTLE_MS = 250L

fun main(args: Array<String>) {
    // Loads every native library, reports, exits: no window, no second instance check.
    args.firstOrNull(SelfTest::matches)?.let { exitProcess(SelfTest.run(it)) }
    // The trailer player's start, tried in a child process first (trailer/CefProbe): no window.
    if (args.firstOrNull() == com.lumiere.app.desktop.trailer.CefProbe.ARG) exitProcess(com.lumiere.app.desktop.trailer.CefProbe.child(args))
    com.lumiere.app.data.PerfLog.processStart
    // TDLib's Windows DLL needs the C++ runtime; take the bundled JVM's copy (see WindowsRuntime).
    WindowsRuntime.preload()
    // A second launch hands its arguments (a pressed Windows toast's tmplayer: link, later tg:
    // links) to the first and leaves.
    var raise: () -> Unit = {}
    // `--tv`, `--desktop`, `--fullscreen` (plan 8.7): the layout and full screen for this run.
    val launch = com.lumiere.app.desktop.ui.LaunchOptions.parse(args.toList())
    val handedOver: (List<String>) -> Unit = { forwarded ->
        java.awt.EventQueue.invokeLater {
            raise()
            // A media PC's autostart that finds Lumiere already open: its layout, in this window.
            com.lumiere.app.desktop.ui.LaunchOptions.parse(forwarded).layout?.let { com.lumiere.app.desktop.ui.BigScreen.override = it }
            // The launcher's actions (Continue watching, Downloads, Search) open their page in this window.
            com.lumiere.app.desktop.ui.LaunchOptions.parse(forwarded).go?.let { com.lumiere.app.desktop.ui.LaunchGo.pending.value = it }
            com.lumiere.app.desktop.os.ToastPresses.handle(forwarded)
        }
    }
    if (!SingleInstance.acquire(args.toList(), handedOver)) return
    // Only the first instance, so a second launch never rotates the log of the one running.
    DesktopLog.install(java.io.File(DesktopPaths.dataDir, "logs"))
    // An uncaught exception is written down while crash reports are off, to be offered on the next
    // start; before StartupFailure, whose handler runs this one first (DesktopCrashReports).
    DesktopCrashReports.watch(java.io.File(DesktopPaths.dataDir, "crash"))
    // Two runs in a row that crashed soon after opening: this one opens on Chats, not Home (HX8).
    val crashLoop = com.lumiere.app.data.CrashLoop(java.io.File(DesktopPaths.dataDir, "crash/early.txt"))
    val openOnChats = crashLoop.looping()
    if (openOnChats) System.err.println("W/Crash: crashed soon after opening twice in a row; opening on Chats rather than Home")
    run {
        val startedAt = System.nanoTime()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            crashLoop.note((System.nanoTime() - startedAt) / 1_000_000)
            previous?.uncaughtException(thread, error)
        }
        // Up long enough: the crashes before this run are forgotten.
        Thread({
            runCatching { Thread.sleep(com.lumiere.app.data.CrashLoop.EARLY_MS) }
            crashLoop.clean()
        }, "crash-loop-clean").apply { isDaemon = true }.start()
    }
    // Until the window is up, an error ends the launch out loud instead of leaving a process with
    // no window that holds the single instance lock (see StartupFailure).
    StartupFailure.install()
    try {
        // TDLib first: it opens its database on its own threads, and the settings read below is
        // the first of the process, about a tenth of a second of class loading and disk that the
        // database no longer waits behind. A failure in it is caught and shown at sign in, and
        // [DesktopCrashReports.watch] above already writes down anything uncaught.
        // The profile list (HX88) first: TDLib and every store open the open profile's folders and keys.
        com.lumiere.app.data.Accounts.open(java.io.File(DesktopPaths.dataDir, "accounts"))
        com.lumiere.app.platform.PlatformSecrets.codec = DesktopSecretCodec.create(DesktopPaths.dataDir)
        Td.start(DesktopPaths, desktopDeviceInfo(), desktopCredentials())
        DesktopPaths.unusableRoot?.let {
            com.lumiere.app.platform.Logger.w("Main", "storage location ${it.path} cannot be used now; this run uses the default folders")
        }
        // The crash reports switch next, so whatever fails from here on can be reported, and a
        // crash left from the last run is sent or asked about before anything else is built.
        DesktopCrashReports.launch(DesktopServices.settings)
        // A background job that throws is logged and reported (switch on), never left to the thread (HX10).
        com.lumiere.app.platform.JobFailures.report = DesktopCrashReports::handled
        // `-Dtmplayer.crashAtStart=true`: a launch that fails before the window, for testing that.
        DesktopCrashReports.crashAtStartIfAsked()
        // For the log only, and about 60 ms of resource lookups and JNA's loading on a cold start:
        // off the thread that has the window to build.
        Background.scope.launch { runCatching { NativeInventory.log() } }
        OnlineSubtitles.current = desktopOnlineSubtitles()
        val settings = DesktopServices.settings
        // The interface size for a viewer who never chose one, from the screen (see UiScale.forScreen).
        settings.unchosenUiScale = unchosenUiScale()
        // The kids lock (CP57), read once here for every list of chats in the process.
        com.lumiere.app.data.ChatGate.follow(settings)
        // The chats the viewer added (HX27), read once here for every list that browses.
        com.lumiere.app.data.AddedChats.follow(settings)
        // The viewer's corrections to names and groups, for every screen that arranges a chat.
        com.lumiere.app.data.VideoCorrections.follow(settings)
        // "Wrong title?" (N1): the process's sender, none without an inbox address in the build.
        com.lumiere.app.data.TitleReports.install(settings.titleLedger, BuildInfo.LOG_UPLOAD_URL)
        com.lumiere.app.data.TitleReports.flushSoon()
        // "Report a problem" and "Request a feature" written in the app (HX64), to the same inbox,
        // with the scrubbed log bundle when the viewer ticks it. A report that waited is tried once.
        com.lumiere.app.data.FeedbackReports.install(settings.feedbackDraft, BuildInfo.LOG_UPLOAD_URL) {
            com.lumiere.app.desktop.ui.SendLogs.bundleText()
        }
        com.lumiere.app.data.FeedbackReports.flushSoon()
        OnlineMetadata.current = desktopOnlineMetadata()
        // The intros the viewer marked in the player, kept here and sent nowhere.
        com.lumiere.app.online.UserSkipMarks.open(com.lumiere.app.online.FileSkipMarks(java.io.File(DesktopPaths.dataDir, "skip-marks.json")))
        // Home as it was last built, read now so its first frame finds it in memory (HomeCache).
        com.lumiere.app.data.HomeCache.file = java.io.File(DesktopPaths.dataDir, "home-cache.json")
        Background.scope.launch { runCatching { com.lumiere.app.data.HomeCache.preload() } }
        // And the chats opened most recently, so a cold start opens one of them at once (PageQueries).
        com.lumiere.app.data.PageQueries.store = com.lumiere.app.data.ChatGridDisk(java.io.File(DesktopPaths.dataDir, "chat-grids.json"))
        Background.scope.launch { runCatching { com.lumiere.app.data.PageQueries.preload() } }
        // Every store that keeps a profile's data is open now (HX88, review LOW 1): the first sweep
        // of a removed profile's folders may clear its keys and cache files from all of them.
        DesktopServices.watched
        DesktopServices.bookmarks
        com.lumiere.app.desktop.music.DesktopMusicRuntime.register()
        com.lumiere.app.data.Accounts.storesRegistered()
        // A profile's PIN (HX88): locked again on a switch, the app lock and a long absence (the
        // window minimised or hidden for more than a minute, WindowPresence).
        com.lumiere.app.data.ProfileUnlock.install()
        // The system's notifications and media controls follow the open profile's lock (HX88).
        com.lumiere.app.desktop.os.ProfileOutside.follow(Background.scope)
        // What an earlier run was in the middle of comes back paused, once there is an account to
        // ask TDLib about.
        // A storage move a crash or a kill cut short is finished first: it needs the settings store
        // and the disk, not TDLib, which is already starting over the new folders.
        Background.scope.launch { runCatching { DesktopStorage.relocation.resumePending() } }
        // The UI language: the Settings choice, else the system's, else English. The en-XA
        // pseudo-locale is for development runs only (-Dtmplayer.pseudo=true).
        Translator.pseudoEnabled = System.getProperty("tmplayer.pseudo") == "true"
        Background.scope.launch {
            settings.language.collect { saved -> Translator.select(saved, listOf(Locale.getDefault().toLanguageTag())) }
        }
        // Lighter pictures and Reduce motion (CP68) have no rows on a computer, but a backup made
        // on a phone can carry them, and they mean the same here.
        // Pictures are decoded at full size here and the carousel's can be a 4K screen wide (33 MB
        // decoded), past the phone's cap: a sixth of the heap, between 64 and 256 MB.
        com.lumiere.app.data.Thumbnails.budget(
            (Runtime.getRuntime().maxMemory() / 6).coerceIn(64L shl 20, 256L shl 20).toInt(),
        )
        Background.scope.launch { settings.lighterPictures.collect { com.lumiere.app.data.Thumbnails.light = it } }
        // In Low storage mode the stream warm-up brings the head and the index only
        // ([com.lumiere.app.player.StreamWarmup]). Allowed once the setting is known.
        Background.scope.launch {
            settings.lowStorageMode.collect { low ->
                com.lumiere.app.player.StreamWarmup.lowStorage = { low }
                com.lumiere.app.player.StreamWarmup.allowed = { true }
            }
        }
        // The viewer's choice, else the shared flag, else the OS's Animation effects (WP-50).
        Background.scope.launch {
            com.lumiere.app.desktop.ui.SystemDefaults.reduceMotion(settings, DesktopServices.prefs).collect { com.lumiere.app.ui.theme.Motion.reduced = it }
        }
        // `-Dtmplayer.lowend=true`: the low-end verdict, short of storage, for checking the card and the step.
        if (System.getProperty("tmplayer.lowend") == "true") {
            com.lumiere.app.data.DeviceFitOverride.forced = com.lumiere.app.data.DeviceFit(shortOfMemory = false, shortOfStorage = true)
        }
        // Each time a profile's client is signed in (the launch, a switch, a sign in after Add
        // account, HX88): its own queue, paused. Restore is safe to run twice.
        Background.scope.launch {
            Td.auth.map { it == com.lumiere.app.data.AuthState.Ready }.distinctUntilChanged().collect { ready ->
                if (ready) runCatching { DesktopServices.downloads.restore() }
            }
        }
        // "Remove after watching", for the life of the process: the grid, the player's button and the
        // player reaching the end all write the one watched list this reads.
        Background.scope.launch {
            RemoveAfterWatching(
                enabled = settings.removeAfterWatching,
                watched = DesktopServices.watched.watched,
                downloads = { settings.downloadsNow() },
                delete = { DownloadIndex.delete(settings, it) },
            ).run()
        }
        DesktopUpdates.configure()
        // Before anything can rewrite desktop.properties, which would drop the old update keys.
        Background.scope.launch { runCatching { DesktopUpdates.migrate(DesktopServices.prefs, settings) } }
        // Compose would end the process itself once the last window closes, with System.exit, which on
        // Linux can hang for good (see AppExit). It returns here instead, and AppExit ends it.
        // Who draws minimize, maximize and close: Windows gets an undecorated window with the app's
        // own buttons, a tiling Linux window manager gets the app's close and fullscreen buttons
        // over its plain window, everything else keeps the system's title bar (WindowChromeMode).
        // The Layout setting before the first frame, so a television never sees the desktop's
        // layout drawn first, then followed as Settings changes it.
        com.lumiere.app.desktop.ui.BigScreen.layout = DesktopServices.prefs.now.layout
        com.lumiere.app.desktop.ui.BigScreen.override = launch.layout
        launch.go?.let { com.lumiere.app.desktop.ui.LaunchGo.pending.value = it }
        Background.scope.launch {
            DesktopServices.prefs.state.collect { com.lumiere.app.desktop.ui.BigScreen.layout = it.layout }
        }
        val startFullscreen = launch.fullscreen ?: DesktopServices.prefs.now.startFullscreen
        com.lumiere.app.platform.Logger.i("Main", "layout: ${com.lumiere.app.desktop.ui.BigScreen.effective}, full screen at start: $startFullscreen")
        val chromeMode = WindowChromeMode.current(DesktopServices.prefs.now.systemTitleBar)
        com.lumiere.app.platform.Logger.i("Main", "window buttons: $chromeMode")
        val undecorated = chromeMode == WindowChromeMode.Custom
        application(exitProcessOnExit = false) {
            val windowState = remember { WindowMemory.load() }
            LaunchedEffect(windowState) { WindowMemory.follow(windowState) }
            // The window's state is the open profile's (HX88): a switch builds it again, so no page,
            // chat, player or search of one profile is ever drawn for the next. With one profile it
            // is made once, as before. Full screen is the window's, and carries over.
            val profiles = remember { com.lumiere.app.desktop.profiles.DesktopProfiles.flow() }
            val openProfile by remember(profiles) {
                profiles?.switcher?.profiles?.map { it.activeId } ?: kotlinx.coroutines.flow.flowOf(null)
            }.collectAsState(initial = profiles?.switcher?.profiles?.value?.activeId)
            val lastShell = remember { arrayOfNulls<ShellState>(1) }
            val shell = remember(openProfile) {
                ShellState(settings, DesktopServices.downloads, DesktopServices.watched, bookmarks = DesktopServices.bookmarks).also {
                    val before = lastShell[0]
                    if (before == null && openOnChats) it.go(com.lumiere.app.desktop.ui.Destination.Chats)
                    if (before != null) it.fullscreen = before.fullscreen
                    lastShell[0] = it

                }
            }
            // For what outlives a switch (the trailers' notices, a notification's press): the shell now.
            val shellNow = androidx.compose.runtime.rememberUpdatedState(shell)
            // A launcher action's place, taken once by whichever shell is up (WP-52).
            LaunchedEffect(shell) {
                com.lumiere.app.desktop.ui.LaunchGo.pending.collect { place ->
                    if (place == null) return@collect
                    com.lumiere.app.desktop.ui.LaunchGo.pending.value = null
                    com.lumiere.app.desktop.ui.LaunchGo.apply(place, shellNow.value)
                }
            }
            // In-app trailers (private/TRAILERS-PLAN.md, T4): nothing is looked at, downloaded or
            // started until a trailer is pressed; the fallback lines show as the window's notices.
            val trailerScope = androidx.compose.runtime.rememberCoroutineScope()
            val trailers = remember {
                com.lumiere.app.desktop.trailer.DesktopTrailers(
                    engine = com.lumiere.app.desktop.trailer.CefTrailerEngine(places = DesktopPaths::browserPlaces),
                    scope = trailerScope,
                    notify = { shellNow.value.notices.tryEmit(it) },
                    isOnline = { DesktopConnectivity.status.value != com.lumiere.app.data.NetworkStatus.Offline },
                )
            }
            // A card under the pointer or a key on it warms its stream (PlaybackWarmup, StreamWarmup).
            androidx.compose.runtime.DisposableEffect(shell) {
                com.lumiere.app.data.PlaybackWarmup.warmer = com.lumiere.app.data.PlaybackWarmup.Warmer { shell.warmStream(it) }
                onDispose { com.lumiere.app.data.PlaybackWarmup.warmer = null }
            }
            val quitNow = {
                // Saving is a courtesy; a failure there must never keep the app from closing.
                runCatching { WindowMemory.save(windowState) }
                // Should taking the window down hang (a native player that will not let go), the
                // process still ends.
                Thread {
                    Thread.sleep(QUIT_GRACE_MS)
                    AppExit.now()
                }.apply { isDaemon = true }.start()
                exitApplication()
            }
            // Every way out asks first while a download runs (WP-46): Keep running, Quit and pause,
            // Do not ask again (a device choice, in desktop.properties).
            val quitGuard = remember {
                com.lumiere.app.desktop.ui.QuitGuard(
                    running = { com.lumiere.app.data.OfflineDownloads.runningCount(com.lumiere.app.data.OfflineDownloads.active.value) },
                    skip = { DesktopServices.prefs.now.quitWithoutAsking },
                    rememberSkip = { DesktopServices.prefs.update { it.copy(quitWithoutAsking = true) } },
                    pauseAll = { com.lumiere.app.data.OfflineDownloads.pauseAll(DesktopServices.downloads) },
                )
            }
            val quit = { quitGuard.request(quitNow) }
            // The title follows the page and the video, and is only the name while a PIN profile is hidden (WP-51).
            val profileHidden by remember { com.lumiere.app.data.ProfileUnlock.hidden() }
                .collectAsState(initial = com.lumiere.app.desktop.os.ProfileOutside.hiddenNow())
            val windowTitle = com.lumiere.app.desktop.ui.WindowTitle.of(
                hidden = profileHidden,
                page = shell.destination.label,
                video = shell.nowPlaying?.item?.title,
                videoOwner = shell.nowPlaying?.owner,
            )
            // Focus drawn for the keyboard only: a click hides it, Tab and the arrows show it.
            com.lumiere.app.desktop.ui.FocusVisible.install()
            // A screen that throws is put away behind an error card, not the end of the app (HX10).
            val recovery = remember { com.lumiere.app.desktop.ui.WindowRecovery() }
            com.lumiere.app.desktop.ui.RecoveringWindow(
                recovery = recovery,
                onCloseRequest = quit,
                state = windowState,
                title = windowTitle,
                undecorated = undecorated,
                icon = rememberVectorPainter(AppLogo.Mark),
                // The open player hears its keys from the window too, wherever Compose's focus went
                // (PlayerKeyRoute).
                onPreviewKeyEvent = { shell.onPreviewKey(it) || com.lumiere.app.desktop.player.PlayerKeyRoute.onWindowKey(it) },
                onKeyEvent = shell::onKey,
            ) {
                // The layouts are made for 960 by 600 at the Default size, so the least the window
                // can be grows with the interface size, as far as the screen allows.
                val uiScale by rememberUiScale(settings)
                val hugeSize by remember { DesktopServices.prefs.state.map { it.hugeSize }.distinctUntilChanged() }.collectAsState(initial = DesktopServices.prefs.now.hugeSize)
                // The big-screen mode scales to the window it is given, so it asks for no more room.
                val bigScreen = com.lumiere.app.desktop.ui.BigScreen.on
                val sizeFactor = com.lumiere.app.desktop.ui.DesktopSize.of(uiScale, hugeSize).factor
                LaunchedEffect(sizeFactor, bigScreen) { window.minimumSize = minimumWindow(window, if (bigScreen) 1f else sizeFactor) }
                // Before the window is first shown, so one that opens maximized stops at the taskbar.
                if (undecorated) UndecoratedFrame.holdToWorkArea(window)
                DisposableEffect(window) {
                    val follow = object : java.awt.event.ComponentAdapter() {
                        override fun componentMoved(e: java.awt.event.ComponentEvent) = UndecoratedFrame.holdToWorkArea(window)
                    }
                    if (undecorated) window.addComponentListener(follow)
                    onDispose { window.removeComponentListener(follow) }
                }
                LaunchedEffect(Unit) {
                    if (!undecorated) return@LaunchedEffect
                    repeat(100) { if (!window.isDisplayable) delay(50) }
                    UndecoratedFrame.restoreCaptionStyles(window)
                    UndecoratedFrame.holdToWorkArea(window)
                }
                // Minimised or hidden for more than a minute, the open profile asks its PIN again
                // when the window is back (HX88); a window that only lost the focus is still shown.
                DisposableEffect(window) { onDispose(com.lumiere.app.desktop.profiles.WindowPresence.live.follow(window)) }
                // AWT's focus kept on Compose's content rather than the frame around it, and the
                // player told when a text field is being typed into (WindowKeyFocus, PlayerKeyRoute).
                DisposableEffect(window) {
                    val undo = com.lumiere.app.desktop.os.WindowKeyFocus.install(window)
                    com.lumiere.app.desktop.player.PlayerKeyRoute.textInput = { com.lumiere.app.desktop.os.WindowKeyFocus.textInputActive(window) }
                    onDispose {
                        undo()
                        com.lumiere.app.desktop.player.PlayerKeyRoute.textInput = { false }
                    }
                }
                val chrome = remember(window) {
                    if (!chromeMode.inApp) {
                        null
                    } else if (undecorated) {
                        WindowChrome(
                            mode = chromeMode,
                            window = window,
                            onMinimize = { windowState.isMinimized = true },
                            onToggleMaximize = {
                                UndecoratedFrame.holdToWorkArea(window)
                                windowState.placement = if (windowState.placement == WindowPlacement.Maximized) {
                                    WindowPlacement.Floating
                                } else {
                                    WindowPlacement.Maximized
                                }
                            },
                            onClose = quit,
                            maximized = { windowState.placement == WindowPlacement.Maximized },
                        )
                    } else {
                        // A tiling window manager sizes the window itself: the middle button is
                        // fullscreen, and there is nowhere to minimize to.
                        WindowChrome(
                            mode = chromeMode,
                            window = window,
                            onMinimize = null,
                            onToggleMaximize = { shell.fullscreen = !shell.fullscreen },
                            onClose = quit,
                            maximized = { shell.fullscreen },
                        )
                    }
                }
                // Windows 11 shows its Snap Layouts flyout over a maximize button it recognises: the hit
                // test answers for the app's own button (WP-51). Where it cannot be put in, the window
                // is as it was, and the system title bar stays a setting away.
                if (undecorated && chrome != null) {
                    LaunchedEffect(window, chrome) {
                        if (!com.lumiere.app.desktop.os.SnapLayouts.supported()) return@LaunchedEffect
                        repeat(100) { if (!window.isDisplayable) delay(50) }
                        val win32 = com.lumiere.app.desktop.os.SnapLayoutsWindows(window)
                        val logic = com.lumiere.app.desktop.os.SnapLayouts(
                            host = win32.host,
                            maximizeButton = { chrome.maximizeBounds },
                            onToggleMaximize = { javax.swing.SwingUtilities.invokeLater { chrome.onToggleMaximize() } },
                            onHover = { chrome.snapHover = it },
                        )
                        val installed = com.lumiere.app.desktop.os.SnapLayouts.install(logic, win32)
                        com.lumiere.app.platform.Logger.i("Main", "Snap Layouts hit test: ${installed.outcome}")
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            installed.close()
                        }
                    }
                }
                // Restart now asks before its helper starts; the quit itself is then not asked twice.
                DesktopServices.selfUpdate.quit = quitNow
                DesktopServices.selfUpdate.beforeQuit = quitGuard::request
                shell.quit = quit
                shell.minimize = if (undecorated) ({ windowState.isMinimized = true }) else null
                // Transfers show outside the window too, once there is a window for the taskbar bar.
                LaunchedEffect(Unit) {
                    DesktopStorage.closePlayer = { shellNow.value.closePlayer() }
                    DesktopTransferNotifier.raise = { java.awt.EventQueue.invokeLater { raise() } }
                    DesktopStorage.notifier = DesktopTransferNotifier.create({ window }) {
                        java.awt.EventQueue.invokeLater {
                            raise()
                            shellNow.value.go(com.lumiere.app.desktop.ui.Destination.Downloads)

                        }
                    }
                }
                // The update check, on every launch and before sign in too: the first one ten seconds
                // after the first frame, then every six hours while the window is open.
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    DesktopServices.updates.run()
                }
                // Fullscreen is the shell's to ask for and the window's to do. The window system is
                // asked directly where it can be (see NativeFullscreen); elsewhere Compose's placement
                // does it, and leaving goes back to whatever the window was before.
                val native = remember(window) { NativeFullscreen(window) }
                var beforeFullscreen by remember { mutableStateOf(WindowPlacement.Floating) }
                LaunchedEffect(shell.fullscreen) {
                    WindowMemory.freeze(WindowMemory.Hold.Fullscreen, shell.fullscreen)
                    if (native.set(shell.fullscreen)) return@LaunchedEffect
                    if (shell.fullscreen && windowState.placement != WindowPlacement.Fullscreen) {
                        beforeFullscreen = windowState.placement
                        windowState.placement = WindowPlacement.Fullscreen
                    } else if (!shell.fullscreen && windowState.placement == WindowPlacement.Fullscreen) {
                        windowState.placement = beforeFullscreen
                    }
                }
                // The change remaps the window, and the window system may hand it back without the
                // keyboard, or with AWT's focus on the frame rather than Compose's content (Esc and
                // Space then reach nothing until a click). Once it has settled, the keyboard goes
                // back to the content, raising the window first if it lost it; the player takes it
                // from there (PlayerScreen, PlayerKeyRoute).
                var fullscreenSeen by remember { mutableStateOf(shell.fullscreen) }
                LaunchedEffect(shell.fullscreen) {
                    if (fullscreenSeen == shell.fullscreen) return@LaunchedEffect
                    fullscreenSeen = shell.fullscreen
                    delay(FULLSCREEN_SETTLE_MS)
                    if (!window.isShowing) return@LaunchedEffect
                    if (!window.isActive) window.toFront()
                    com.lumiere.app.desktop.os.WindowKeyFocus.focus(window)
                }
                // "Start in full screen", `--fullscreen` and `--tv`: once the window is shown, so the
                // window system is asked directly (NativeFullscreen) and leaving it later undoes
                // what was done rather than a placement nobody set.
                LaunchedEffect(Unit) {
                    if (!startFullscreen) return@LaunchedEffect
                    repeat(100) { if (!window.isDisplayable) delay(50) }
                    shell.fullscreen = true
                }
                raise = {
                    window.isVisible = true
                    if (window.extendedState and java.awt.Frame.ICONIFIED != 0) {
                        window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv()
                    }
                    window.toFront()
                    com.lumiere.app.desktop.os.WindowKeyFocus.focus(window)
                }
                // The first frame is on screen: later launches may hand over to this one now.
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    SingleInstance.markReady()
                    StartupFailure.started()
                    // `-Dtmplayer.crashAfterWindow=true`: an uncaught exception with the window up.
                    DesktopCrashReports.crashAfterWindowIfAsked()
                }
                DesktopTheme(settings) {
                    val colors = MaterialTheme.colorScheme
                    LaunchedEffect(colors.background, colors.onBackground) {
                        if (undecorated) return@LaunchedEffect
                        // The handle exists once the window is shown, which is just after the first frame.
                        repeat(100) { if (!window.isDisplayable) delay(50) }
                        WindowsTitleBar.apply(
                            window,
                            dark = colors.background.luminance() < 0.5f,
                            caption = colors.background.toArgb() and 0xFFFFFF,
                            text = colors.onBackground.toArgb() and 0xFFFFFF,
                        )
                    }
                    // A television in full screen has no window buttons: nothing to drag, nothing to
                    // minimise, and the remote leaves full screen with Back.
                    CompositionLocalProvider(LocalWindowChrome provides if (bigScreen && shell.fullscreen) null else chrome) {
                        // The pointer hides while it rests in the big-screen mode (IdleCursor).
                        Box(
                            Modifier.fillMaxSize().trackFocusVisibility().idleCursor(bigScreen).windowDropTarget { kind ->
                                when (kind) {
                                    is WindowDropKind.Link -> shell.searchEverywhere(kind.text)
                                    is WindowDropKind.Backup -> {
                                        shell.go(com.lumiere.app.desktop.ui.Destination.Settings)
                                        shell.notices.tryEmit(com.lumiere.app.i18n.L.windowDropBackup)
                                    }
                                    WindowDropKind.Unsupported -> shell.notices.tryEmit(com.lumiere.app.i18n.L.windowDropNotSupported)
                                }
                            },
                        ) {
                            com.lumiere.app.desktop.ui.ShellOrFailure(
                                recovery,
                                onTryAgain = { shell.closePlayer() },
                                onSettings = {
                                    shell.closePlayer()
                                    shell.go(com.lumiere.app.desktop.ui.Destination.Settings)
                                },
                            ) {
                                CompositionLocalProvider(com.lumiere.app.ui.online.LocalTrailerOpener provides trailers) {
                                DesktopShell(shell) { request, close ->
                                    PlayerHost(
                                        request = request,
                                        onClose = {
                                            // A television stays full screen between videos.
                                            if (!com.lumiere.app.desktop.ui.BigScreen.on) shell.fullscreen = false
                                            close()
                                        },
                                        settings = settings,
                                        fullscreen = shell.fullscreen,
                                        onToggleFullscreen = { shell.fullscreen = !shell.fullscreen },
                                        onToggleAlwaysOnTop = { window.isAlwaysOnTop = !window.isAlwaysOnTop },
                                        onQuit = quit,
                                        onRaise = raise,
                                        onFreeUpSpace = {
                                            if (!com.lumiere.app.desktop.ui.BigScreen.on) shell.fullscreen = false
                                            shell.freeUpSpace()
                                        },
                                    )
                                }
                                }
                            }
                            // Over the page as before, but only while the open profile's shell is what
                            // shows (HX88): never over its PIN or the picker, and keyed on the open
                            // profile, so a trailer or a report never carries over a switch.
                            if (com.lumiere.app.ui.lock.profileShellShown(profiles)) {
                                androidx.compose.runtime.key(openProfile) {
                                    // The trailer's consent, download and sheet, over the detail page.
                                    com.lumiere.app.desktop.trailer.DesktopTrailerHost(trailers, window)
                                    // "Wrong title?" and the question after a rename (N1): over the page, so it outlives the pane whose rename asked it.
                                    com.lumiere.app.ui.components.TitleReportHost()
                                }
                            }
                            // Nothing on screen with a page header (sign in, the PIN pad): the
                            // buttons on their own, top right. The player has its own in its bar.
                            if (!shell.playerUp || recovery.failure != null) WindowControlsFallback(Modifier.align(Alignment.TopEnd))
                            // A crash from the last run, signed in or not (DesktopCrashReports).
                            com.lumiere.app.desktop.ui.CrashQuestionHost(settings)
                            // Closing with a download running (WP-46).
                            com.lumiere.app.desktop.ui.QuitQuestionHost(quitGuard)
                            // Undecorated and floating: a hairline for the edge the system no
                            // longer draws, and the edges to resize by.
                            if (undecorated && windowState.placement == WindowPlacement.Floating && !shell.fullscreen) {
                                val hairline = with(LocalDensity.current) { 1.toDp() }
                                Box(Modifier.fillMaxSize().border(hairline, Tone.outline))
                                ResizeEdges(window)
                            }
                        }
                    }
                }
            }
        }
    } catch (e: Throwable) {
        StartupFailure.report(e)
    }
    // TDLib's, libmpv's and D-Bus's threads are not daemons; with the window gone, nothing is left
    // that should keep the process alive.
    AppExit.now()
}

/**
 * [com.lumiere.app.data.UiScale.forScreen] for the screen the window opens on: the default one, in
 * the units the window's size is in (pixels over the system's scaling). Default without a screen.
 */
private fun unchosenUiScale(): com.lumiere.app.data.UiScale = runCatching {
    val screen = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
    com.lumiere.app.data.UiScale.forScreen(screen.width, screen.height)
}.getOrDefault(com.lumiere.app.data.UiScale.Default).also {
    com.lumiere.app.platform.Logger.i("Main", "interface size when none is chosen: $it")
}

/** 960 by 600 at [factor], no larger than the usable part of the screen [window] is on. */
private fun minimumWindow(window: java.awt.Window, factor: Float): java.awt.Dimension {
    val config = window.graphicsConfiguration
        ?: return com.lumiere.app.desktop.ui.WindowFloor.minimum(factor, Int.MAX_VALUE, Int.MAX_VALUE).let { java.awt.Dimension(it.first, it.second) }
    val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
    val bounds = config.bounds
    // Down to 800 by 480 on a small or scaled screen (WP-51), where the layouts scroll.
    val (width, height) = com.lumiere.app.desktop.ui.WindowFloor.minimum(
        factor,
        bounds.width - insets.left - insets.right,
        bounds.height - insets.top - insets.bottom,
    )
    return java.awt.Dimension(width, height)
}

/**
 * The theme the Settings choice asks for. "System" follows the OS (SystemAppearance: Windows,
 * macOS, and on Linux the desktop portal or gsettings) and changes with it while the app runs;
 * where the OS says nothing, dark, which is the right default for a window that plays video.
 * Drawn at the viewer's interface size.
 */
@Composable
fun DesktopTheme(settings: SettingsStore, content: @Composable () -> Unit) {
    val choice by settings.themeChoice.collectAsState(initial = ThemeChoice.Default)
    val systemDark by com.lumiere.app.desktop.os.SystemAppearance.dark.collectAsState()
    val dark = choice.isDark(systemDark)
    // The Pure black switch, wherever the window is dark, System on a dark desktop included.
    val pureBlack by settings.pureBlack.collectAsState(initial = false)
    val black = com.lumiere.app.data.pureBlackGround(choice, pureBlack, systemDark)
    // The interface size (CP59) for the whole window, the player's controls included; the video
    // fills whatever space it is given, so it is the same at every size.
    val scale by rememberUiScale(settings)
    val accent by settings.accent.collectAsState(initial = com.lumiere.app.data.Accent.Default)
    val customAccent by settings.customAccent.collectAsState(initial = null)
    val highContrast by remember(settings) { com.lumiere.app.desktop.ui.SystemDefaults.highContrast(settings, DesktopServices.prefs) }
        .collectAsState(initial = false)
    val desktopPrefs by DesktopServices.prefs.state.collectAsState()
    val textScale by com.lumiere.app.desktop.os.SystemAccessibility.reading.collectAsState()
    val typeface by settings.typeface.collectAsState(initial = com.lumiere.app.data.AppTypeface.Default)
    TmMaterialTheme(dark = dark, black = black, accent = accent, customAccent = customAccent, highContrast = highContrast, typeface = typeface) {
        // The big-screen mode (plan 8.7) sizes the whole window for a sofa's distance (TvScale).
        ProvideFocusVisibility { com.lumiere.app.desktop.ui.ProvideInterfaceScale(scale, com.lumiere.app.desktop.ui.BigScreen.on, desktopPrefs.hugeSize, textScale.textScale, content) }
    }
}

/**
 * Online subtitles with this build's OpenSubtitles key: the account beside the settings in the
 * data directory, the cache in the cache directory. A build without a key gets one that says so.
 */
internal fun desktopOnlineSubtitles(): OnlineSubtitles = OnlineSubtitles(
    apiKey = BuildInfo.OPENSUBTITLES_API_KEY,
    msoneKey = BuildInfo.MSONE_GATEWAY_KEY,
    store = OnlineSubtitlesStore(java.io.File(DesktopPaths.dataDir, "online-subtitles.properties"), requireEncrypted = true),
    cache = SubtitleCache(java.io.File(DesktopPaths.cacheDir, "online-subtitles")),
    appVersion = BuildInfo.VERSION,
    picks = com.lumiere.app.online.SubtitlePicks(java.io.File(DesktopPaths.dataDir, "online-subtitle-picks.json")),
).also { online -> Background.scope.launch { runCatching { online.cache.prune() } } }

/**
 * Posters and overviews with this build's TMDB key: the switches beside the settings in the data
 * directory, the answers and pictures in the cache directory. Off until the viewer turns it on.
 */
internal fun desktopOnlineMetadata(): OnlineMetadata = OnlineMetadata(
    buildKey = BuildInfo.TMDB_API_KEY,
    store = MetadataStore(java.io.File(DesktopPaths.dataDir, "online-metadata.properties"), requireEncrypted = true),
    cache = MetadataCache(java.io.File(DesktopPaths.cacheDir, "online-metadata")),
    appVersion = BuildInfo.VERSION,
    omdbKey = BuildInfo.OMDB_API_KEY,
).also { metadata -> Background.scope.launch { runCatching { metadata.warmUp() }; runCatching { metadata.cache.prune() } } }
