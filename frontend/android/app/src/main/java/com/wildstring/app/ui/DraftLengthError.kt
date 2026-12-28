package com.wildstring.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.wildstring.app.R

@Composable
internal fun DraftLengthError(limit: Int) {
    Text(
        stringResource(R.string.draft_too_long, limit),
        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
    )
}
