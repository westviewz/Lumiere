package com.lumiere.app.desktop.os

import com.lumiere.app.i18n.L
import com.lumiere.app.platform.CoalescingTransferNotifier
import com.lumiere.app.platform.NoTransferNotifier
import com.lumiere.app.platform.TransferNotifier
import com.lumiere.app.platform.TransferNotifier.Kind
import com.lumiere.app.player.StreamStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The desktop's [TransferNotifier]: D-Bus notifications and the dock on Linux, toasts and the
 * taskbar button on Windows, nothing elsewhere; always behind the shared
 * [CoalescingTransferNotifier] policy, whose byte weighted [CoalescingTransferNotifier.aggregate]
 * drives the one bar on the app's icon.
 *
 * Creating one is cheap: the session bus, the notification server and the PowerShell host are all
 * reached for on the first notification, not before.
 */
object DesktopTransferNotifier {

    /**
     * @param window the main window, whose taskbar button carries the Windows progress bar; null
     *   while there is none.
     * @param onOpenDownloads what pressing "Show Downloads" on a Linux notification, or a finished
     *   transfer's toast on Windows, does: raise the window and go to the Downloads page. Called on
     *   a D-Bus thread, or on the AWT thread for a toast.
     */
    fun create(window: () -> java.awt.Window?, onOpenDownloads: () -> Unit): CoalescingTransferNotifier {
        val platform: TransferNotifier = when {
            OsInfo.isWindows -> WindowsNotifications(window, onOpenDownloads)
            else -> NoTransferNotifier
        }
        // Behind the open profile's lock (HX88, ProfileOutside): every transfer and notice of a
        // PIN profile carries the app's name only while it is hidden.
        val guarded = ProfileGuardedNotifier(platform)
        ProfileOutside.guarded = guarded
        notices = guarded.takeIf { platform is DesktopNotices }
        val notifier = CoalescingTransferNotifier(guarded)
        if (platform is DockProgress) {
            scope.launch { notifier.aggregate.collect { guarded.dockProgress(it) } }
        }
        return notifier

    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + com.lumiere.app.platform.JobFailures.handler("DesktopTransferNotifier"))

    /** The same surface's one-off notices, once [create] has run; null where there is none. */
    @Volatile
    internal var notices: DesktopNotices? = null

    /** Brings the main window to the front, for a press on a notice. Set by the window. */
    @Volatile
    var raise: () -> Unit = {}
}

/**
 * Draws one progress figure on the app's taskbar button on Windows. Fed the byte-weighted
 * progress of every transfer in flight, or null when nothing is moving and the bar should go.
 */
internal interface DockProgress {
    fun dockProgress(fraction: Float?)
}

/**
 * A one-off notice that is not about a transfer: new videos in the starred chats, a new episode,
 * the support ask.
 */
internal interface DesktopNotices {
    fun notice(title: String, body: String?, onPress: (() -> Unit)?) = notice(title, body, onPress, emptyList())

    fun notice(title: String, body: String?, onPress: (() -> Unit)?, buttons: List<NoticeButton>)
}

/** One button on a notice: its words, and what pressing it does. */
internal class NoticeButton(val label: String, val onPress: () -> Unit)

/** Transfer progress wording shared by desktop notifications. */
internal object TransferNotificationText {
    fun summary(kind: Kind, title: String): String = when (kind) {
        Kind.Download -> if (title.isBlank()) L.downloadsDownloading else L.downloadsDownloadingTitle(title)
        Kind.MoveToDownloads -> if (title.isBlank()) L.downloadsMovingIn else L.downloadsMovingTitleIn(title)
        Kind.Relocate, Kind.Migrate -> title
    }

    /** Whole percent, or null with no size to measure against. */
    fun percent(done: Long, total: Long?): Int? {
        if (total == null || total <= 0) return null
        return ((done.coerceIn(0, total) * 100) / total).toInt()
    }

    /** "42 %, 1.2 GB of 2.9 GB, 3.1 MB/s", or as much of it as is known. */
    fun progressBody(done: Long, total: Long?, bytesPerSecond: Long?): String = buildString {
        val pct = percent(done, total)
        if (pct != null) {
            append(L.downloadsNotifyProgress(L.messages.formatter.number(pct), StreamStats.formatBytes(done), StreamStats.formatBytes(total!!)))
        } else {
            append(StreamStats.formatBytes(done))
        }
        if (bytesPerSecond != null && bytesPerSecond > 0) append(", ").append(StreamStats.formatSpeed(bytesPerSecond))
    }
}
