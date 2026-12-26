package com.golda.patchertiktok;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.golda.patchertiktok.I18n.S;

/** One export follows the resumed TikTok screen. Only the worker touches JSON and storage. */
final class CommentProgress implements Application.ActivityLifecycleCallbacks {
    private static final int RUNNING = 0xFF25E0DC;
    private static final int WAITING = 0xFFFFCD55;
    private final Application app;
    private final CommentExport job;
    private final String author;
    private final CommentNotice notice;
    private final long started = SystemClock.elapsedRealtime();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = Safe.run("comment progress", this::tick);
    private CommentBar bar;
    private DownloadSheet.Progress details;
    private boolean finished;

    CommentProgress(Application app, CommentExport job, String username) {
        this.app = app;
        this.job = job;
        notice = new CommentNotice(app);
        author = username.isEmpty() ? job.videoId : "@" + username;
    }

    void start(Activity activity) {
        app.registerActivityLifecycleCallbacks(this);
        onActivityResumed(activity);
        main.postDelayed(tick, 1000);
    }

    private void tick() {
        if (finished) return;
        main.postDelayed(tick, 1000);
        refresh();
    }

    private void expand(Activity activity) {
        if (finished || activity.isFinishing() || activity.isDestroyed()) return;
        if (details != null && details.dialog.isShowing()) return;
        details = new DownloadSheet.Progress(activity, author, () -> {
            if (!finished && !job.saving) job.stop = true;
            refresh();
        });
        refresh();
    }

    private void refresh() {
        long elapsed = SystemClock.elapsedRealtime() - started;
        int count = job.total;
        int roots = Math.min(count, job.roots);
        long expected = job.expectedTotal;
        long request = job.requestStarted;
        boolean ending = job.stop || job.saving;
        boolean waiting = !ending && request != 0 && System.nanoTime() - request >= 5_000_000_000L;
        int color = waiting ? WAITING : RUNNING;
        String state = I18n.get(ending ? S.DL_FINISHING : waiting ? S.DL_WAITING
                : job.readingReplies ? S.DL_GET_REPLIES : S.DL_COMMENTS_STARTED);
        // 100% is reserved for a successfully published file.
        int percent = !ending && expected > count ? (int) (count * 100L / expected) : -1;
        String total = ExactCounts.full(count);
        String amount = String.format(I18n.locale(), I18n.get(S.DL_RECEIVED), total);
        if (percent >= 0) amount += "  ·  " + percent + "%";
        String time = LiveStreams.elapsed(elapsed);
        notice.update(elapsed, state, amount, percent);
        if (bar != null) bar.update(state, amount, time, percent, color);
        if (details != null && !details.dialog.isShowing()) details = null;
        if (details == null) return;
        details.status.setText(percent >= 0 ? state + "  ·  " + percent + "%" : state);
        CommentBar.progress(details.gauge, percent, color);
        details.comments.setText(ExactCounts.full(roots));
        details.replies.setText(ExactCounts.full(count - roots));
        details.total.setText(percent >= 0 ? total + " / " + ExactCounts.full(expected) : total);
        String speed = String.format(I18n.locale(), "%.1f", count * 1000d / Math.max(1000, elapsed));
        details.rate.setText(String.format(I18n.locale(), I18n.get(S.DL_PER_SECOND), speed));
        details.elapsed.setText(time);
        details.stop.setEnabled(!ending);
        details.stop.setAlpha(ending ? 0.5f : 1f);
    }

    void finish(String path) {
        finished = true;
        main.removeCallbacks(tick);
        app.unregisterActivityLifecycleCallbacks(this);
        dismissDetails();
        boolean saved = path != null;
        boolean cancelled = !saved && job.stop && job.total == 0;
        String message = saved ? String.format(I18n.locale(),
                I18n.get(job.partial ? S.DL_COMMENTS_PARTIAL : S.DL_COMMENTS_SAVED), ExactCounts.full(job.total))
                : I18n.get(cancelled ? S.DL_CANCELLED : S.DL_FAILED);
        boolean visible = bar != null && bar.isAttachedToWindow() && bar.isShown();
        boolean notified = notice.finish(message, visible);
        if (!visible) {
            if (!notified) DownloadsPlus.toast(app, saved ? message + "\n" + path : message);
            if (bar != null) bar.remove();
        } else {
            int color = cancelled ? WAITING : !saved ? 0xFFFF657D : job.partial ? 0xFFFFA752 : 0xFF53DF9F;
            bar.result(message, saved ? path : I18n.get(S.DL_COMMENTS),
                    saved && !job.partial ? Glyph.Kind.CHECK : Glyph.Kind.INFO, color);
        }
        bar = null;
    }

    @Override public void onActivityResumed(Activity activity) {
        if (finished || activity.isFinishing() || activity.isDestroyed() || activity.isInPictureInPictureMode()) return;
        Safe.run("comment progress", () -> {
            detach();
            bar = new CommentBar(activity, () -> expand(activity));
            refresh();
        }).run();
    }

    private void dismissDetails() {
        if (details == null) return;
        try { details.dialog.dismiss(); } catch (RuntimeException ignored) { }
        details = null;
    }

    private void detach() {
        dismissDetails();
        if (bar != null) bar.remove();
        bar = null;
    }

    @Override public void onActivityPaused(Activity activity) {
        if (bar != null && bar.getContext() == activity) Safe.run("comment progress", this::detach).run();
    }

    @Override public void onActivityDestroyed(Activity activity) { onActivityPaused(activity); }
    @Override public void onActivityCreated(Activity activity, Bundle state) { }
    @Override public void onActivityStarted(Activity activity) { }
    @Override public void onActivityStopped(Activity activity) { }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
}
