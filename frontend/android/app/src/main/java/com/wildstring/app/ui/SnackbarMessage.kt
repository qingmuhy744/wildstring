package com.wildstring.app.ui

/** Catalog and connection errors stay with their own retry controls. */
internal fun nextSnackbarMessage(state: MusicState, syncError: String?): String? =
    state.mutationMessage ?: syncError
