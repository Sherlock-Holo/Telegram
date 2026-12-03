package org.telegram.messenger;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.List;
import org.telegram.messenger.NotificationStickerMediaPolicy.ActionType;
import org.telegram.messenger.NotificationStickerMediaPolicy.Key;
import org.telegram.messenger.NotificationStickerMediaPolicy.State;
import org.telegram.messenger.NotificationStickerPrepBridge.AfterDownload;
import org.telegram.messenger.NotificationStickerShowPlan.Kind;

/**
 * Isolated coverage for late-fill sessions when notification autoload is off,
 * removal of the 1 MiB document cap, and cover-cache LRU without a 7-day hard delete.
 */
public final class NotificationStickerLateFillAndCacheTest {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        autoloadDeniedStillOpensLateFillSession();
        laterFileLoadedSilentlyFillsWithoutNotificationLoad();
        cancelledLateFillIsDropped();
        openLateFillDoesNotOverrideTrackedSessions();
        showPlanChoosesLateFillWhenAutoloadDenied();
        showPlanKeepsExistingWaitAndCompletePaths();
        documentSizeIsNotAPrepareOrDecodeGate();
        cacheKeepsOldCoversUnderQuota();
        cacheEvictsOldestWhenOverFileOrByteQuota();
        cacheDeletesStaleTempFilesOnly();
        reuseTouchesCoverMtime();
        trimExceptionsAreSwallowed();
        touchIgnoresFilesOutsideCoverDir();
        System.out.println("OK: " + assertions + " late-fill/cache assertions passed");
    }

    private static void check(String name, boolean value) {
        assertions++;
        if (!value) throw new AssertionError(name);
    }

    private static Key key(int account, long dialogId, int messageId) {
        return new Key(account, dialogId, messageId);
    }

    private static boolean prepareIfActive(NotificationStickerMediaPolicy policy, NotificationStickerLoadTracker tracker, Key key, String fileName, boolean retry) {
        // Same guard as Images.requestStickerNotificationLoad.
        if (!policy.isActive(key)) return false;
        if (!tracker.shouldStart(fileName, key, policy.tokenOf(key), retry)) return false;
        tracker.onStarted(fileName, key, policy.tokenOf(key));
        return true;
    }

    // Autoload/canPrepare is false and the file is missing: still open a late-fillable session.
    private static void autoloadDeniedStillOpensLateFillSession() {
        check("autoload false + missing file still late-fills",
                NotificationStickerShowPlan.decide(true, false, false, true) == Kind.LATE_FILL);

        NotificationStickerMediaPolicy policy = new NotificationStickerMediaPolicy();
        Key key = key(0, 10, 1);
        policy.openLateFill(key);
        check("late-fill starts in POSTED_TEXT", policy.stateOf(key) == State.POSTED_TEXT);
        check("late-fill session is not active, so notification loadFile is not started", !policy.isActive(key));
        List<Key> needs = policy.needsMediaKeys(0);
        check("late-fill session is visible to fileLoaded / collectReadyMedia", needs.size() == 1 && needs.get(0).equals(key));
        List<Key> late = policy.lateFillKeys(0);
        check("lateFillKeys includes the session", late.size() == 1 && late.get(0).equals(key));
        check("document.size==0 does not block opening a late-fill session", policy.stateOf(key) == State.POSTED_TEXT);
    }

    // Chat later finishes the same file: decode / collect, then silent fill. No post-window loadFile.
    private static void laterFileLoadedSilentlyFillsWithoutNotificationLoad() {
        NotificationStickerMediaPolicy policy = new NotificationStickerMediaPolicy();
        NotificationStickerLoadTracker tracker = new NotificationStickerLoadTracker();
        Key key = key(0, 11, 2);
        policy.openLateFill(key);
        check("still not active after open", !policy.isActive(key));
        check("notification side does not start loadFile in late-fill",
                !prepareIfActive(policy, tracker, key, "same-sticker.tgs", false));
        check("retry flag still cannot start loadFile after the window",
                !prepareIfActive(policy, tracker, key, "same-sticker.tgs", true));

        check("TGS/WebM fileLoaded starts late decode, not a new download window",
                NotificationStickerPrepBridge.afterDownload(State.POSTED_TEXT, false, true, true) == AfterDownload.PREPARE_DECODE);
        check("static/complete fileLoaded collects for silent fill",
                NotificationStickerPrepBridge.afterDownload(State.POSTED_TEXT, true, false, true) == AfterDownload.COLLECT_ONLY);

        NotificationStickerMediaPolicy.Decision fill = policy.onMediaReady(key, policy.tokenOf(key));
        check("later fileLoaded yields SILENT_FILL_MEDIA", fill.type == ActionType.SILENT_FILL_MEDIA);
        check("late fill completes the session", policy.stateOf(key) == State.COMPLETED);
        check("completed session is no longer active", !policy.isActive(key));
    }

    private static void cancelledLateFillIsDropped() {
        NotificationStickerMediaPolicy policy = new NotificationStickerMediaPolicy();
        Key key = key(0, 12, 3);
        policy.openLateFill(key);
        policy.cancelKey(key);
        check("cancel still applies to a late-fill session", policy.stateOf(key) == State.CANCELLED);
        check("cancelled late-fill is not in needsMediaKeys", policy.needsMediaKeys(0).isEmpty());
        check("fileLoaded after cancel is ignored by the bridge",
                NotificationStickerPrepBridge.afterDownload(State.CANCELLED, true, false, true) == AfterDownload.IGNORE);
        check("onMediaReady after cancel is skipped", policy.onMediaReady(key, policy.tokenOf(key)).type == ActionType.SKIP);
        check("openLateFill does not revive a cancelled session", policy.openLateFill(key).type == ActionType.SKIP);
        check("cancelled stays cancelled", policy.stateOf(key) == State.CANCELLED);
    }

    private static void openLateFillDoesNotOverrideTrackedSessions() {
        NotificationStickerMediaPolicy policy = new NotificationStickerMediaPolicy();
        Key waiting = key(1, 20, 1);
        NotificationStickerMediaPolicy.Decision defer = policy.onBuild(waiting, false, true);
        check("openLateFill leaves WAITING alone", policy.openLateFill(waiting).type == ActionType.NONE);
        check("WAITING unchanged", policy.stateOf(waiting) == State.WAITING);
        check("WAITING token unchanged", policy.tokenOf(waiting) == defer.token);

        policy.onTimeout(waiting, defer.token);
        check("openLateFill leaves RETRYING alone", policy.stateOf(waiting) == State.POSTED_TEXT_RETRYING);
        policy.openLateFill(waiting);
        check("still RETRYING", policy.stateOf(waiting) == State.POSTED_TEXT_RETRYING);

        Key complete = key(1, 21, 1);
        policy.onBuild(complete, true, true);
        policy.openLateFill(complete);
        check("COMPLETED is not demoted", policy.stateOf(complete) == State.COMPLETED);

        Key late = key(1, 22, 1);
        policy.openLateFill(late);
        long token = policy.tokenOf(late);
        policy.openLateFill(late);
        check("second openLateFill keeps the same POSTED_TEXT token", policy.tokenOf(late) == token && policy.stateOf(late) == State.POSTED_TEXT);
    }

    private static void showPlanChoosesLateFillWhenAutoloadDenied() {
        check("ineligible message gets no session",
                NotificationStickerShowPlan.decide(false, false, false, false) == Kind.NONE);
        check("unsupported type or missing document or encrypted does not late-fill",
                NotificationStickerShowPlan.decide(true, false, false, false) == Kind.NONE);
        check("autoload false still late-fills a supported sticker",
                NotificationStickerShowPlan.decide(true, false, false, true) == Kind.LATE_FILL);
    }

    private static void showPlanKeepsExistingWaitAndCompletePaths() {
        check("on-disk complete still posts with media",
                NotificationStickerShowPlan.decide(true, true, false, true) == Kind.POST_WITH_MEDIA);
        check("complete wins over canPrepare",
                NotificationStickerShowPlan.decide(true, true, true, true) == Kind.POST_WITH_MEDIA);
        check("canPrepare still waits and may download",
                NotificationStickerShowPlan.decide(true, false, true, true) == Kind.WAIT_FOR_MEDIA);
        check("canPrepare waits even if late-fill would also be possible",
                NotificationStickerShowPlan.decide(true, false, true, false) == Kind.WAIT_FOR_MEDIA);
        check("ineligible complete is ignored",
                NotificationStickerShowPlan.decide(false, true, true, true) == Kind.NONE);
    }

    private static void documentSizeIsNotAPrepareOrDecodeGate() {
        long overCap = 1024L * 1024 + 1;
        check("empty source is still not decodable", !NotificationStickerFrameCache.canUseSourceFile(0));
        check("negative length is not decodable", !NotificationStickerFrameCache.canUseSourceFile(-1));
        check("tiny source may be decoded", NotificationStickerFrameCache.canUseSourceFile(1));
        check("exactly 1 MiB may be decoded", NotificationStickerFrameCache.canUseSourceFile(1024L * 1024));
        check("over 1 MiB is not rejected", NotificationStickerFrameCache.canUseSourceFile(overCap));
        check("a several-MiB on-disk file may still be decoded", NotificationStickerFrameCache.canUseSourceFile(5L * 1024 * 1024));
        check("cover cache file cap is unchanged at 200", NotificationStickerFrameCache.MAX_FILES == 200);
        check("cover cache byte cap is unchanged at 20 MB", NotificationStickerFrameCache.MAX_BYTES == 20L * 1024 * 1024);
    }

    private static void cacheKeepsOldCoversUnderQuota() throws Exception {
        File dir = Files.createTempDirectory("notif-sticker-cache-under").toFile();
        try {
            long now = 1_700_000_000_000L;
            File oldCover = writeFile(new File(dir, "sticker_old.webp"), 64);
            long eightDays = 8L * 24 * 60 * 60 * 1000;
            if (!oldCover.setLastModified(now - eightDays)) throw new AssertionError("seeded 8-day-old mtime");
            NotificationStickerFrameCache.trim(dir, now);
            check("under quota, a cover older than 7 days is kept", oldCover.isFile());
        } finally {
            deleteTree(dir);
        }
    }

    private static void cacheEvictsOldestWhenOverFileOrByteQuota() throws Exception {
        File filesDir = Files.createTempDirectory("notif-sticker-cache-files").toFile();
        File bytesDir = Files.createTempDirectory("notif-sticker-cache-bytes").toFile();
        try {
            long now = 1_700_000_000_000L;
            File[] files = new File[5];
            for (int i = 0; i < files.length; i++) {
                files[i] = writeFile(new File(filesDir, "sticker_" + i + ".webp"), 10);
                if (!files[i].setLastModified(now - (5 - i) * 60_000L)) throw new AssertionError("set file mtime " + i);
            }
            NotificationStickerFrameCache.trim(filesDir, now, 3, 20L * 1024 * 1024, 60_000L);
            check("over file quota evicts oldest", !files[0].exists() && !files[1].exists());
            check("newest files remain within 3-file quota", files[2].isFile() && files[3].isFile() && files[4].isFile());

            File oldest = writeFile(new File(bytesDir, "old.webp"), 1000);
            File mid = writeFile(new File(bytesDir, "mid.webp"), 1000);
            File newest = writeFile(new File(bytesDir, "new.webp"), 1000);
            if (!(oldest.setLastModified(now - 3_000) && mid.setLastModified(now - 2_000) && newest.setLastModified(now - 1_000))) throw new AssertionError("byte mtimes");
            NotificationStickerFrameCache.trim(bytesDir, now, 200, 2500L, 60_000L);
            check("over byte quota evicts oldest first", !oldest.exists());
            check("remaining covers fit the byte quota", mid.isFile() && newest.isFile());
            check("production file quota constant is 200", NotificationStickerFrameCache.MAX_FILES == 200);
            check("production byte quota constant is 20 MB", NotificationStickerFrameCache.MAX_BYTES == 20L * 1024 * 1024);

            // Default 200-file cap: 201 tiny covers, oldest evicted, the rest kept.
            File defaultDir = Files.createTempDirectory("notif-sticker-cache-200").toFile();
            try {
                File first = null;
                File last = null;
                for (int i = 0; i < 201; i++) {
                    File file = writeFile(new File(defaultDir, "c" + i + ".webp"), 1);
                    if (!file.setLastModified(now - (201 - i) * 1_000L)) throw new AssertionError("default-cap mtime " + i);
                    if (i == 0) first = file;
                    if (i == 200) last = file;
                }
                NotificationStickerFrameCache.trim(defaultDir, now);
                check("default 200-file cap evicts the oldest", first != null && !first.exists());
                check("default 200-file cap keeps the newest", last != null && last.isFile());
                File[] left = defaultDir.listFiles();
                check("default cap leaves 200 files", left != null && left.length == 200);
            } finally {
                deleteTree(defaultDir);
            }
        } finally {
            deleteTree(filesDir);
            deleteTree(bytesDir);
        }
    }

    private static void cacheDeletesStaleTempFilesOnly() throws Exception {
        File dir = Files.createTempDirectory("notif-sticker-cache-tmp").toFile();
        try {
            long now = 1_700_000_000_000L;
            File staleTmp = writeFile(new File(dir, "sticker_1.webp.tmp"), 32);
            File freshTmp = writeFile(new File(dir, "sticker_2.webp.tmp"), 32);
            File oldCover = writeFile(new File(dir, "sticker_1.webp"), 32);
            if (!(staleTmp.setLastModified(now - 61_000L)
                    && freshTmp.setLastModified(now - 10_000L)
                    && oldCover.setLastModified(now - 8L * 24 * 60 * 60 * 1000))) throw new AssertionError("tmp mtimes");
            NotificationStickerFrameCache.trim(dir, now);
            check("stale .tmp older than 60s is deleted", !staleTmp.exists());
            check("fresh .tmp is kept under quota", freshTmp.isFile());
            check("finished cover older than 7 days is not hard-deleted", oldCover.isFile());
        } finally {
            deleteTree(dir);
        }
    }

    private static void reuseTouchesCoverMtime() throws Exception {
        File dir = Files.createTempDirectory("notif-sticker-cache-touch").toFile();
        try {
            long now = 1_700_000_000_000L;
            File stale = writeFile(new File(dir, "sticker_touch.webp"), 16);
            long twoHoursAgo = now - 2L * 60 * 60 * 1000;
            if (!stale.setLastModified(twoHoursAgo)) throw new AssertionError("touch seed");
            NotificationStickerFrameCache.touch(stale, now);
            check("reuse after more than 1 hour updates lastModified", Math.abs(stale.lastModified() - now) < 2_000);

            File fresh = writeFile(new File(dir, "sticker_fresh.webp"), 16);
            long tenMinutesAgo = now - 10 * 60 * 1000L;
            if (!fresh.setLastModified(tenMinutesAgo)) throw new AssertionError("fresh seed");
            NotificationStickerFrameCache.touch(fresh, now);
            check("reuse within 1 hour keeps lastModified", Math.abs(fresh.lastModified() - tenMinutesAgo) < 2_000);
        } finally {
            deleteTree(dir);
        }
    }

    private static void trimExceptionsAreSwallowed() throws Exception {
        File dir = Files.createTempDirectory("notif-sticker-cache-trim-error").toFile();
        try {
            File cover = writeFile(new File(dir, "sticker_kept.webp"), 32);
            long mtime = cover.lastModified();
            NotificationStickerFrameCache.trim(dir, System.currentTimeMillis(), 200, 20L * 1024 * 1024, 60_000L, d -> {
                throw new RuntimeException("trim boom");
            });
            check("trim exception is swallowed and the written cover remains", cover.isFile());
            check("trim exception does not rewrite or delete the cover", cover.length() == 32 && cover.lastModified() == mtime);
        } finally {
            deleteTree(dir);
        }
    }

    private static void touchIgnoresFilesOutsideCoverDir() throws Exception {
        File coverDir = Files.createTempDirectory("notif-sticker-cache-cover").toFile();
        File chatDir = Files.createTempDirectory("notif-sticker-cache-chat").toFile();
        try {
            long now = 1_700_000_000_000L;
            File foreign = writeFile(new File(chatDir, "static.webp"), 16);
            long twoHoursAgo = now - 2L * 60 * 60 * 1000;
            if (!foreign.setLastModified(twoHoursAgo)) throw new AssertionError("foreign seed");
            NotificationStickerFrameCache.touch(foreign, now, coverDir);
            check("static webp in the chat cache is not touched", Math.abs(foreign.lastModified() - twoHoursAgo) < 2_000);

            File cover = writeFile(new File(coverDir, "sticker_cover.webp"), 16);
            if (!cover.setLastModified(twoHoursAgo)) throw new AssertionError("cover seed");
            NotificationStickerFrameCache.touch(cover, now, coverDir);
            check("cover in the allowed directory is still touched", Math.abs(cover.lastModified() - now) < 2_000);
        } finally {
            deleteTree(coverDir);
            deleteTree(chatDir);
        }
    }

    private static File writeFile(File file, int size) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[size]);
        }
        return file;
    }

    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }
}
