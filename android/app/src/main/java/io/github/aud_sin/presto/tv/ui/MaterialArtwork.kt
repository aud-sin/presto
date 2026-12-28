package io.github.aud_sin.presto.tv.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.tv.material3.SelectableSurfaceDefaults
import androidx.tv.material3.Surface
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkLoader
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkPriority
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkRequest
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkResult

/** Bridges the current viewport to consumer-owned leases. One owner can withdraw only its own demand. */
internal class MaterialArtwork(private val admission: ArtworkLoader<Bitmap>.Admission?) {
    private var owner: Any? = null
    private var generation: Any? = null
    private val leases = mutableStateMapOf<ArtworkRequest, ArtworkLoader<Bitmap>.Lease>()

    fun attach(owner: Any) {
        if (this.owner !== owner) {
            clear()
            this.owner = owner
        }
    }

    fun detach(owner: Any) {
        if (this.owner === owner) {
            this.owner = null
            clear()
        }
    }

    fun clear() {
        leases.values.forEach { it.close() }
        leases.clear()
    }

    fun update(owner: Any, generation: Any?, desired: Map<ArtworkRequest, ArtworkPriority>) {
        if (this.owner !== owner || admission == null || admission.demandGeneration.value !== generation) return
        if (this.generation !== generation) {
            clear()
            this.generation = generation
        }
        if (generation == null) return
        leases.keys.filter { it !in desired }.forEach { leases.remove(it)?.close() }
        desired.entries.sortedBy { it.value }.forEach { (request, priority) ->
            val existing = leases[request]
            if (existing != null) existing.prioritise(priority)
            else admission.demand(request, priority)?.let { leases[request] = it }
        }
    }

    fun isCurrentFailure(request: ArtworkRequest, failure: ArtworkResult.Failed) =
        leases[request]?.result?.value === failure

    @Composable
    fun result(request: ArtworkRequest?): ArtworkResult<Bitmap> {
        val lease = leases[request] ?: return ArtworkResult.Withdrawn
        return key(lease) {
            val state by lease.result.collectAsState()
            if (lease.result.value === ArtworkResult.Withdrawn) ArtworkResult.Withdrawn else state
        }
    }
}

@Composable
internal fun ArtworkImage(result: ArtworkResult<Bitmap>, modifier: Modifier = Modifier) {
    val bitmap = (result as? ArtworkResult.Ready)?.image ?: return
    Image(remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null, modifier = modifier,
        contentScale = ContentScale.Crop)
}

@Composable
internal fun ArtworkChoice(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    shape: Shape,
    enabled: Boolean = true,
    category: Boolean = false,
    role: Role = if (category) Role.RadioButton else Role.Button,
    keepFocusBounds: Boolean = false,
    content: @Composable BoxScope.(Boolean) -> Unit,
) {
    val colours = LocalPrestoColours.current
    if (LocalMobileCompatibility.current) {
        MobileSurface(modifier.then(if (category) Modifier.heightIn(min = 48.dp) else Modifier),
            onClick, enabled, shape, role, selected,
            container = if (category && selected) colours.accent.copy(alpha = .15f)
                else if (category) colours.surface else Color.Transparent,
            foreground = colours.text) { content(false) }
        return
    }
    var focused by remember { mutableStateOf(false) }
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val magnification by animateFloatAsState(
        when {
            pressed -> if (category) 0.97f else 1.015f
            focused -> if (category) 1.08f else 1.085f
            else -> 1f
        },
        tween(if (pressed) 80 else if (category) 150 else 185, easing = CubicBezierEasing(0.18f, 0.8f, 0.25f, 1f)),
        label = "Artwork focus",
    )
    val scaleModifier = if (keepFocusBounds) {
        // Draw the poster's zoom without moving the bounds used by focus relocation.
        Modifier.drawWithContent {
            scale(scaleX = magnification, scaleY = magnification) { this@drawWithContent.drawContent() }
        }
    } else {
        Modifier.graphicsLayer { scaleX = magnification; scaleY = magnification }
    }
    val plain = if (category) colours.control else Color.Transparent
    val highlight = if (category) colours.focus else Color.Transparent
    val onHighlight = if (category) colours.onFocus else colours.text
    Surface(
        selected = selected,
        onClick = onClick,
        modifier = modifier.mobileTap(onClick.takeIf { enabled }).onFocusChanged { focused = it.isFocused }
            .focusProperties { if (!enabled) canFocus = false }
            .semantics {
                this.role = role
                this.selected = selected
            }
            .zIndex(if (focused) 1f else 0f).then(scaleModifier),
        enabled = enabled,
        interactionSource = interactions,
        shape = SelectableSurfaceDefaults.shape(shape = shape),
        scale = SelectableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = 1f,
            focusedSelectedScale = 1f, pressedSelectedScale = 1f),
        colors = SelectableSurfaceDefaults.colors(
            containerColor = plain, contentColor = colours.text,
            selectedContainerColor = highlight, selectedContentColor = onHighlight,
            focusedContainerColor = highlight, focusedContentColor = onHighlight,
            focusedSelectedContainerColor = highlight, focusedSelectedContentColor = onHighlight,
            pressedContainerColor = highlight, pressedContentColor = onHighlight,
            pressedSelectedContainerColor = highlight, pressedSelectedContentColor = onHighlight,
            disabledContainerColor = Color.Transparent, disabledContentColor = colours.disabledText,
        ),
    ) { content(focused) }
}
