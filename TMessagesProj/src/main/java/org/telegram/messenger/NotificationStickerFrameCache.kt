package org.telegram.messenger

import java.io.File

/**
 * Still-frame cover cache under files/cache/notification_stickers.
 * Evicts only after the 200-file / 20 MB quota is exceeded, oldest first by
 * lastModified. Stale .tmp files older than 60 seconds are always removed.
 * There is no age-based hard delete of finished covers.
 */
internal object NotificationStickerFrameCache {
    const val MAX_FILES = 200
    const val MAX_BYTES = 20L * 1024 * 1024
    const val TMP_MAX_AGE_MS = 60_000L
    const val TOUCH_THROTTLE_MS = 60 * 60 * 1000L

    fun interface DirectoryListing {
        fun list(dir: File): Array<File>?
    }

    /** A document or already-written source file may be decoded into a still cover. No upper size cap. */
    @JvmStatic
    fun canUseSourceFile(length: Long): Boolean = length > 0

    /**
     * Refresh LRU time for a served cover, at most once an hour.
     * When [allowedParent] is set, files outside that directory are left unchanged
     * (static WebP documents live in the chat cache and must not be touched).
     */
    @JvmStatic
    @JvmOverloads
    fun touch(file: File?, now: Long = System.currentTimeMillis(), allowedParent: File? = null) {
        if (file == null || !file.exists()) return
        if (allowedParent != null) {
            val parent = file.parentFile ?: return
            if (parent.absoluteFile != allowedParent.absoluteFile) return
        }
        if (now - file.lastModified() > TOUCH_THROTTLE_MS) {
            file.setLastModified(now)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun trim(
        dir: File?,
        now: Long = System.currentTimeMillis(),
        maxFiles: Int = MAX_FILES,
        maxBytes: Long = MAX_BYTES,
        tmpMaxAgeMs: Long = TMP_MAX_AGE_MS,
        listing: DirectoryListing? = null,
    ) {
        try {
            if (dir == null) return
            val files = if (listing != null) listing.list(dir) else dir.listFiles()
            if (files == null) return
            val alive = ArrayList<File>()
            var total = 0L
            for (file in files) {
                if (file.name.endsWith(".tmp") && now - file.lastModified() > tmpMaxAgeMs) {
                    file.delete()
                } else {
                    alive.add(file)
                    total += file.length()
                }
            }
            if (alive.size <= maxFiles && total <= maxBytes) {
                return
            }
            alive.sortWith { a, b -> java.lang.Long.compare(a.lastModified(), b.lastModified()) }
            var count = alive.size
            var i = 0
            while (i < alive.size && (count > maxFiles || total > maxBytes)) {
                val file = alive[i]
                total -= file.length()
                count--
                file.delete()
                i++
            }
        } catch (_: Throwable) {
            // Swallow: the cover may already be on disk. This file is also compiled in
            // isolated tests without FileLog, so failures are not logged here.
        }
    }
}
