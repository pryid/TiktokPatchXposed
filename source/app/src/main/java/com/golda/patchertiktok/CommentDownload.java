package com.golda.patchertiktok;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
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

/** A single background export, independent of the media queue. Reopen the sheet to stop and save. */
final class CommentDownload {
    private static volatile CommentExport active;

    private CommentDownload() { }

    static Runnable addRow(List<DownloadSheet.Row> rows, Context context, Object post, DownloadName.Info info,
            boolean photo) {
        if (Build.VERSION.SDK_INT < 29 || !CommentExport.validId(info.id)) return null;
        CommentExport running = active;
        if (running != null && running.videoId.equals(info.id)) {
            rows.add(new DownloadSheet.Row(I18n.get(S.DL_COMMENTS_STOP),
                    I18n.get(S.DL_COMMENTS) + " · " + running.total, Glyph.Kind.COMMENT, DownloadSheet.VIDEO_TILE, false));
            return () -> running.stop = true;
        }
        rows.add(new DownloadSheet.Row(I18n.get(S.DL_COMMENTS), "JSON · " + Environment.DIRECTORY_DOWNLOADS,
                Glyph.Kind.COMMENT, DownloadSheet.VIDEO_TILE, false));
        return () -> start(context.getApplicationContext(), post, info, photo);
    }

    private static void start(Context app, Object post, DownloadName.Info info, boolean photo) {
        if (active != null) {
            DownloadsPlus.toast(app, I18n.get(S.DL_BUSY));
            return;
        }
        try {
            CommentExport job = new CommentExport(post, info, photo);
            ClassLoader loader = post.getClass().getClassLoader();
            active = job;
            Thread worker = new Thread(Safe.run("comments", () -> {
                try {
                    String path = save(app.getContentResolver(), job, new CommentApi(loader, job));
                    String message = String.format(I18n.locale(),
                            I18n.get(job.partial ? S.DL_COMMENTS_PARTIAL : S.DL_COMMENTS_SAVED), job.total);
                    DownloadsPlus.toast(app, message + "\n" + path);
                } catch (Exception | LinkageError error) {
                    RuntimeLog.log("comment export failed: " + error.getClass().getSimpleName());
                    if (!job.stop || job.total > 0) DownloadsPlus.toast(app, I18n.get(S.DL_FAILED));
                } finally {
                    active = null;
                }
            }), "tiktok-comment-download");
            worker.start();
            DownloadsPlus.toast(app, I18n.get(S.DL_COMMENTS_STARTED));
        } catch (Exception | LinkageError error) {
            active = null;
            DownloadsPlus.toast(app, I18n.get(S.DL_FAILED));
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
