package com.wildstring.app.ui

/** Temporary action results take priority over a podcast queue sync notice. */
internal fun nextSnackbarMessage(mutationMessage: String?, syncError: String?): String? =
    mutationMessage ?: syncError
