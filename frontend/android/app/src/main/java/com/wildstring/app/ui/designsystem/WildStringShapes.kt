package com.wildstring.app.ui.designsystem

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp

/** Shared by Material defaults, explicit clips, artwork borders and loading placeholders. */
internal object WildStringShapes {
    private val panelRadius = 16.dp
    private val compactRadius = 10.dp
    private val modeRadius = 18.dp

    val inlineLink = RoundedCornerShape(4.dp)
    val badge = RoundedCornerShape(6.dp)
    val cover = RoundedCornerShape(8.dp)
    val smallCover = RoundedCornerShape(6.dp)
    val row = RoundedCornerShape(8.dp)
    val compact = RoundedCornerShape(compactRadius)
    val control = RoundedCornerShape(12.dp)
    val card = RoundedCornerShape(12.dp)
    val panel = RoundedCornerShape(panelRadius)
    val floatingPanel = RoundedCornerShape(20.dp)
    val bottomSheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val pill = CircleShape

    // The inner highlights follow the inset of their respective tracks.
    val segmentInset = 3.dp
    val segment = RoundedCornerShape(compactRadius - segmentInset)
    val modePicker = RoundedCornerShape(modeRadius)
    val modeInset = 4.dp
    val modeOption = RoundedCornerShape(modeRadius - modeInset)

    private val groupStart = RoundedCornerShape(topStart = panelRadius, topEnd = panelRadius)
    private val groupEnd = RoundedCornerShape(bottomStart = panelRadius, bottomEnd = panelRadius)

    fun groupedRow(first: Boolean, last: Boolean) = when {
        first && last -> panel
        first -> groupStart
        last -> groupEnd
        else -> RectangleShape
    }
}
