package io.github.aud_sin.presto.tv.ui

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.ArtworkMetadata
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import io.github.aud_sin.presto.tv.measurement.CataloguePreview
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.ProgrammeType
import io.github.aud_sin.presto.tv.playback.OfficialAppleTv
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkCandidate
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkIdentity
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkPriority
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkRequest
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkResult
import io.github.aud_sin.presto.tv.playback.artwork.artworkViewport
import io.github.aud_sin.presto.tv.playback.artwork.backgroundCandidates
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private enum class ProgrammeCategory(val programmeType: ProgrammeType?, val label: Int) {
    ALL(null, R.string.playback_programme_all),
    SHOWS(ProgrammeType.SHOW, R.string.playback_programme_shows),
    FILMS(ProgrammeType.MOVIE, R.string.playback_programme_films),
}

private class ProgrammeListing(val catalogue: ProgrammeCatalogue?, val posters: Map<String, ArtworkMetadata>)

@Composable
internal fun ProgrammeSelection(
    host: PlaybackSetupHost, visit: ProgrammeSelectionVisit, lockedProgramme: String?, chinese: Boolean,
) {
    val listing by produceState<ProgrammeListing?>(null, host.context, visit) {
        val catalogue = host.context.programmes()
        value = ProgrammeListing(catalogue, catalogue?.programmes.orEmpty().associate {
            it.id to (host.context.local(it.id)?.poster ?: it.poster)
        })
    }
    val catalogue = listing?.catalogue
    val type = host.programmeType
    val programmes = catalogue?.displayed(chinese).orEmpty().filter { type == null || it.type == type }
    val ids = programmes.map { it.id }
    val mobile = LocalMobileCompatibility.current
    val focus = host.focus
    val grid = visit.grid(type)
    val work = host.selectingMaterial
    val categories = ProgrammeCategory.entries
    val currentCategory = categories.first { it.programmeType == type }
    val headerTargets = categories + PlaybackSetupControl.RANDOM +
        listOfNotNull(PlaybackSetupControl.CANCEL_SELECTION.takeIf { work })
    val preferred = lockedProgramme?.takeIf { it in ids } ?: ids.firstOrNull() ?: currentCategory

    if (listing != null || focus.previousId in headerTargets) {
        LaunchedEffect(visit, ids, host.selectionFocusRequest) {
            val target = focusOrder(focus.previousId, listOf(preferred) + ids + headerTargets).first()
            if (!mobile) restoreMaterialFocus(focus, target, ids.indexOf(target),
                visible = {
                    val viewport = grid.layoutInfo
                    viewport.visibleItemsInfo.firstOrNull { it.key == target }?.let {
                        fullyVisible(it.offset.y, it.size.height, viewport.viewportStartOffset, viewport.viewportEndOffset)
                    } == true
                },
                reveal = { grid.scrollToItem(it) })
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = if (mobile) 0.8f else (maxWidth / 844.dp).coerceIn(0.65f, 1.35f)
        val headerLimit = maxHeight * .52f
        val horizontalHeader = maxHeight < 360.dp && maxWidth >= 490.dp * LocalDensity.current.fontScale
        val columnGap = if (mobile) MobilePosterGap.dp else 19.dp * scale
        val bleed = if (mobile) 0.dp else 10.dp * scale
        val columns = if (mobile) mobilePosterColumns((maxWidth - bleed * 2).value) else 6
        val posterWidth = (maxWidth - bleed * 2 - columnGap * (columns - 1)) / columns
        val decodeWidth = artworkDisplayWidth(posterWidth, ArtworkRepresentation.POSTER)
        val requests = programmes.map { programme ->
            (listing?.posters?.get(programme.id) as? ArtworkMetadata.Usable)?.let { reference ->
                ArtworkCandidate(ArtworkIdentity(programme.id), reference).request(ArtworkRepresentation.POSTER, decodeWidth)
            }
        }
        BindArtwork(host, visit, requests, neighbours = 2) {
            grid.layoutInfo.visibleItemsInfo.mapNotNull { item -> ids.indexOf(item.key as? String).takeIf { it >= 0 } }
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp * scale)) {
            if (mobile) {
                val random: @Composable () -> Unit = {
                    PrestoButton(onClick = { host.randomMaterial(visit) },
                        modifier = Modifier.materialSelectionActivation(visit), focusId = PlaybackSetupControl.RANDOM,
                        minHeight = 48.dp) { Text(stringResource(R.string.playback_random)) }
                }
                val filter: @Composable (Modifier) -> Unit = { frame ->
                    MobileSegments(categories, currentCategory, { it.label }, Role.RadioButton, frame,
                        itemModifier = { Modifier.trackTvFocus(it).materialSelectionActivation(visit) },
                    ) { host.filterProgrammes(visit, it.programmeType) }
                }
                val count = pluralStringResource(R.plurals.playback_programme_count, programmes.size, programmes.size)
                val title = stringResource(R.string.phone_choose)
                Column(Modifier.fillMaxWidth().heightIn(max = headerLimit).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (horizontalHeader) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                                PlaybackNote(count)
                            }
                            filter(Modifier.weight(2.5f))
                            random()
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
                                PlaybackNote(count)
                            }
                            random()
                        }
                        filter(Modifier)
                    }
                }
            } else {
                Text(stringResource(R.string.playback_programme_selection), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(14.dp * scale)) {
                        categories.forEach { category ->
                            val selected = category == currentCategory
                            ArtworkChoice(
                                selected, onClick = { host.filterProgrammes(visit, category.programmeType) },
                                modifier = Modifier.trackTvFocus(category).materialSelectionActivation(visit),
                                shape = TvTokens.pillShape,
                                category = true,
                            ) {
                                Text(stringResource(category.label), Modifier.align(Alignment.Center)
                                    .padding(horizontal = 18.dp * scale, vertical = 9.dp * scale),
                                    style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                    PrestoButton(onClick = { host.randomMaterial(visit) },
                        modifier = Modifier.materialSelectionActivation(visit), focusId = PlaybackSetupControl.RANDOM,
                        minHeight = TvTokens.denseRowHeight) {
                        Text(stringResource(R.string.playback_random))
                    }
                }
            }
            if (listing != null && catalogue == null) PlaybackNote(stringResource(R.string.playback_catalogue_unavailable))
            MaterialSelectionFeedback(host, visit)
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns), state = grid, modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = bleed, vertical = 17.dp * scale),
                horizontalArrangement = Arrangement.spacedBy(columnGap),
                verticalArrangement = Arrangement.spacedBy(22.dp * scale),
            ) {
                items(programmes, key = { it.id }) { programme ->
                    val locked = programme.id == lockedProgramme
                    val title = programme.displayTitle(chinese)
                    val result = host.artwork.result(requests[ids.indexOf(programme.id)])
                    val shape = RoundedCornerShape(if (mobile) 12.dp else 12.dp * scale)
                    val colours = LocalPrestoColours.current
                    ArtworkChoice(
                        selected = locked,
                        onClick = { host.openTrailers(visit, programme) },
                        modifier = (if (mobile) Modifier.fillMaxWidth() else Modifier.aspectRatio(2f / 3)).trackTvFocus(programme.id).materialSelectionActivation(visit)
                            .semantics { contentDescription = title },
                        shape = shape,
                        keepFocusBounds = true,
                    ) { focused ->
                        val poster: @Composable () -> Unit = {
                            Box((if (mobile) Modifier.fillMaxWidth().aspectRatio(2f / 3) else Modifier.fillMaxSize())
                                .artworkEdge(focused, shape).background(colours.surface, shape)) {
                                if (result is ArtworkResult.Ready) {
                                    ArtworkImage(result, Modifier.fillMaxSize().clip(shape))
                                    if (!mobile && chinese && title != programme.title) {
                                        Text(title, Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))))
                                            .padding(start = 6.dp, end = 6.dp, top = 14.dp, bottom = 8.dp),
                                            color = Color.White, textAlign = TextAlign.Center, maxLines = 2,
                                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                    }
                                } else if (mobile) {
                                    MobilePosterPlaceholder(programme.id, Modifier.matchParentSize().clip(shape))
                                } else {
                                    Text(title, Modifier.align(Alignment.Center).padding(8.dp),
                                        textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium,
                                        maxLines = 4, overflow = TextOverflow.Ellipsis)
                                }
                                if (locked) {
                                    Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                                        Box(Modifier.background(colours.focus, TvTokens.pillShape)) {
                                            PrestoSelectionMark(selected = true, focused = true, enabled = true)
                                        }
                                    }
                                }
                            }
                        }
                        if (mobile) Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            poster()
                            Text(title, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.bodySmall
                                .copy(fontWeight = FontWeight.Medium), minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        } else poster()
                    }
                }
            }
            if (!mobile) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                PlaybackNote(pluralStringResource(R.plurals.playback_programme_count, programmes.size, programmes.size))
            }
        }
    }
}

@Composable
internal fun TrailerSelection(
    host: PlaybackSetupHost,
    visit: TrailerSelectionVisit,
    locked: SetupMaterialIdentity?,
    chinese: Boolean,
    appleTv: OfficialAppleTv?,
) {
    val mobile = LocalMobileCompatibility.current
    val shellBack = LocalMobilePageBack.current
    val focus = visit.focus
    val programmeId = visit.programme.id
    val view = visit.catalogue
    val previews = view?.previews.orEmpty()
    val ids = previews.map { SetupMaterialIdentity(programmeId, it.metadata.id) }
    val selectable = view?.selectable.orEmpty().map { SetupMaterialIdentity(programmeId, it.metadata.id) }
    val list = visit.scroll
    val work = host.selectingMaterial
    // Native focus can move during layout. Only the retained visit focus can override entry priority.
    val lastVisitFocus = remember(visit) { focus.previousId }
    var entryRestored by remember(visit) { mutableStateOf(false) }
    var restoredWithChoices by remember(visit) { mutableStateOf(false) }
    val backRequester = remember(visit) { FocusRequester() }
    val watchRequester = remember(visit) { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val request = visit.appleTvRequest
    val failure = visit.appleTvFailure
    val focusRequestRevision = visit.focusRequestRevision
    val url = host.appleTvLink(visit)
    val appAvailable = remember(appleTv, url, visit.appleTvAvailabilityRevision, windowFocused) {
        url != null && appleTv?.isAvailable(url) == true
    }
    val watchEnabled = appAvailable && !work
    LaunchedEffect(visit, request) {
        if (request != null) {
            delay(2_000)
            host.appleTvHostStayedInForeground(visit, request)
        }
    }
    if (visit.localReadComplete || watchEnabled) {
        LaunchedEffect(visit, ids, selectable, locked, host.selectionFocusRequest, focusRequestRevision,
            watchEnabled, visit.localReadComplete, request, failure, windowFocused) {
            if (!windowFocused || request != null || failure != null) return@LaunchedEffect
            val requestedFocus = visit.focusRequest
            val previous = requestedFocus ?: if (entryRestored) focus.previousId else lastVisitFocus
            val target = trailerFocusTarget(view, locked, previous, work, watchEnabled,
                keepBack = requestedFocus != null || !entryRestored || restoredWithChoices)
            if (!mobile) restoreTrailerFocus(focus, target, ids.indexOf(target),
                visible = {
                    val viewport = list.layoutInfo
                    viewport.visibleItemsInfo.any {
                        it.key == (target as? SetupMaterialIdentity)?.previewId &&
                            fullyVisible(it.offset, it.size, viewport.viewportStartOffset, viewport.viewportEndOffset)
                    }
                },
                reveal = { list.scrollToItem(it) })
            entryRestored = true
            restoredWithChoices = selectable.isNotEmpty()
            visit.finishFocusRequest(focusRequestRevision)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight
        val horizontalInset = if (mobile) 16.dp else (screenWidth * 0.06f).coerceIn(16.dp, 72.dp)
        val verticalInset = (screenHeight * 0.052f).coerceIn(12.dp, 44.dp)
        val scale = (screenWidth / 960.dp).coerceIn(0.65f, 1.35f)
        val cardWidth = (screenWidth * 0.252f).coerceIn(110.dp, 350.dp)
        val thumbnail = if (mobile) (screenWidth - horizontalInset * 2).coerceAtMost(460.dp) else cardWidth
        val thumbWidth = artworkDisplayWidth(thumbnail, ArtworkRepresentation.THUMBNAIL)
        val candidates = view?.backgroundCandidates().orEmpty()
        val thumbnails = candidates.associate { it.identity.previewId to it.request(ArtworkRepresentation.THUMBNAIL, thumbWidth) }
        val chosen = visit.background?.current?.takeIf { it in candidates }
        val heroWidth = artworkDisplayWidth(screenWidth, ArtworkRepresentation.HERO)
        val hero = chosen?.request(ArtworkRepresentation.HERO, heroWidth)
        val heroResult = host.artwork.result(hero)
        BindArtwork(host, visit, previews.map { thumbnails[it.metadata.id] }, neighbours = 1, background = hero) {
            list.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                ids.indexOfFirst { it.previewId == item.key }.takeIf { it >= 0 }
            }
        }
        LaunchedEffect(visit, hero, heroResult) {
            if (chosen != null && hero != null && heroResult is ArtworkResult.Failed) {
                host.backgroundFailed(visit, chosen, hero, heroResult)
            }
        }
        if (mobile) {
            Column(Modifier.fillMaxSize()) {
                // Cancellation must remain reachable even after the header has scrolled offscreen.
                Box(Modifier.fillMaxWidth().padding(horizontal = horizontalInset)) {
                    MaterialSelectionFeedback(host, visit, afterPlacement = true)
                }
                LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth().selectableGroup(),
                    contentPadding = PaddingValues(bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    item {
                        Box(Modifier.fillMaxWidth()) {
                            TrailerArtwork(heroResult, Modifier.matchParentSize())
                            Column(Modifier.fillMaxWidth().background(LocalPrestoColours.current.background.copy(alpha = .52f))
                                .padding(horizontal = horizontalInset, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(visit.programme.displayTitle(chinese), Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.headlineLarge)
                                PrestoButton(onClick = { if (appleTv != null) host.watchOnAppleTv(visit, appleTv) },
                                    modifier = Modifier.focusRequester(watchRequester)
                                        .trackTvFocus(PlaybackSetupControl.WATCH_ON_APPLE_TV, watchEnabled, afterPlacement = true)
                                        .materialSelectionActivation(visit), enabled = watchEnabled) {
                                    Text(stringResource(R.string.playback_watch_apple_tv), Modifier.weight(1f, fill = false))
                                    ExternalArrow()
                                }
                                BenchmarkHeading(stringResource(R.string.playback_trailers_heading))
                                when {
                                    !visit.localReadComplete -> PlaybackNote(stringResource(R.string.playback_loading_previews))
                                    view == null -> PlaybackNote(stringResource(R.string.playback_catalogue_unavailable))
                                    selectable.isEmpty() -> PlaybackNote(stringResource(R.string.playback_no_selectable_previews))
                                }
                            }
                        }
                    }
                    itemsIndexed(previews, key = { _, preview -> preview.metadata.id }) { index, preview ->
                        val identity = SetupMaterialIdentity(programmeId, preview.metadata.id)
                        PreviewCard(preview, identity, identity == locked, chinese, visit,
                            Modifier.width(thumbnail).onFocusChanged {
                                if (it.isFocused) {
                                    visit.lastPreviewFocus = identity
                                    host.context.prioritisePreview(identity)
                                }
                            }, host.artwork.result(thumbnails[preview.metadata.id]), radius = 12.dp,
                            position = stringResource(R.string.playback_trailer_position, index + 1, previews.size)) {
                            host.confirmPreview(visit, preview.metadata.id)
                        }
                    }
                }
            }
            return@BoxWithConstraints
        }
        if (heroResult is ArtworkResult.Ready) {
            // Continue the same surface colour below the hero's vertical gradient.
            Box(Modifier.matchParentSize().background(LocalPrestoColours.current.background))
        }
        TrailerArtwork(heroResult, Modifier.fillMaxWidth().fillMaxHeight(0.57f))

        Column(Modifier.fillMaxSize().padding(bottom = verticalInset)) {
            val identityTop = maxOf(verticalInset, 63.dp * scale)
            Row(Modifier.fillMaxWidth().padding(start = horizontalInset, end = horizontalInset, top = identityTop)
                .heightIn(min = (screenHeight * (235f / 540f) - identityTop).coerceAtLeast(0.dp)),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f, fill = false).then(if (shellBack) Modifier else Modifier.widthIn(max = screenWidth * 0.62f).padding(end = TvTokens.gutter)),
                    verticalArrangement = Arrangement.spacedBy(8.dp * scale)) {
                    val headline = MaterialTheme.typography.displayLarge
                    Text(visit.programme.displayTitle(chinese), Modifier.semantics { heading() },
                        style = headline.copy(fontSize = (47f * scale).sp, lineHeight = (53f * scale).sp),
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    PrestoButton(onClick = { if (appleTv != null) host.watchOnAppleTv(visit, appleTv) },
                        modifier = Modifier.focusRequester(watchRequester)
                            .focusProperties { if (!shellBack) right = backRequester }
                            .trackTvFocus(PlaybackSetupControl.WATCH_ON_APPLE_TV, watchEnabled, afterPlacement = true)
                            .materialSelectionActivation(visit)
                            .onPreviewKeyEvent { event ->
                                val key = event.nativeKeyEvent
                                if (key.keyCode != KeyEvent.KEYCODE_DPAD_DOWN || selectable.isEmpty()) false
                                else {
                                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 && request == null) {
                                        visit.requestFocus(visit.lastPreviewFocus?.takeIf { it in selectable }
                                            ?: trailerInitialFocus(view, locked, watchEnabled))
                                    }
                                    true
                                }
                            },
                        enabled = watchEnabled, minHeight = TvTokens.denseRowHeight, followFocusTarget = true) {
                        Text(stringResource(R.string.playback_watch_apple_tv))
                        ExternalArrow()
                    }
                }
                if (!shellBack) {
                    val backEnabled = visit.localReadComplete &&
                        (mobile || entryRestored || selectable.isEmpty() || lastVisitFocus == PlaybackSetupControl.DONE)
                    PrestoButton(onClick = { host.backFromTrailers(visit) },
                        modifier = Modifier.focusRequester(backRequester)
                            .focusProperties {
                                if (watchEnabled) {
                                    left = watchRequester
                                    down = watchRequester
                                }
                            }
                            .onPreviewKeyEvent { event ->
                                val key = event.nativeKeyEvent
                                if (watchEnabled || work || key.keyCode != KeyEvent.KEYCODE_DPAD_DOWN || selectable.isEmpty()) false
                                else {
                                    if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0 && request == null) {
                                        visit.requestFocus(visit.lastPreviewFocus?.takeIf { it in selectable }
                                            ?: trailerInitialFocus(view, locked, watchEnabled))
                                    }
                                    true
                                }
                            }
                            .trackTvFocus(PlaybackSetupControl.DONE, backEnabled, afterPlacement = true)
                            .materialSelectionActivation(visit),
                        enabled = backEnabled, minHeight = TvTokens.denseRowHeight) {
                        Text(stringResource(R.string.playback_selection_back))
                    }
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = horizontalInset)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.playback_trailers_heading), Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    if (view != null) {
                        val position = ids.indexOf(visit.lastPreviewFocus ?: locked) + 1
                        PlaybackNote(stringResource(R.string.playback_trailer_position, position, previews.size))
                    }
                }
                MaterialSelectionFeedback(host, visit, afterPlacement = true)
                when {
                    !visit.localReadComplete -> PlaybackNote(stringResource(R.string.playback_loading_previews))
                    view == null -> PlaybackNote(stringResource(R.string.playback_catalogue_unavailable))
                    selectable.isEmpty() -> PlaybackNote(stringResource(R.string.playback_no_selectable_previews))
                }
            }
            val trailerItems: LazyListScope.() -> Unit = {
                items(previews, key = { it.metadata.id }) { preview ->
                    val identity = SetupMaterialIdentity(programmeId, preview.metadata.id)
                    val navigation = Modifier.focusProperties {
                        if (trailerRailBoundary(identity, selectable, FocusDirection.Left)) left = FocusRequester.Cancel
                        if (trailerRailBoundary(identity, selectable, FocusDirection.Right)) right = FocusRequester.Cancel
                        if (!work) up = if (watchEnabled) watchRequester else if (shellBack) FocusRequester.Default else backRequester
                    }.onFocusChanged {
                        if (it.isFocused) {
                            visit.lastPreviewFocus = identity
                            host.context.prioritisePreview(identity)
                        }
                    }
                    PreviewCard(preview, identity, identity == locked, chinese, visit, navigation.width(cardWidth),
                        host.artwork.result(thumbnails[preview.metadata.id]), radius = 10.dp * scale) {
                        host.confirmPreview(visit, preview.metadata.id)
                    }
                }
            }
            LazyRow(
                state = list, modifier = Modifier.fillMaxWidth().weight(1f).selectableGroup(),
                contentPadding = PaddingValues(start = horizontalInset, end = horizontalInset,
                    top = 14.dp * scale, bottom = 5.dp * scale),
                horizontalArrangement = Arrangement.spacedBy(20.dp * scale), content = trailerItems,
            )
        }
    }
    if (failure != null) AppleTvFailureDialogue(failure) { host.dismissAppleTvFailure(visit) }
}

@Composable
private fun ExternalArrow() {
    val colour = LocalContentColor.current
    Canvas(Modifier.size(18.dp)) {
        val bottomLeft = Offset(size.width * 0.24f, size.height * 0.76f)
        val topRight = Offset(size.width * 0.76f, size.height * 0.24f)
        val stroke = 2.dp.toPx()
        drawLine(colour, bottomLeft, topRight, stroke, StrokeCap.Round)
        drawLine(colour, Offset(bottomLeft.x, topRight.y), topRight, stroke, StrokeCap.Round)
        drawLine(colour, topRight, Offset(topRight.x, bottomLeft.y), stroke, StrokeCap.Round)
    }
}

@Composable
private fun AppleTvFailureDialogue(failure: AppleTvFailure, dismiss: () -> Unit) {
    val focus = remember { FocusRequester() }
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()
            .background(LocalPrestoColours.current.surface, TvTokens.dialogueShape)
            .verticalScroll(rememberScrollState()).padding(TvTokens.gutter),
            verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
        ) {
            Text(stringResource(when (failure) {
                AppleTvFailure.UNAVAILABLE -> R.string.playback_apple_tv_unavailable
                AppleTvFailure.NO_FOREGROUND_CHANGE -> R.string.playback_apple_tv_open_unconfirmed
                else -> R.string.playback_apple_tv_programme_open_failed
            }), style = MaterialTheme.typography.titleLarge)
            PrestoButton(onClick = dismiss, modifier = Modifier.focusOnFirstPlacement(focus).focusRequester(focus)) {
                Text(stringResource(android.R.string.ok))
            }
        }
    }
}

@Composable
private fun PreviewCard(
    preview: CataloguePreview,
    identity: SetupMaterialIdentity,
    selected: Boolean,
    chinese: Boolean,
    visit: TrailerSelectionVisit,
    modifier: Modifier,
    artwork: ArtworkResult<Bitmap>,
    radius: Dp,
    position: String? = null,
    onClick: () -> Unit,
) {
    val mobile = LocalMobileCompatibility.current
    val enabled = preview.availability != PreviewAvailability.UNAVAILABLE
    val colours = LocalPrestoColours.current
    val shape = RoundedCornerShape(radius)
    ArtworkChoice(
        selected, onClick, modifier.trackTvFocus(identity, enabled, afterPlacement = true).materialSelectionActivation(visit),
        enabled = enabled, shape = shape, role = Role.RadioButton,
    ) { focused ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).artworkEdge(focused, shape)
                .background(colours.surface, shape), contentAlignment = Alignment.Center) {
                if (artwork is ArtworkResult.Ready) ArtworkImage(artwork, Modifier.fillMaxSize().clip(shape))
                else if (artwork != ArtworkResult.Pending) {
                    Text(stringResource(R.string.playback_artwork_unavailable), color = colours.secondaryText,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(preview.displayTitle(chinese), Modifier.fillMaxWidth(), maxLines = if (mobile) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 22.sp))
            val availability = when (preview.availability) {
                PreviewAvailability.AVAILABLE -> null
                PreviewAvailability.UNCHECKED -> R.string.playback_preview_unchecked
                PreviewAvailability.UNAVAILABLE -> R.string.playback_preview_unavailable
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val metadataStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp)
                Column(Modifier.weight(1f)) {
                    Text(preview.metadata.durationSeconds?.let(::durationText)
                        ?: stringResource(R.string.playback_duration_unknown),
                        color = colours.secondaryText, style = metadataStyle)
                    if (availability != null) {
                        Text(stringResource(availability), maxLines = if (mobile) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
                            color = if (enabled) colours.secondaryText else colours.disabledText, style = metadataStyle)
                    }
                }
                if (position != null) Text(position, Modifier.padding(horizontal = 6.dp),
                    color = colours.secondaryText, style = metadataStyle)
                PrestoSelectionMark(selected, focused = false, enabled = enabled)
            }
        }
    }
}

@Composable
private fun TrailerArtwork(result: ArtworkResult<Bitmap>, modifier: Modifier) {
    val colours = LocalPrestoColours.current
    val base = colours.background
    Box(modifier) {
        if (result is ArtworkResult.Ready) {
            ArtworkImage(result, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                0.02f to base, 0.14f to base.copy(alpha = 0.95f), 0.46f to base.copy(alpha = 0.55f),
                0.75f to Color.Transparent,
            )))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                0.40f to Color.Transparent, 0.86f to base.copy(alpha = 0.80f), 1f to base,
            )))
        }
    }
}

@Composable
private fun Modifier.artworkEdge(focused: Boolean, shape: Shape): Modifier {
    val colour = LocalPrestoColours.current.text.copy(alpha = 0.74f)
    return if (focused) border(1.5.dp, colour, shape) else this
}

@Composable
private fun artworkDisplayWidth(width: Dp, representation: ArtworkRepresentation): Int {
    val pixels = with(LocalDensity.current) { width.roundToPx() }
    val cap = when (representation) {
        ArtworkRepresentation.POSTER -> 400
        ArtworkRepresentation.HERO -> 1280
        ArtworkRepresentation.THUMBNAIL -> 640
    }
    // Bucket small layout variations so the same representation can share a decode.
    return (((pixels.coerceIn(1, cap) + 63) / 64) * 64).coerceAtMost(cap)
}

@Composable
private fun BindArtwork(
    host: PlaybackSetupHost,
    visit: Any,
    requests: List<ArtworkRequest?>,
    neighbours: Int,
    background: ArtworkRequest? = null,
    visibleItems: () -> List<Int>,
) {
    val owner = remember(visit) { Any() }
    val visible by rememberUpdatedState(visibleItems)
    val generation = host.context.artwork?.demandGeneration?.collectAsState()
    DisposableEffect(host, owner) {
        host.artwork.attach(owner)
        onDispose { host.artwork.detach(owner) }
    }
    LaunchedEffect(host, owner, generation, requests, background) {
        snapshotFlow {
            val current = generation?.value
            val desired = if (current == null || !host.permitsArtwork(visit)) emptyMap() else buildMap {
                background?.let { put(it, ArtworkPriority.BACKGROUND) }
                artworkViewport(requests.size, visible(), neighbours).forEach { (index, priority) ->
                    requests[index]?.let { put(it, priority) }
                }
            }
            current to desired
        }.collect { (current, desired) -> host.updateArtwork(visit, owner, current, desired) }
    }
}

private fun durationText(seconds: Long): String {
    val minutes = seconds / 60
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (minutes < 60) "$minutes:$remainder"
    else "${minutes / 60}:${(minutes % 60).toString().padStart(2, '0')}:$remainder"
}

@Composable
private fun MaterialSelectionFeedback(host: PlaybackSetupHost, visit: Any, afterPlacement: Boolean = false) {
    val message = when {
        host.selectingMaterial -> R.string.playback_material_preparing
        else -> when (host.selectionOutcome) {
            null, SetupMaterialOutcome.COMMITTED, SetupMaterialOutcome.REUSED -> null
            SetupMaterialOutcome.CANCELLED -> R.string.playback_material_cancelled
            SetupMaterialOutcome.DEADLINE -> R.string.playback_material_deadline
            SetupMaterialOutcome.BLOCKING_DECLARATION -> R.string.playback_material_blocked
            else -> R.string.playback_material_failed
        }
    }
    if (message != null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(message), Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall)
            if (host.selectingMaterial) {
                PrestoButton(onClick = { host.cancelSelection(visit) },
                    modifier = Modifier.trackTvFocus(PlaybackSetupControl.CANCEL_SELECTION, afterPlacement = afterPlacement)
                        .materialSelectionActivation(visit), minHeight = TvTokens.denseRowHeight) {
                    Text(stringResource(R.string.playback_selection_cancel))
                }
            }
        }
    }
}

internal fun trailerInitialFocus(view: PreviewCatalogueView?, locked: SetupMaterialIdentity?, watchEnabled: Boolean): Any {
    val available = view?.selectable.orEmpty()
    val selected = available.firstOrNull {
        locked != null && locked.programmeId == it.metadata.programmeId && locked.previewId == it.metadata.id
    } ?: available.firstOrNull()
    return selected?.metadata?.let { SetupMaterialIdentity(it.programmeId, it.id) }
        ?: if (watchEnabled) PlaybackSetupControl.WATCH_ON_APPLE_TV else PlaybackSetupControl.DONE
}

internal fun trailerFocusTarget(
    view: PreviewCatalogueView?,
    locked: SetupMaterialIdentity?,
    previous: Any?,
    working: Boolean,
    watchEnabled: Boolean,
    keepBack: Boolean,
): Any = when (previous) {
    PlaybackSetupControl.DONE -> if (keepBack) previous else trailerInitialFocus(view, locked, watchEnabled)
    PlaybackSetupControl.WATCH_ON_APPLE_TV -> if (watchEnabled) previous else trailerInitialFocus(view, locked, watchEnabled)
    PlaybackSetupControl.CANCEL_SELECTION -> if (working) previous else trailerInitialFocus(view, locked, watchEnabled)
    is SetupMaterialIdentity -> if (view?.selectable?.any {
            it.metadata.programmeId == previous.programmeId && it.metadata.id == previous.previewId
        } == true
    ) previous else trailerInitialFocus(view, locked, watchEnabled)
    else -> trailerInitialFocus(view, locked, watchEnabled)
}

internal fun trailerRailBoundary(
    identity: SetupMaterialIdentity,
    selectable: List<SetupMaterialIdentity>,
    direction: FocusDirection,
): Boolean = when (direction) {
    FocusDirection.Left -> identity == selectable.firstOrNull()
    FocusDirection.Right -> identity == selectable.lastOrNull()
    else -> false
}

internal fun fullyVisible(offset: Int, size: Int, start: Int, end: Int): Boolean =
    offset >= start && offset + size <= end

internal suspend fun restoreTrailerFocus(
    focus: TvPageFocus,
    target: Any,
    index: Int,
    visible: () -> Boolean,
    reveal: suspend (Int) -> Unit,
) {
    if (index >= 0) {
        if (!visible()) reveal(index)
        snapshotFlow { visible() }.first { it }
    }
    focus.restorePlacedControl(target)
}

internal suspend fun restoreMaterialFocus(
    focus: TvPageFocus,
    target: Any,
    index: Int,
    visible: () -> Boolean,
    reveal: suspend (Int) -> Unit,
    awaitFrame: suspend () -> Unit = { withFrameNanos { } },
) {
    if (index >= 0 && !visible()) {
        reveal(index)
        snapshotFlow { visible() }.first { it }
    }
    awaitFrame()
    focus.restoreControl(target)
}

/** Submit an OK release only to the control and visit that received its initial press. */
@Composable
internal fun Modifier.materialSelectionActivation(visit: Any): Modifier {
    val press = remember(visit) { MaterialSelectionPress() }
    return onFocusChanged { if (!it.isFocused) press.clear() }.onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        when (key.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_SPACE -> !press.accept(
                key.action, key.keyCode, key.deviceId, key.downTime, key.repeatCount, key.isCanceled,
            )
            else -> false
        }
    }
}

internal class MaterialSelectionPress {
    private data class Press(val code: Int, val device: Int, val time: Long)
    private var active: Press? = null

    fun accept(action: Int, code: Int, device: Int, time: Long, repeats: Int, cancelled: Boolean): Boolean {
        val event = Press(code, device, time)
        return when (action) {
            KeyEvent.ACTION_DOWN -> (repeats == 0 && !cancelled).also { if (it) active = event }
            KeyEvent.ACTION_UP -> (active == event && !cancelled).also { clear() }
            else -> false
        }
    }

    fun clear() { active = null }
}
