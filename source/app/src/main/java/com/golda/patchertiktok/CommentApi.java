package com.golda.patchertiktok;

import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Map;

/** Use TikTok's comment Retrofit client for both read-only lists, with the current app session. */
final class CommentApi implements CommentExport.Source {
    private final CommentExport post;
    private final Object api;
    private final Method get;
    private final Method execute;
    private final Field body;
    private boolean started;

    CommentApi(ClassLoader loader, CommentExport post) throws ReflectiveOperationException {
        this.post = post;
        Class<?> owner = Class.forName("com.ss.android.ugc.aweme.comment.commentlist.api.CommentApi", true, loader);
        Class<?> common = Class.forName("com.ss.android.ugc.aweme.net.CommonApi", false, loader);
        // The client and the response body have obfuscated field names in 47.6.3.
        Field client = uniqueField(owner, true, null);
        api = client.getType().getMethod("create", Class.class).invoke(client.get(null), common);
        get = common.getMethod("doGet", String.class, Map.class);
        execute = get.getReturnType().getMethod("execute");
        body = uniqueField(execute.getReturnType(), false, Object.class);
    }

    private static Field uniqueField(Class<?> owner, boolean shared, Class<?> type) throws NoSuchFieldException {
        Field found = null;
        for (Field field : Reflect.fields(owner)) {
            if (Modifier.isStatic(field.getModifiers()) != shared) continue;
            if (type == null ? !field.getType().isInterface() : field.getType() != type) continue;
            if (found != null) throw new NoSuchFieldException("ambiguous comment client");
            found = field;
        }
        if (found == null) throw new NoSuchFieldException("comment client unavailable");
        found.setAccessible(true);
        return found;
    }

    @Override public JSONObject page(String parent, long cursor) throws Exception {
        if (started) Thread.sleep(400);
        started = true;
        if (post.stop) throw new InterruptedException();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("cursor", Long.toString(cursor));
        query.put("count", "20");
        query.put("channel_id", "0");
        query.put("need_translation", "false");
        if (CommentExport.validId(post.authorId)) query.put("author_id", post.authorId);
        String path;
        if (parent == null) {
            path = "/aweme/v2/comment/list/";
            query.put("aweme_id", post.videoId);
            query.put("aweme_type", Integer.toString(post.videoType));
            query.put("forward_page_type", "1");
        } else {
            path = "/aweme/v1/comment/list/reply/";
            query.put("item_id", post.videoId);
            query.put("comment_id", parent);
        }
        Object call = get.invoke(api, path, query);
        Object result = body.get(execute.invoke(call));
        if (!(result instanceof String)) throw new IOException("missing comment response");
        return new JSONObject((String) result);
    }
}
