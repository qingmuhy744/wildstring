package com.wildstring.app.data

/** Pause time and eligibility are issued by the server, not inferred from a saved queue. */
internal fun SharedPlayback.pauseEvent(): String? {
    longForm?.let { return "${it.kind}:${it.contentId}:${it.deviceId}:${it.pausedAt}" }
    return pausedAt?.takeIf { it.isNotBlank() && deviceId.isNotBlank() }?.let { "$deviceId:$it" }
}
internal fun SharedPlayback.isRecentPausedHandoff(): Boolean = when (longForm?.kind) {
    "podcast" -> longForm.source == "queue" || longForm.source == "show"
    "audiobook" -> longForm.chapterIndex != null
    null -> handoffEligible && playbackState == "paused" && trackIds.isNotEmpty() && pauseEvent() != null
    else -> false
}
internal fun SharedPlayback.canOfferHandoff(localDevice: String, seenVersion: Int, offeredPause: String?): Boolean =
    isRecentPausedHandoff() && (longForm?.deviceId ?: deviceId) != localDevice &&
        (longForm != null || version > seenVersion) && pauseEvent() != offeredPause
