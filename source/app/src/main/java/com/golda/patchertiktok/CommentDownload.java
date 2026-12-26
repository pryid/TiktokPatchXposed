package com.golda.patchertiktok;

import android.app.Activity;
import android.app.Application;
import android.content.ContentResolver;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import com.golda.patchertiktok.I18n.S;

import org.json.JSONException;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** One export at a time. Both the download menu and the progress panel control the same job. */
final class CommentDownload {
    private static CommentExport active;

    private CommentDownload() { }

    static Runnable addRow(List<DownloadSheet.Row> rows, Activity activity, Object post, DownloadName.Info info,
            boolean photo) {
        if (Build.VERSION.SDK_INT < 29 || !CommentExport.validId(info.id)) return null;
        CommentExport running = active;
        if (running != null && running.videoId.equals(info.id)) {
            rows.add(new DownloadSheet.Row(I18n.get(S.DL_COMMENTS_STOP),
                    I18n.get(S.DL_COMMENTS) + " · " + ExactCounts.full(running.total),
                    Glyph.Kind.COMMENT, DownloadSheet.VIDEO_TILE, false));
            return () -> { if (running == active && !running.saving) running.stop = true; };
        }
        rows.add(new DownloadSheet.Row(I18n.get(S.DL_COMMENTS), "JSON · " + Environment.DIRECTORY_DOWNLOADS,
                Glyph.Kind.COMMENT, DownloadSheet.VIDEO_TILE, false));
        return () -> start(activity, post, info, photo);
    }

    private static void start(Activity activity, Object post, DownloadName.Info info, boolean photo) {
        Application app = activity.getApplication();
        if (active != null) {
            DownloadsPlus.toast(app, I18n.get(S.DL_BUSY));
            return;
        }
        try {
            CommentExport job = new CommentExport(post, info, photo);
            ClassLoader loader = post.getClass().getClassLoader();
            CommentProgress progress = new CommentProgress(app, job, info.author);
            active = job;
            new Thread(Safe.run("comments", () -> download(app, loader, job, progress)),
                    "tiktok-comment-download").start();
            Safe.run("comment progress", () -> progress.start(activity)).run();
        } catch (Exception | LinkageError error) {
            active = null;
            DownloadsPlus.toast(app, I18n.get(S.DL_FAILED));
        }
    }

    private static void download(Application app, ClassLoader loader, CommentExport job, CommentProgress progress) {
        String path = null;
        try {
            path = save(app.getContentResolver(), job, new CommentApi(loader, job));
        } catch (Exception | LinkageError error) {
            if (!job.stop || job.total > 0) RuntimeLog.log("comment export failed: " + error.getClass().getSimpleName());
        } finally {
            String result = path;
            new Handler(Looper.getMainLooper()).post(Safe.run("comments", () -> {
                active = null;
                progress.finish(result);
            }));
        }
    }

    static String save(ContentResolver resolver, CommentExport job, CommentExport.Source source)
            throws IOException, JSONException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Downloads requires Android 10");
        String path = Environment.DIRECTORY_DOWNLOADS + "/comments_" + job.videoId;
        MediaDownload.Target target = new MediaDownload.Target(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), path);
        Uri row = MediaDownload.pending(resolver, target, "comments.json", "application/json");
        if (row == null) throw new IOException("MediaStore insert failed");
        boolean published = false;
        try {
            OutputStream stream = resolver.openOutputStream(row, "w");
            if (stream == null) throw new IOException("MediaStore stream unavailable");
            try (Writer out = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8))) {
                job.write(out, source);
            }
            MediaDownload.publish(resolver, row);
            published = true;
            return path;
        } finally {
            if (!published) {
                try { resolver.delete(row, null, null); } catch (RuntimeException ignored) { }
            }
        }
    }
}
