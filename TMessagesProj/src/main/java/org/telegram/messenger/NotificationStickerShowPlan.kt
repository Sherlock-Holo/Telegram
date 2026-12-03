package org.telegram.messenger

/**
 * Chooses how a sticker-like notification message is tracked at show time.
 * Waiting still requires the notification side to be allowed to prepare/download.
 * If it is not, a late-fill session can still be opened so a later chat download
 * can silently attach a cover.
 */
internal object NotificationStickerShowPlan {
    enum class Kind { NONE, POST_WITH_MEDIA, WAIT_FOR_MEDIA, LATE_FILL }

    @JvmStatic
    fun decide(
        eligibleSticker: Boolean,
        mediaComplete: Boolean,
        canPrepare: Boolean,
        canAwaitLateFill: Boolean,
    ): Kind {
        if (!eligibleSticker) return Kind.NONE
        if (mediaComplete) return Kind.POST_WITH_MEDIA
        if (canPrepare) return Kind.WAIT_FOR_MEDIA
        if (canAwaitLateFill) return Kind.LATE_FILL
        return Kind.NONE
    }
}
