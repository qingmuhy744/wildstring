package com.wildstring.app.ui

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import kotlinx.coroutines.launch

/** The pressed target lights up locally, independent of playback and selection. */
internal data class ListFeedback(val foreground: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = FeedbackNode(interactionSource, foreground)

    internal class FeedbackNode(private val source: InteractionSource, private val color: Color) :
        Modifier.Node(), DrawModifierNode {
        private var pressed = false
        private var focused = false
        private var hovered = false

        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect {
                    when (it) {
                        is PressInteraction.Press -> pressed = true
                        is PressInteraction.Release, is PressInteraction.Cancel -> pressed = false
                        is FocusInteraction.Focus -> focused = true
                        is FocusInteraction.Unfocus -> focused = false
                        is HoverInteraction.Enter -> hovered = true
                        is HoverInteraction.Exit -> hovered = false
                    }
                    invalidateDraw()
                }
            }
        }

        override fun onReset() {
            pressed = false
            focused = false
            hovered = false
        }

        override fun ContentDrawScope.draw() {
            drawContent()
            if (pressed || hovered) drawRect(color.copy(alpha = if (pressed) .10f else .05f))
            if (focused) drawRect(color, style = Stroke(4 * density))
        }
    }
}
