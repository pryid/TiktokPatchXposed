package com.golda.patchertiktok;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The default tiktok-comment-downloader JSON, written one complete thread at a time. */
final class CommentExport {
    interface Source { JSONObject page(String parent, long cursor) throws Exception; }
    private interface Entry { void add(JSONObject raw) throws JSONException, IOException; }

    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx", Locale.ROOT)
            .withZone(ZoneOffset.UTC);
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,19}");
    private static final String SITE = "https://www.tiktok.com/";

    final String videoId;
    final String authorId;
    final int videoType;
    private final String url;
    private final String title;
    private final JSONObject videoAuthor;
    private final long postCount;
    volatile long expectedTotal;
    volatile int roots;
    volatile boolean readingReplies;
    volatile long requestStarted;
    volatile boolean saving;
    private int incomplete;
    private int failures;
    private long resume;
    volatile int total;
    volatile boolean stop;
    boolean partial;

    static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }

    CommentExport(Object post, DownloadName.Info info, boolean photo) throws JSONException {
        if (!validId(info.id)) throw new IllegalArgumentException("Invalid post ID");
        videoId = info.id;
        Object stats = Reflect.call(post, "getStatistics");
        Object owner = Reflect.call(stats, "getAid");
        Object count = Reflect.call(stats, "getCommentCount");
        boolean samePost = owner == null || "".equals(owner) || videoId.equals(owner);
        postCount = samePost && count instanceof Number ? ((Number) count).longValue() : 0;
        url = SITE + (info.author.isEmpty() ? "" : "@" + info.author + "/") + (photo ? "photo/" : "video/") + videoId;
        title = DownloadsPlus.text(Reflect.call(post, "getDesc"));
        Object type = Reflect.call(post, "getAwemeType");
        videoType = type instanceof Integer ? (int) type : 0;
        Object user = Reflect.call(post, "getAuthor");
        authorId = DownloadsPlus.text(Reflect.call(user, "getUid"));
        videoAuthor = user == null ? null : author(authorId, info.author, info.nickname);
    }

    void write(Writer output, Source source) throws IOException, JSONException {
        output.write("{\n  \"comments\": [");
        String reason = pages(source, null, raw -> {
            JSONObject root = thread(raw, source);
            if (roots > 1) output.write(',');
            output.write("\n    ");
            output.write(root.toString(2).replace("\n", "\n    "));
        });
        saving = true;
        if (reason != null && roots == 0) throw new IOException(reason);
        if (reason == null && incomplete > 0) reason = "replies incomplete for " + incomplete + " comment(s)";
        partial = reason != null;
        JSONObject summary = new JSONObject()
                .put("video_url", url).put("video_id", videoId)
                .put("video_title", title == null ? JSONObject.NULL : title)
                .put("video_author", videoAuthor == null ? JSONObject.NULL : videoAuthor)
                .put("downloaded_at", UTC.format(Instant.now()))
                .put("total_comments", total).put("top_level_comments", roots)
                .put("downloaded_replies", total - roots).put("downloaded_items_total", total)
                .put("resume_cursor", resume).put("partial_reason", reason);
        // The counters are only known after the last page. Append them to the same JSON object.
        output.write("\n  ],");
        output.write(summary.toString(2).substring(1));
    }

    private JSONObject thread(JSONObject raw, Source source) throws JSONException, IOException {
        roots++;
        total++;
        JSONObject root = comment(raw, null);
        Map<String, JSONObject> replies = new LinkedHashMap<>();
        String parent = root.getString("id");
        long expected = root.getLong("reply_count");
        JSONArray preview = raw.optJSONArray("reply_comment");
        if (preview != null) {
            for (int i = 0; i < preview.length(); i++) {
                JSONObject reply = preview.optJSONObject(i);
                if (validComment(reply)) reply(replies, reply, parent);
            }
        }
        if (expected > 0) {
            String error = pages(source, parent, item -> reply(replies, item, parent));
            if (error == null && replies.size() < expected) error = "fewer replies than reported";
            if (error != null) {
                root.put("_replies_error", error);
                incomplete++;
            }
        }
        JSONArray list = root.getJSONArray("replies");
        for (JSONObject reply : replies.values()) {
            String id = reply.optString("replied_to_id");
            JSONObject target = parent.equals(id) ? root : replies.get(id);
            if (target != null) {
                String username = target.getJSONObject("author").getString("username");
                if (!username.isEmpty()) reply.put("replied_to_username", username);
            }
            list.put(reply);
        }
        return root;
    }

    private String pages(Source source, String parent, Entry entry) throws IOException, JSONException {
        Set<String> seen = new HashSet<>();
        long cursor = 0;
        int emptyPages = 0;
        String problem = null;
        while (!stop) {
            // A lost connection should not cost one timeout for every remaining thread on this page.
            if (parent != null && failures >= 3) return "repeated request failures";
            JSONObject page;
            readingReplies = parent != null;
            requestStarted = System.nanoTime();
            try {
                page = source.page(parent, cursor);
            } catch (Exception error) {
                failures++;
                return stop ? "stopped" : "request failed (" + error.getClass().getSimpleName() + ")";
            } finally {
                requestStarted = 0;
            }
            if (stop) return "stopped";
            if (page == null || page.optInt("status_code", -1) != 0) {
                failures++;
                return "request refused";
            }
            failures = 0;
            // A reply page reports its own thread size. Only trust matching post-wide counts.
            if (parent == null) {
                long reported = page.optLong("total", 0);
                if (reported <= 0 || reported != postCount) expectedTotal = 0;
                else if (cursor == 0) expectedTotal = reported;
            }
            JSONArray items = page.optJSONArray("comments");
            boolean more = flag(page, "has_more");
            if (items == null) {
                if (!more && page.optLong("total", -1) == 0 && page.isNull("comments")) return problem;
                return "missing comments";
            }
            if (!more && items.length() == 0 && seen.isEmpty() && page.optLong("total") > 0)
                return "missing comments";
            int before = seen.size();
            for (int i = 0; i < items.length(); i++) {
                if (stop) return "stopped";
                JSONObject item = items.optJSONObject(i);
                if (!validComment(item)) {
                    problem = "invalid comment";
                    continue;
                }
                if (seen.add(text(item, "cid"))) entry.add(item);
            }
            if (stop) return "stopped";
            if (!more) {
                String last = text(page, "has_more");
                return "0".equals(last) || "false".equalsIgnoreCase(last) ? problem : "invalid pagination";
            }
            long next = page.optLong("cursor", -1);
            if (next <= cursor) return "cursor stalled";
            emptyPages = seen.size() == before ? emptyPages + 1 : 0;
            if (emptyPages >= 3) return "no new comments";
            cursor = next;
            if (parent == null) resume = next;
        }
        return "stopped";
    }

    private boolean validComment(JSONObject item) {
        if (!validId(text(item, "cid"))) return false;
        String post = text(item, "aweme_id");
        return post.isEmpty() || "0".equals(post) || videoId.equals(post);
    }

    private void reply(Map<String, JSONObject> replies, JSONObject raw, String parent) throws JSONException {
        String id = text(raw, "cid");
        if (!id.equals(parent) && replies.put(id, comment(raw, parent)) == null) total++;
    }

    private static JSONObject comment(JSONObject raw, String parent) throws JSONException {
        JSONObject user = raw.optJSONObject("user");
        long seconds = raw.optLong("create_time");
        JSONObject entry = new JSONObject()
                .put("id", text(raw, "cid")).put("text", text(raw, "text"))
                .put("author", author(text(user, "uid"), text(user, "unique_id"), text(user, "nickname")))
                .put("likes", raw.optLong("digg_count"))
                .put("created_at", seconds > 0 && seconds <= 253402300799L
                        ? UTC.format(Instant.ofEpochSecond(seconds)) : JSONObject.NULL)
                .put("reply_count", raw.optLong("reply_comment_total", raw.optLong("reply_count")))
                .put("replies", new JSONArray());
        if (raw.optInt("stick_position") > 0) entry.put("is_pinned", true);
        if (flag(raw, "is_author_digged")) entry.put("author_digged", true);
        JSONArray images = raw.optJSONArray("image_list");
        if (images != null && images.length() > 0) entry.put("has_image", true);
        if (hasSticker(raw.optJSONObject("cmt_sticker_struct"))) entry.put("has_sticker", true);
        if (parent != null) entry.put("parent_comment_id", parent);
        String target = text(raw, "reply_to_reply_id");
        if (validId(target)) entry.put("replied_to_id", target);
        return entry;
    }

    private static boolean hasSticker(JSONObject sticker) {
        JSONObject animated = sticker == null ? null : sticker.optJSONObject("animated_url");
        if (animated == null) return false;
        for (String key : new String[]{"high_resolution_url", "url", "thumbnail"}) {
            JSONObject variant = animated.optJSONObject(key);
            if (variant == null || variant.length() == 0) continue;
            JSONArray urls = variant.optJSONArray("url_list");
            return urls != null && urls.length() > 0;
        }
        return false;
    }

    private static JSONObject author(String id, String username, String nickname) throws JSONException {
        JSONObject author = new JSONObject().put("username", username)
                .put("nickname", nickname.isEmpty() ? username : nickname)
                .put("profile_url", username.isEmpty() ? JSONObject.NULL : SITE + "@" + username);
        if (id != null && !id.isEmpty()) author.put("user_id", id);
        return author;
    }

    private static String text(JSONObject object, String key) {
        Object value = object == null ? null : object.opt(key);
        return value instanceof String || value instanceof Number || value instanceof Boolean ? value.toString() : "";
    }

    private static boolean flag(JSONObject object, String key) {
        return object.optBoolean(key) || object.optInt(key) == 1;
    }
}
