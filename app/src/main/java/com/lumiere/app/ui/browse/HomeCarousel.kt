package com.lumiere.app.ui.browse

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.util.lerp
import androidx.core.view.WindowCompat
import com.lumiere.app.data.FeaturedPick
import com.lumiere.app.data.HomeFeatured
import com.lumiere.app.data.MediaItem
import com.lumiere.app.data.SeriesShelf
import com.lumiere.app.ui.components.ArtBackdrop
import com.lumiere.app.ui.components.EdgeBackdrop
import com.lumiere.app.ui.components.BackdropSource
import com.lumiere.app.ui.components.SkeletonBox
import com.lumiere.app.ui.components.rememberCover
import com.lumiere.app.ui.components.rememberShimmer
import com.lumiere.app.ui.i18n.LocalStrings
import com.lumiere.app.ui.icons.TmIcons
import com.lumiere.app.ui.online.rememberMeta
import com.lumiere.app.ui.online.rememberMetaExtras
import com.lumiere.app.ui.components.warmUpOnIntent
import com.lumiere.app.ui.theme.LocalDarkTheme
import com.lumiere.app.ui.theme.Motion
import com.lumiere.app.ui.theme.Scrims
import com.lumiere.app.ui.theme.Tone
import com.lumiere.app.ui.theme.rememberReducedMotion
import kotlin.math.absoluteValue
import kotlinx.coroutines.launch

/**
 * The phone's featured carousel at the top of Home: the newest five different films, shows and
 * videos in the starred chats ([HomeFeatured]), one full-bleed page each, swiped through. Only the
 * picture and the name move with a swipe: Play and Details stay put at the foot, acting on the page
 * up, and the pages move on by themselves every [ADVANCE_MS]. Over the buttons the name (its
 * logo where TMDB has one), a line of facts and two lines of the overview ([FeaturedInfo]); under
 * them the dots ([CarouselDots]) say which page is up.
 *
 * On its side (a frame wider than [WIDE_RATIO] times its height: a phone held sideways, a tablet
 * lying down) it takes the television's and the desktop's arrangement instead: the picture stands
 * at the end and melts into the page towards the start ([EdgeBackdrop]), the words and the buttons
 * sit at the start on about half the width (Play at its own width, Details round beside it), and
 * the dots stand at the end, level with Play. Centred words over a stretched Play read as a phone
 * screen blown up across a frame three times as wide as it is tall.
 *
 * It is [height] tall from its first frame, whatever has arrived: while [picks] is null (the
 * starred chats are still being asked) the same frame holds a shimmering stand-in, so nothing on
 * Home moves when the pages land. The pictures run up under the status bar ([under]).
 *
 * The pages move on by themselves only while nobody is touching them, Home is [active] (on screen,
 * with no sheet or dialog over it), motion is on, and TalkBack is off. Only the page up and its
 * neighbours are composed, so only they fetch pictures.
 */
@Composable
internal fun FeaturedCarousel(
    picks: List<FeaturedPick>?,
    height: Dp,
    under: Dp,
    start: Dp,
    end: Dp,
    watch: SeriesWatch,
    chatTitle: (Long) -> String,
    active: Boolean,
    onPlay: (MediaItem, String) -> Unit,
    onDetails: (FeaturedPick) -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = isWideWindow(),
) {
    BoxWithConstraints(modifier.fillMaxWidth().height(height)) {
        // A tablet lying down has room for a third line of the overview; a phone on its side not.
        val overviewLines = if (wide && maxHeight >= TALL_WIDE) 3 else 2
        if (picks.isNullOrEmpty()) {
            FeaturedSkeleton(start, end, under, maxWidth, height, wide)
            return@BoxWithConstraints
        }
        val count = picks.size
        val latest by rememberUpdatedState(picks)
        val looping = !wide && count > 1
        val pageCount = if (looping) LOOP_MULTIPLIER * count else count
        fun realIndex(page: Int): Int = if (count <= 0) 0 else ((page % count) + count) % count
        // The page up, by key, so a carousel that refills stays on the page being looked at.
        var currentKey by remember { mutableStateOf(picks.first().key) }
        val initialReal = picks.indexOfFirst { it.key == currentKey }.coerceAtLeast(0)
        val startPage = if (looping) (LOOP_MULTIPLIER / 2) * count + initialReal else initialReal
        val pager = rememberPagerState(initialPage = startPage) { pageCount }
        LaunchedEffect(pager, count) {
            snapshotFlow { pager.settledPage }.collect { page ->
                latest.getOrNull(realIndex(page))?.let { currentKey = it.key }
            }
        }
        LaunchedEffect(picks, looping) {
            val wanted = picks.indexOfFirst { it.key == currentKey }
            val nowReal = realIndex(pager.currentPage)
            if (wanted >= 0 && wanted != nowReal) {
                pager.scrollToPage(if (looping) pager.currentPage - nowReal + wanted else wanted)
            }
        }
        val currentReal = realIndex(pager.currentPage)
        // Every page's title logo looked up, fetched and decoded ahead, from the page up on, so a
        // turn shows the next page's logo at once.
        com.lumiere.app.ui.online.PrefetchTitleLogos(remember(picks) { picks.map { it.item to it.isShow } }, currentReal)

        val still = rememberReducedMotion() || Motion.reduced
        val talkBack = rememberTouchExploration()
        val auto = count > 1 && !still && !talkBack
        var held by remember { mutableStateOf(false) }
        val dragged by pager.interactionSource.collectIsDraggedAsState()
        val paused = held || dragged || !active
        val progress = remember { Animatable(0f) }
        var progressPage by remember { mutableIntStateOf(-1) }
        val settled = pager.settledPage
        LaunchedEffect(settled, paused, auto, count, looping) {
            // A new page starts its time from empty; a pause keeps it where it stopped.
            if (progressPage != settled) {
                progress.snapTo(0f)
                progressPage = settled
            }
            if (!auto || paused) return@LaunchedEffect
            val left = (1f - progress.value).coerceIn(0f, 1f)
            progress.animateTo(1f, tween((ADVANCE_MS * left).toInt(), easing = LinearEasing))
            pager.animateScrollToPage(if (looping) settled + 1 else (settled + 1) % count)
        }
        val scope = rememberCoroutineScope()
        val touchModifier = Modifier
            .fillMaxSize()
            // Watched without consuming anything, so the pager and the buttons get every touch.
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    held = true
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        held = false
                    }
                }
            }
        if (wide) {
            Box(touchModifier) {
                HorizontalPager(
                    state = pager,
                    // Every sideways drag that starts on the carousel stays with it: one past the last
                    // page does not carry on into the Home and Chats pager and turn Home over to Chats.
                    modifier = Modifier.fillMaxSize().nestedScroll(KeepSideways),
                    // The page up and its neighbours, and no further: only they fetch pictures.
                    beyondViewportPageCount = 1,
                    key = { latest.getOrNull(it)?.key ?: it },
                ) { page ->
                    val pick = latest.getOrNull(page) ?: return@HorizontalPager
                    FeaturedPage(
                        pick, height, under, start, end, chatTitle, watch,
                        footRoom = WIDE_CONTROLS_ROOM,
                        wide = true,
                        overviewLines = overviewLines,
                    )
                }
                // Play and Details at the start's foot, under the words; the dots at the end, level
                // with Play, a mark only as upright.
                latest.getOrNull(currentReal)?.let { pick ->
                    FeaturedControls(
                        pick, watch, chatTitle, onPlay, onDetails,
                        wide = true,
                        modifier = Modifier.align(Alignment.BottomStart).padding(start = start + HERO_START_EXTRA, bottom = WIDE_FOOT),
                    )
                }
                CarouselDots(
                    count = count,
                    current = currentReal,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = end, bottom = WIDE_FOOT + (HERO_PILL_HEIGHT - DOTS_ROOM) / 2),
                )
            }
        } else {
            val topRoom = under + CENTER_HEADER_ABOVE
            val cardHeight = (height - topRoom - CENTER_DOTS_BLOCK).coerceAtLeast(CENTER_MIN_CARD_HEIGHT)
            val sidePeek = if (count > 1) {
                (maxWidth * CENTER_PEEK_SHARE).coerceIn(CENTER_MIN_PEEK, CENTER_MAX_PEEK)
            } else {
                maxOf(start, 20.dp)
            }
            Column(
                touchModifier.padding(top = topRoom),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                HorizontalPager(
                    state = pager,
                    // Keep carousel swipes inside the centered slider without flipping to Chats.
                    modifier = Modifier.fillMaxWidth().height(cardHeight).nestedScroll(KeepSideways),
                    contentPadding = PaddingValues(horizontal = sidePeek),
                    pageSpacing = CENTER_PAGE_GAP,
                    beyondViewportPageCount = 1,
                    key = { page -> page },
                ) { page ->
                    val pick = latest.getOrNull(realIndex(page)) ?: return@HorizontalPager
                    val offsetFraction = ((pager.currentPage - page) + pager.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
                    val cardScale = lerp(1f, SIDE_CARD_SCALE, offsetFraction)
                    val cardAlpha = lerp(1f, SIDE_CARD_ALPHA, offsetFraction)
                    val centered = offsetFraction < 0.25f
                    CenteredFeaturedCard(
                        pick = pick,
                        chatTitle = chatTitle,
                        watch = watch,
                        centered = centered,
                        overlayAlpha = (1f - offsetFraction * 1.4f).coerceIn(0f, 1f),
                        onPlay = onPlay,
                        onDetails = onDetails,
                        onFocusPage = { scope.launch { pager.animateScrollToPage(page) } },
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = cardScale
                                scaleY = cardScale
                                alpha = cardAlpha
                            },
                    )
                }
                Spacer(Modifier.height(CENTER_DOTS_TOP))
                Box(Modifier.fillMaxWidth().height(DOTS_ROOM), contentAlignment = Alignment.Center) {
                    CarouselDots(
                        count = count,
                        current = currentReal,
                        focusable = false,
                        onPick = { target ->
                            scope.launch { pager.animateScrollToPage(pager.currentPage - currentReal + target) }
                        },
                    )
                }
                Spacer(Modifier.height(CENTER_FOOT_GAP))
            }
        }
    }
}

/** The row of dots under Play: a 6 dp mark with room above and below. Before [CONTROLS_ROOM], which reads it. */
private val DOTS_ROOM: Dp = 22.dp

/** What the controls at the carousel's foot take, which a page keeps its name clear of. */
private val CONTROLS_ROOM: Dp = 4.dp + HERO_PILL_HEIGHT + DOTS_ROOM

/** Under Play on its side, where the dots stand beside it rather than under it. */
private val WIDE_FOOT: Dp = 14.dp

/**
 * A little more room than the rows below keep ([start]), only for the hero's own words and
 * buttons on its side: now that the picture reads full width behind them, the same inset as the
 * rows felt crowded against it (user, 2026-11-01).
 */
private val HERO_START_EXTRA: Dp = 10.dp

/** What Play and Details take at the foot on its side, which a page keeps its name clear of. */
private val WIDE_CONTROLS_ROOM: Dp = WIDE_FOOT + HERO_PILL_HEIGHT

/**
 * One page: the picture under its fades and the name, clear of the controls ([footRoom]), centred
 * upright and at the start on its side ([wide]).
 */
@Composable
private fun FeaturedPage(
    pick: FeaturedPick,
    height: Dp,
    under: Dp,
    start: Dp,
    end: Dp,
    chatTitle: (Long) -> String,
    watch: SeriesWatch,
    footRoom: Dp,
    wide: Boolean,
    overviewLines: Int,
) {
    val s = LocalStrings.current
    val item = pick.item
    // A video being watched says how long is left; read here, so it is the point the page was drawn at.
    val leftSec = remember(pick, watch) { watch.leftSec(pick) }
    val series = pick.series
    val chat = chatTitle(item.chatId)
    // A show's backdrop rather than one episode's still: the page stands for the whole show.
    val meta = rememberMeta(item, showOnly = pick.isShow)
    val cover = rememberCover(item, chat)
    // An uploader's advert on the cover is not the hero's picture: the generated cover stands in, and a provider's art still wins.
    val promo = com.lumiere.app.ui.components.rememberIsPromoCover(item.miniThumbnail)
    val source = remember(item, meta?.wideUrl, meta?.posterUrl, cover, promo) {
        if (promo) BackdropSource(null, 0, cover, meta?.wideUrl, meta?.posterUrl) else BackdropSource(item.miniThumbnail, item.thumbnailFileId, cover, meta?.wideUrl, meta?.posterUrl)
    }
    val title = remember(pick) { series?.title?.ifBlank { null } ?: pick.loneEpisode?.title ?: SeriesShelf.tileTitle(item) }
    val facts = remember(pick, chat, s) { featuredFacts(pick, title, chat, s) }
    // The words stand on the foot, growing upward: in a short frame or at a large font they met the app's name and
    // the clock (landscape, 393 dp high) or ran under Play (320 dp wide at twice the font). So the overview gives up
    // its lines first, then the title takes one, until what is left fits under the status bar (phone audit, 2026-11-25).
    val fontScale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    val room = height - under - (BRAND_ROOM_ABOVE + (32f * (fontScale - 1f).coerceAtLeast(0f)).dp) - footRoom - TEXT_GAP
    fun need(titleLines: Int, overview: Int) = ((32f * titleLines + 20f + 28f + 20f * overview) * fontScale + 24f).dp
    val shownOverview = (overviewLines downTo 0).firstOrNull { need(2, it) <= room } ?: 0
    val titleLines = if (need(2, shownOverview) <= room) 2 else 1
    // Not even the facts line fit: the title and the buttons stand alone rather than run into the app's name.
    val showInfo = need(1, 0) - (28f * fontScale).dp <= room

    Box(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = listOf(title, facts).filter { it.isNotBlank() }.joinToString(". ") },
    ) {
        // Upright the picture spans the width and melts into the page at its foot; on its side
        // it stands at the end as on a television, and the words sit on the page.
        EdgeBackdrop(source, Modifier.fillMaxSize(), overhang = com.lumiere.app.ui.components.EDGE_OVERHANG, onPictured = HomeFirstPaint::markReady)
        // The top darkened under the status bar, light in either theme.
        Box(
            Modifier
                .fillMaxWidth()
                .height(under + TOP_SCRIM)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent))),
        )
        // Close over the buttons: the title's logo where TMDB has one (the name in type until then
        // and otherwise), the facts line and two lines of the overview, centred; on its side at
        // the start, on the page's own ground where the picture has faded out.
        if (wide) {
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth(WIDE_WORDS_SHARE)
                    .padding(start = start + HERO_START_EXTRA, bottom = footRoom + TEXT_GAP),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                com.lumiere.app.ui.online.TitleArt(meta, maxWidth = LOGO_MAX_WIDTH, maxHeight = WIDE_LOGO_MAX_HEIGHT) {
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = Tone.text,
                        maxLines = titleLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showInfo) FeaturedInfo(pick, meta, Modifier.fillMaxWidth(), overviewLines = shownOverview, leftSec = leftSec)
            }
            return@Box
        }
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = start, end = end, bottom = footRoom + TEXT_GAP),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            com.lumiere.app.ui.online.TitleArt(
                meta,
                maxWidth = LOGO_MAX_WIDTH,
                maxHeight = LOGO_MAX_HEIGHT,
                alignment = Alignment.BottomStart,
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                    color = Tone.text,
                    maxLines = titleLines,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (showInfo) FeaturedInfo(pick, meta, Modifier.fillMaxWidth(), overviewLines = minOf(2, shownOverview), textAlign = TextAlign.Start, leftSec = leftSec)
        }
    }
}

/** Resolves the playable item and button label ("Play", "Resume", or next episode) for a featured pick. */
@Composable
private fun rememberFeaturedPlay(pick: FeaturedPick, watch: SeriesWatch): Pair<MediaItem, String> {
    val s = LocalStrings.current
    val item = pick.item
    val series = pick.series
    val showProgress = remember(series, watch) { series?.let { watch.progress(it) } }
    val episode = series?.let { showProgress?.next ?: it.episodes.firstOrNull() }
    val playItem = if (series != null && episode != null && showProgress != null) watch.pick(episode, showProgress) else item
    val playLabel = if (series != null && episode != null && showProgress != null) {
        seriesPlayLabel(episode.code, watch.pointOf(episode), showProgress.watched > 0)
    } else if (pick.loneEpisodeCode != null) {
        seriesPlayLabel(pick.loneEpisodeCode.orEmpty(), watch.point(item), anyWatched = false)
    } else if ((watch.point(item)?.positionMs ?: 0L) > 0L) {
        s.commonResume
    } else {
        s.commonPlay
    }
    return playItem to playLabel
}

/**
 * Play and Details at the carousel's foot, for the page up; they stay put while the pages move.
 * Upright Play stretches across the foot; on its side ([wide]) it keeps its own width at the start.
 */
@Composable
private fun FeaturedControls(
    pick: FeaturedPick,
    watch: SeriesWatch,
    chatTitle: (Long) -> String,
    onPlay: (MediaItem, String) -> Unit,
    onDetails: (FeaturedPick) -> Unit,
    wide: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val (playItem, playLabel) = rememberFeaturedPlay(pick, watch)

    Row(
        if (wide) modifier else modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.Start),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeroPill(
            label = playLabel,
            onClick = { onPlay(playItem, chatTitle(playItem.chatId)) },
            stretch = !wide,
            modifier = if (wide) Modifier.warmUpOnIntent(playItem) else Modifier.weight(1f, fill = false).then(Modifier.warmUpOnIntent(playItem)),
        )
        com.lumiere.app.ui.components.IconTip(s.detailOpenDetails) {
            Box(
                Modifier
                    .size(HERO_PILL_HEIGHT)
                    .clip(CircleShape)
                    .background(Tone.surface.copy(alpha = 0.88f))
                    .border(1.dp, Tone.outline, CircleShape)
                    .clickable(role = Role.Button) { onDetails(pick) }
                    .semantics { contentDescription = s.detailOpenDetails },
                contentAlignment = Alignment.Center,
            ) {
                Icon(TmIcons.Info, contentDescription = null, tint = Tone.text, modifier = Modifier.size(24.dp))
            }
        }
    }
}

/**
 * Centered hero card for the upright phone slider: rounded artwork frame with a bottom dark
 * scrim carrying the title, one facts line, and compact Play and Details actions on the active
 * card. Side-peeking cards scale and dim gracefully, and tapping one centers it.
 */
@Composable
private fun CenteredFeaturedCard(
    pick: FeaturedPick,
    chatTitle: (Long) -> String,
    watch: SeriesWatch,
    centered: Boolean,
    overlayAlpha: Float,
    onPlay: (MediaItem, String) -> Unit,
    onDetails: (FeaturedPick) -> Unit,
    onFocusPage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalStrings.current
    val item = pick.item
    val series = pick.series
    val chat = chatTitle(item.chatId)
    val leftSec = remember(pick, watch) { watch.leftSec(pick) }
    val meta = rememberMeta(item, showOnly = pick.isShow)
    val extras = com.lumiere.app.ui.online.rememberMetaExtras(meta)
    val cover = rememberCover(item, chat)
    val promo = com.lumiere.app.ui.components.rememberIsPromoCover(item.miniThumbnail)
    val source = remember(item, meta?.wideUrl, meta?.posterUrl, cover, promo) {
        if (promo) BackdropSource(null, 0, cover, meta?.wideUrl, meta?.posterUrl)
        else BackdropSource(item.miniThumbnail, item.thumbnailFileId, cover, meta?.wideUrl, meta?.posterUrl)
    }
    val title = remember(pick) { series?.title?.ifBlank { null } ?: pick.loneEpisode?.title ?: SeriesShelf.tileTitle(item) }
    val facts = remember(pick, meta, extras, s, leftSec) { featuredFactsLine(pick, meta, extras, s, leftSec) }
    val (playItem, playLabel) = rememberFeaturedPlay(pick, watch)
    val shape = RoundedCornerShape(CENTER_CARD_RADIUS)
    Box(
        modifier
            .clip(shape)
            .background(Tone.surface)
            .border(1.dp, Tone.outline.copy(alpha = 0.28f), shape)
            .clickable(role = Role.Button) {
                if (centered) onDetails(pick) else onFocusPage()
            }
            .then(
                if (centered) {
                    Modifier.semantics { contentDescription = listOf(title, facts).filter { it.isNotBlank() }.joinToString(". ") }
                } else {
                    Modifier.clearAndSetSemantics { }
                },
            ),
    ) {
        ArtBackdrop(source, Modifier.fillMaxSize(), onPictured = HomeFirstPaint::markReady)
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.64f)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.56f), Color.Black.copy(alpha = 0.90f)),
                    ),
                ),
        )
        if (centered || overlayAlpha > 0.02f) {
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .graphicsLayer { alpha = overlayAlpha }
                    .then(if (centered) Modifier else Modifier.clearAndSetSemantics { }),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    com.lumiere.app.ui.online.TitleArt(
                        meta,
                        maxWidth = CENTER_LOGO_MAX_WIDTH,
                        maxHeight = CENTER_LOGO_MAX_HEIGHT,
                        alignment = Alignment.BottomStart,
                        waitMs = 0L,
                        onDarkArt = true,
                    ) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (facts.isNotBlank()) {
                        Text(
                            facts,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier
                            .heightIn(min = CENTER_ACTION_HEIGHT)
                            .clip(CircleShape)
                            .background(Tone.accent)
                            .warmUpOnIntent(playItem)
                            .clickable(enabled = centered, role = Role.Button) { onPlay(playItem, chatTitle(playItem.chatId)) }
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(TmIcons.Play, contentDescription = null, tint = Tone.onAccent, modifier = Modifier.size(16.dp))
                        Text(
                            playLabel,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = Tone.onAccent,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    com.lumiere.app.ui.components.IconTip(s.detailOpenDetails) {
                        Box(
                            Modifier
                                .size(CENTER_ACTION_HEIGHT)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.48f))
                                .border(1.dp, Color.White.copy(alpha = 0.30f), CircleShape)
                                .clickable(enabled = centered, role = Role.Button) { onDetails(pick) }
                                .semantics { contentDescription = s.detailOpenDetails },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(TmIcons.Info, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

/**
 * A page's facts: the year (when the name does not already carry it), "Season 2" for a show or
 * "6 versions" for a film posted several times, the quality, and the chat it came from.
 */
internal fun featuredFacts(pick: FeaturedPick, title: String, chat: String, s: com.lumiere.app.i18n.Messages): String {
    val item = pick.item
    val series = pick.series
    val name = SeriesShelf.episodeOf(item)
    val year = name.year?.takeIf { series == null && it.toString() !in title }?.toString()
    val which = when {
        series != null -> series.seasons.maxOfOrNull { it.number }?.takeIf { it > 0 }?.let { s.seriesSeason(it) }
        com.lumiere.app.data.VideoCopies.versionCount(item) > 1 -> s.detailVersions(com.lumiere.app.data.VideoCopies.versionCount(item))
        else -> null
    }
    return listOfNotNull(year, which, com.lumiere.app.data.QualityRead.of(item), chat.ifBlank { null }).joinToString(SEPARATOR)
}

/** The carousel's frame while the starred chats are still being asked: the same size, shimmering. */
@Composable
private fun FeaturedSkeleton(start: Dp, end: Dp, under: Dp, width: Dp, height: Dp, wide: Boolean) {
    val shimmer = rememberShimmer()
    if (wide) {
        Box(Modifier.fillMaxSize()) {
            SkeletonBox(shimmer, Modifier.fillMaxSize(), RectangleShape)
            Box(Modifier.fillMaxSize().background(Scrims.bottomLong(SKELETON_FADE)))
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth(WIDE_WORDS_SHARE)
                    .padding(start = start + HERO_START_EXTRA, bottom = WIDE_FOOT),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SkeletonBox(shimmer, Modifier.fillMaxWidth(0.7f).height(30.dp), RoundedCornerShape(8.dp))
                SkeletonBox(shimmer, Modifier.fillMaxWidth(0.5f).height(14.dp), RoundedCornerShape(7.dp))
                SkeletonBox(shimmer, Modifier.padding(top = 4.dp).size(width = 160.dp, height = HERO_PILL_HEIGHT), CircleShape)
            }
        }
        return
    }
    val topRoom = under + CENTER_HEADER_ABOVE
    val cardHeight = (height - topRoom - CENTER_DOTS_BLOCK).coerceAtLeast(CENTER_MIN_CARD_HEIGHT)
    val sidePeek = (width * CENTER_PEEK_SHARE).coerceIn(CENTER_MIN_PEEK, CENTER_MAX_PEEK)
    val cardShape = RoundedCornerShape(CENTER_CARD_RADIUS)
    Column(
        Modifier.fillMaxSize().padding(top = topRoom),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().height(cardHeight)) {
            val sideWidth = (sidePeek - CENTER_PAGE_GAP).coerceAtLeast(0.dp)
            if (sideWidth > 0.dp) {
                SkeletonBox(
                    shimmer,
                    Modifier.align(Alignment.CenterStart).width(sideWidth).fillMaxHeight(SIDE_CARD_SCALE).graphicsLayer { alpha = SIDE_CARD_ALPHA },
                    RoundedCornerShape(topEnd = CENTER_CARD_RADIUS, bottomEnd = CENTER_CARD_RADIUS),
                )
                SkeletonBox(
                    shimmer,
                    Modifier.align(Alignment.CenterEnd).width(sideWidth).fillMaxHeight(SIDE_CARD_SCALE).graphicsLayer { alpha = SIDE_CARD_ALPHA },
                    RoundedCornerShape(topStart = CENTER_CARD_RADIUS, bottomStart = CENTER_CARD_RADIUS),
                )
            }
            SkeletonBox(
                shimmer,
                Modifier.fillMaxSize().padding(horizontal = sidePeek),
                cardShape,
            )
        }
        Spacer(Modifier.height(CENTER_DOTS_TOP))
        Box(Modifier.fillMaxWidth().height(DOTS_ROOM), contentAlignment = Alignment.Center) {
            SkeletonBox(shimmer, Modifier.size(width = 64.dp, height = 6.dp), CircleShape)
        }
        Spacer(Modifier.height(CENTER_FOOT_GAP))
    }
}

/** Whether a window of [width] by [height] uses the wide side-by-side layout rather than the centered upright slider. */
internal fun isWideHero(width: Dp, height: Dp): Boolean = width > height * WIDE_RATIO

@Composable
private fun isWideWindow(): Boolean {
    val cfg = LocalConfiguration.current
    return cfg.screenWidthDp > cfg.screenHeightDp * WIDE_RATIO
}

/**
 * How tall the carousel is in a window [width] wide and [height] tall (below the status bar):
 * upright it reserves the header row plus the centered slider card and its pagination dots so the
 * chips and first row show underneath; on its side it takes [WIDE_VIEWPORT_SHARE] of the height.
 */
internal fun featuredHeight(width: Dp, height: Dp): Dp =
    if (isWideHero(width, height)) {
        (height * WIDE_VIEWPORT_SHARE).coerceAtLeast(min(WIDE_MIN_HEIGHT, height * 0.9f))
    } else {
        val cardHeight = (width * CENTER_HEIGHT_RATIO)
            .coerceIn(CENTER_MIN_CARD_HEIGHT, CENTER_MAX_CARD_HEIGHT)
            .coerceAtMost((height * CENTER_VIEWPORT_SHARE).coerceAtLeast(CENTER_MIN_CARD_HEIGHT))
        CENTER_HEADER_ABOVE + cardHeight + CENTER_DOTS_BLOCK
    }

/**
 * Light status bar icons while the carousel's picture is under the status bar, whatever the
 * theme; the theme's own otherwise, and again when Home leaves.
 */
@Composable
internal fun StatusIconsOverArt(overArt: Boolean) {
    val dark = LocalDarkTheme.current
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(overArt, dark, window) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark && !overArt
        onDispose { controller.isAppearanceLightStatusBars = !dark }
    }
}

/** Takes whatever sideways scroll and fling the carousel leaves over, so no pager outside it moves. */
private val KeepSideways = object : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset = Offset(available.x, 0f)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity = Velocity(available.x, 0f)
}

/** How long a page is up before the carousel moves on. */
private const val ADVANCE_MS = 6_000

/** Repeat count for the centered looping carousel so both side cards peek from the start. */
private const val LOOP_MULTIPLIER = 400

/** Horizontal inset leaving left and right adjacent slider cards peeking around the centered card. */
private const val CENTER_PEEK_SHARE = 0.11f
private val CENTER_MIN_PEEK = 36.dp
private val CENTER_MAX_PEEK = 110.dp
private val CENTER_PAGE_GAP = 12.dp
private val CENTER_CARD_RADIUS = 20.dp
private const val SIDE_CARD_SCALE = 0.90f
private const val SIDE_CARD_ALPHA = 0.65f
private const val CENTER_HEIGHT_RATIO = 0.56f
private const val CENTER_VIEWPORT_SHARE = 0.44f
private val CENTER_MIN_CARD_HEIGHT = 196.dp
private val CENTER_MAX_CARD_HEIGHT = 340.dp
private val CENTER_HEADER_ABOVE = HOME_HEADER_ROW + 8.dp
private val CENTER_DOTS_TOP = 6.dp
private val CENTER_FOOT_GAP = 4.dp
private val CENTER_DOTS_BLOCK = CENTER_DOTS_TOP + DOTS_ROOM + CENTER_FOOT_GAP
private val CENTER_ACTION_HEIGHT = 36.dp
private val CENTER_LOGO_MAX_WIDTH = 170.dp
private val CENTER_LOGO_MAX_HEIGHT = 36.dp

/** The most of the window under the status bar the carousel takes on its side. */
private const val WIDE_VIEWPORT_SHARE = 0.64f

/** The least the carousel takes on its side: the name, the facts, the overview and Play. */
private val WIDE_MIN_HEIGHT = 220.dp

/** How much wider than tall the frame is before the words go to the start, as [EdgeBackdrop] decides. */
private const val WIDE_RATIO = 1.4f

/** The share of the width the words take on its side, over the start's fade. */
private const val WIDE_WORDS_SHARE = 0.48f

/** A frame on its side this tall (a tablet lying down) shows three lines of the overview. */
private val TALL_WIDE = 400.dp

private val SKELETON_FADE = 160.dp

/** The dark fade under the status bar. */
private val TOP_SCRIM = 72.dp

/** Between a page's name and Play. */
private val TEXT_GAP = 10.dp

/** What the app's name takes above the words on Home: its 12 dp gap, 32 dp line and a breath. */
private val BRAND_ROOM_ABOVE = 52.dp

private const val SEPARATOR = "  ·  "

/** The most a title logo takes over the phone's carousel: about two lines of the name. */
private val LOGO_MAX_WIDTH = 260.dp
private val LOGO_MAX_HEIGHT = 84.dp

/** A logo on its side, where the height is short: about one line and a half of the name. */
private val WIDE_LOGO_MAX_HEIGHT = 64.dp
