package com.paos.locale

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// WindowRecomposer observes Android's animator duration scale. Compose already scales
// durations. Gate initial transforms too, so a disabled animation never flashes for a frame.
internal val LocalMotionEnabled = staticCompositionLocalOf { true }

@Composable
internal fun systemMotionEnabled(): Boolean {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    return (scale?.scaleFactor ?: 1f) > 0f
}

object PaosMotion {
    internal val settle = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)
    internal const val QUICK = 120
    internal const val REVEAL = 190
    internal const val RELEASE = 155
    private val move = spring<IntOffset>(dampingRatio = 1f, stiffness = 700f)
    val placement: FiniteAnimationSpec<IntOffset>?
        @Composable get() = if (LocalMotionEnabled.current) move else null

    @Composable
    fun color(color: Color): State<Color> {
        if (!LocalMotionEnabled.current) return rememberUpdatedState(color)
        return animateColorAsState(color, tween(QUICK, easing = settle), label = "state color")
    }

    @Composable
    fun progress(fraction: Float): State<Float> {
        val value = if (fraction.isFinite()) fraction.coerceIn(0f, 1f) else 0f
        if (!LocalMotionEnabled.current) return rememberUpdatedState(value)
        return animateFloatAsState(value, tween(RELEASE, easing = settle), label = "determinate progress")
    }
}

/** Only for small, non-interactive labels or glyphs. No animated measurement of text. */
@Composable
fun <T> PaosSwap(value: T, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    val enabled = LocalMotionEnabled.current
    AnimatedContent(
        targetState = value,
        modifier = modifier,
        contentAlignment = Alignment.Center,
        transitionSpec = {
            if (enabled) {
                (fadeIn(tween(PaosMotion.QUICK, easing = PaosMotion.settle)) togetherWith
                    fadeOut(tween(85))).using(null)
            } else {
                (EnterTransition.None togetherWith ExitTransition.None).using(null)
            }
        },
        label = "value"
    ) { item ->
        Box(if (item == value) Modifier else Modifier.clearAndSetSemantics {}) { content(item) }
    }
}

/** Keep the disclosure header anchored. Never use for whole pages, lists or gated content. */
@Composable
fun PaosReveal(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val enabled = LocalMotionEnabled.current
    AnimatedVisibility(
        visible = visible, modifier = modifier,
        enter = if (enabled) fadeIn(tween(PaosMotion.QUICK)) +
            expandVertically(tween(PaosMotion.REVEAL, easing = PaosMotion.settle), Alignment.Top)
        else EnterTransition.None,
        exit = if (enabled) fadeOut(tween(85)) +
            shrinkVertically(tween(PaosMotion.RELEASE, easing = PaosMotion.settle), Alignment.Top)
        else ExitTransition.None
    ) {
        Column(if (visible) Modifier else Modifier.clearAndSetSemantics {}) { content() }
    }
}

/**
 * An interactive body must release its inputs immediately on collapse. Only its
 * empty space shrinks. Reopening during that shrink reverses the same transition.
 */
@Composable
fun PaosDisclosureBody(expanded: Boolean, content: @Composable () -> Unit) {
    PaosReveal(expanded) {
        val height = remember { mutableIntStateOf(0) }
        if (expanded) {
            Column(Modifier.fillMaxWidth().onSizeChanged { height.intValue = it.height }) { content() }
        } else {
            Spacer(Modifier.fillMaxWidth().height(with(LocalDensity.current) { height.intValue.toDp() }))
        }
    }
}

@Composable
fun Modifier.paosDisclosure(expanded: Boolean): Modifier {
    val angle = animateFloatAsState(
        if (expanded) 180f else 0f,
        if (LocalMotionEnabled.current) tween(PaosMotion.RELEASE, easing = PaosMotion.settle) else snap(),
        label = "disclosure"
    )
    return graphicsLayer { rotationZ = angle.value }
}

/**
 * The incoming subtree owns input and semantics immediately. One layer moves into place
 * without retaining the previous page, its effects, sensitive text or image resources.
 * Use a discrete state key, never streamed text, drag position or viewport size.
 */
fun Modifier.paosChange(key: Any?, direction: Int = 0): Modifier =
    this then ChangeElement(key, direction.coerceIn(-1, 1), false)

/** Move in the logical navigation direction, including reverse transitions and RTL. */
fun Modifier.paosPage(index: Int): Modifier = this then ChangeElement(index, 0, false, ordered = true)

fun Modifier.paosEnter(): Modifier = this then ChangeElement(Unit, 0, true)

private data class ChangeElement(val key: Any?, val direction: Int, val enter: Boolean, val ordered: Boolean = false) :
    ModifierNodeElement<ChangeNode>() {
    override fun create() = ChangeNode(key, direction, enter)
    override fun update(node: ChangeNode) = node.update(key, direction, enter, ordered)
    override fun InspectorInfo.inspectableProperties() { name = "paosChange" }
}

private class ChangeNode(
    private var key: Any?, private var direction: Int, private var enter: Boolean
) : Modifier.Node(), LayoutModifierNode, CompositionLocalConsumerModifierNode {
    override val shouldAutoInvalidate = false
    private val active = mutableStateOf(false)
    private val remaining = mutableFloatStateOf(0f)
    private var job: Job? = null

    override fun onAttach() {
        if (enter) start()
    }

    override fun onReset() = reset()
    override fun onDetach() = reset()

    private fun reset() {
        job?.cancel()
        active.value = false
        remaining.floatValue = 0f
    }

    fun update(next: Any?, nextDirection: Int, onEntry: Boolean, ordered: Boolean) {
        enter = onEntry
        val previous = key
        if (previous == next) return
        key = next
        if (!isAttached) return
        // During fast retargets, settle the current displacement instead of kicking
        // the content back to the start on every event.
        if (job?.isActive == true) return
        direction = if (ordered && previous is Int && next is Int) next.compareTo(previous) else nextDirection
        start()
    }

    private fun start() {
        if (!currentValueOf(LocalMotionEnabled)) return
        active.value = true
        remaining.floatValue = 1f
        job = coroutineScope.launch {
            val duration = if (direction == 0) PaosMotion.RELEASE else PaosMotion.REVEAL
            animate(1f, 0f, animationSpec = tween(duration, easing = PaosMotion.settle)) { value, _ ->
                remaining.floatValue = value
            }
            active.value = false
        }
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val child = measurable.measure(constraints)
        val rtl = layoutDirection == LayoutDirection.Rtl
        return layout(child.width, child.height) {
            // Only the start/end change placement. No persistent layer per resting item.
            if (!active.value) child.place(0, 0)
            else child.placeWithLayer(0, 0) {
                val amount = remaining.floatValue
                val horizontal = direction != 0
                translationX = if (horizontal) direction * (if (rtl) -1 else 1) *
                    minOf(12.dp.toPx(), size.width * 0.08f) * amount else 0f
                translationY = if (horizontal) 0f else minOf(5.dp.toPx(), size.height * 0.16f) * amount
                // Keep large page surfaces opaque to avoid a full-screen offscreen buffer.
                alpha = if (horizontal || size.height > 160.dp.toPx()) 1f else 1f - 0.30f * amount
            }
        }
    }
}

/** Observes the same pointer stream as clickable without consuming, delaying or resizing it. */
fun Modifier.paosPress(enabled: Boolean = true): Modifier = if (enabled) this then PressElement else this

private object PressElement : ModifierNodeElement<PressNode>() {
    override fun create() = PressNode()
    override fun update(node: PressNode) = Unit
    override fun InspectorInfo.inspectableProperties() { name = "paosPress" }
    override fun equals(other: Any?) = other === this
    override fun hashCode() = javaClass.hashCode()
}

private class PressNode : Modifier.Node(), DrawModifierNode, PointerInputModifierNode,
    CompositionLocalConsumerModifierNode {
    private val depth = mutableFloatStateOf(0f)
    private var pressed = false
    private var hovering = false
    private var job: Job? = null

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Final) return
        val wasPressed = pressed
        val wasHovering = hovering
        when (pointerEvent.type) {
            PointerEventType.Enter -> hovering = pointerEvent.changes.any { it.type == PointerType.Mouse }
            PointerEventType.Press -> pressed = pointerEvent.changes.size == 1
            PointerEventType.Release -> pressed = false
            PointerEventType.Exit -> { hovering = false; pressed = false }
            PointerEventType.Move -> if (pressed && pointerEvent.changes.any {
                it.isConsumed || it.position.x !in 0f..bounds.width.toFloat() ||
                    it.position.y !in 0f..bounds.height.toFloat()
            }) pressed = false
        }
        if (wasPressed != pressed || wasHovering != hovering) settle()
    }

    private fun settle() {
        job?.cancel()
        if (!isAttached || !currentValueOf(LocalMotionEnabled)) {
            depth.floatValue = 0f
            return
        }
        val target = if (pressed) 1f else if (hovering) 0.28f else 0f
        if (depth.floatValue == target) return
        job = coroutineScope.launch {
            animate(depth.floatValue, target, animationSpec = tween(
                if (pressed) 75 else PaosMotion.RELEASE, easing = PaosMotion.settle
            )) { value, _ -> depth.floatValue = value }
        }
    }

    override fun onCancelPointerInput() {
        pressed = false
        hovering = false
        settle()
    }

    override fun onReset() = reset()
    override fun onDetach() = reset()

    private fun reset() {
        job?.cancel()
        pressed = false
        hovering = false
        depth.floatValue = 0f
    }

    override fun ContentDrawScope.draw() {
        val amount = depth.floatValue
        if (amount == 0f || size.maxDimension == 0f) drawContent()
        else {
            val factor = 1f - minOf(0.045f, 4.dp.toPx() / size.maxDimension) * amount
            scale(factor, factor) { this@draw.drawContent() }
        }
    }
}
