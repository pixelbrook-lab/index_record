package com.melonhu.indexrecord.hook;

import android.app.Application;
import android.os.Build;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Stage1st (S1 Next Goose) hook.
 * Observes Jackson-kept response models (Posts & AppPostsWrapper) so captures remain
 * resilient against OkHttp R8 obfuscation, custom mirror hosts, and Cloudflare challenges.
 */
public final class Stage1stHook implements PlatformHook {

    public static final String HOST_APP = "me.ykrank.s1next";
    private static final String CAPTURE_BASE =
        "https://bbs.saraba1st.com/2b/api/mobile/index.php?module=viewthread";
    private static final int RECENT_LIMIT = 24;

    private final Set<Method> installed = Collections.synchronizedSet(new HashSet<>());
    private final ArrayDeque<WeakReference<Object>> recent = new ArrayDeque<>();

    @Override
    public void init(HookContext context, ClassLoader classLoader) {
        if (Build.VERSION.SDK_INT >= 28 && !HOST_APP.equals(Application.getProcessName())) {
            return;
        }
        context.onApplicationAttach(attachedContext -> {
            setupHooks(context, attachedContext.getClassLoader());
            Application host = context.getAttachedApplication();
            if (host != null) host.registerActivityLifecycleCallbacks(new Stage1stVisits(context));
        });
        setupHooks(context, classLoader);
    }

    private synchronized void setupHooks(HookContext context, ClassLoader loader) {
        if (loader == null) return;
        hookDiscuzPosts(context, loader);
        hookAppPosts(context, loader);
    }

    private void hookDiscuzPosts(HookContext context, ClassLoader loader) {
        Class<?> postsClass = ReflectionHelper.findClassIfExists(
            "me.ykrank.s1next.data.api.model.collection.Posts",
            loader
        );
        Class<?> threadClass = ReflectionHelper.findClassIfExists(
            "me.ykrank.s1next.data.api.model.Thread",
            loader
        );
        if (postsClass == null || threadClass == null) return;
        Method setter = ReflectionHelper.findMethodExactIfExists(
            postsClass,
            "setPostListInfo",
            threadClass
        );
        if (setter == null || !installed.add(setter)) return;

        try {
            context.getXposed().hook(setter).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object postsObj = chain.getThisObject();
                    Object threadObj = chain.getArg(0);
                    if (postsObj != null && threadObj != null && remember(postsObj)) {
                        captureDiscuzPosts(context, postsObj, threadObj);
                    }
                } catch (Throwable t) {
                    context.log("Posts capture error: " + t.getMessage());
                }
                return result;
            });
            context.log("Hooked S1 Posts.setPostListInfo");
        } catch (Throwable t) {
            installed.remove(setter);
            context.log("Failed to hook S1 Posts.setPostListInfo: " + t.getMessage());
        }
    }

    private void hookAppPosts(HookContext context, ClassLoader loader) {
        Class<?> wrapperClass = ReflectionHelper.findClassIfExists(
            "me.ykrank.s1next.data.api.app.model.AppPostsWrapper",
            loader
        );
        Class<?> appThreadClass = ReflectionHelper.findClassIfExists(
            "me.ykrank.s1next.data.api.app.model.AppThread",
            loader
        );
        if (wrapperClass == null || appThreadClass == null) return;
        Method setter = ReflectionHelper.findMethodExactIfExists(
            wrapperClass,
            "setThread",
            appThreadClass
        );
        if (setter == null || !installed.add(setter)) return;

        try {
            context.getXposed().hook(setter).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object wrapperObj = chain.getThisObject();
                    Object threadObj = chain.getArg(0);
                    if (wrapperObj != null && threadObj != null && remember(wrapperObj)) {
                        captureAppPosts(context, wrapperObj, threadObj);
                    }
                } catch (Throwable t) {
                    context.log("AppPostsWrapper capture error: " + t.getMessage());
                }
                return result;
            });
            context.log("Hooked S1 AppPostsWrapper.setThread");
        } catch (Throwable t) {
            installed.remove(setter);
            context.log("Failed to hook S1 AppPostsWrapper.setThread: " + t.getMessage());
        }
    }

    private void captureDiscuzPosts(HookContext context, Object postsObj, Object threadObj) throws Exception {
        String tid = strVal(callQuiet(threadObj, "getId"));
        if (tid.isEmpty()) return;

        Object rawList = callQuiet(postsObj, "getPostList");
        if (!(rawList instanceof List<?>) || ((List<?>) rawList).isEmpty()) return;

        JSONObject threadJson = new JSONObject();
        threadJson.put("tid", tid);
        threadJson.put("subject", strVal(callQuiet(threadObj, "getTitle")));
        threadJson.put("author", strVal(callQuiet(threadObj, "getAuthor")));
        threadJson.put("authorid", intVal(callQuiet(threadObj, "getAuthorId")));
        threadJson.put("replies", strVal(callQuiet(threadObj, "getReplies")));
        threadJson.put("fid", strVal(callQuiet(threadObj, "getFid")));
        threadJson.put("type_name", strVal(callQuiet(threadObj, "getTypeName")));

        JSONArray postArray = new JSONArray();
        int firstFloor = 0;
        for (Object item : (List<?>) rawList) {
            if (item == null) continue;
            JSONObject p = new JSONObject();
            p.put("pid", intVal(callQuiet(item, "getId")));
            p.put("author", strVal(callQuiet(item, "getAuthorName")));
            p.put("authorid", strVal(callQuiet(item, "getAuthorId")));
            p.put("message", strVal(callQuiet(item, "getReply")));
            p.put("first", boolVal(callQuiet(item, "isFirst")) ? "1" : "0");
            String number = strVal(callQuiet(item, "getNumber"));
            p.put("number", number);
            if (firstFloor == 0) {
                firstFloor = parsePositiveInt(number);
            }
            p.put("dbdateline", longVal(callQuiet(item, "getDateTime")));
            p.put("is_op", boolVal(callQuiet(item, "isOpPost")));
            p.put("banned", boolVal(callQuiet(item, "getBanned")) || boolVal(callQuiet(item, "isBanned")));
            postArray.put(p);
        }
        if (postArray.length() == 0) return;

        JSONObject root = new JSONObject();
        root.put("source", "discuz_model");
        root.put("thread", threadJson);
        root.put("postlist", postArray);

        int page = firstFloor > 0 ? ((firstFloor - 1) / 40) + 1 : 1;
        String url = CAPTURE_BASE + "&tid=" + tid + "&page=" + page;
        enqueuePayload(context, url, root.toString(), tid, postArray.length());
    }

    private void captureAppPosts(HookContext context, Object wrapperObj, Object threadObj) throws Exception {
        int tidInt = intVal(callQuiet(threadObj, "getTid"));
        if (tidInt <= 0) return;
        String tid = String.valueOf(tidInt);

        Object dataObj = callQuiet(wrapperObj, "getData");
        Object rawList = dataObj != null ? callQuiet(dataObj, "getList") : null;
        if (!(rawList instanceof List<?>) || ((List<?>) rawList).isEmpty()) return;

        JSONObject threadJson = new JSONObject();
        threadJson.put("tid", tid);
        threadJson.put("subject", strVal(callQuiet(threadObj, "getSubject")));
        threadJson.put("author", strVal(callQuiet(threadObj, "getAuthor")));
        threadJson.put("authorid", intVal(callQuiet(threadObj, "getAuthorid")));
        threadJson.put("replies", String.valueOf(intVal(callQuiet(threadObj, "getReplies"))));
        threadJson.put("views", intVal(callQuiet(threadObj, "getViews")));
        threadJson.put("fid", String.valueOf(intVal(callQuiet(threadObj, "getFid"))));
        threadJson.put("forum_name", strVal(callQuiet(threadObj, "getFName")));
        threadJson.put("type_name", strVal(callQuiet(threadObj, "getType")));

        JSONArray postArray = new JSONArray();
        int firstPos = 0;
        for (Object item : (List<?>) rawList) {
            if (item == null) continue;
            int position = intVal(callQuiet(item, "getPosition"));
            if (firstPos == 0 && position > 0) firstPos = position;
            JSONObject p = new JSONObject();
            p.put("pid", intVal(callQuiet(item, "getPid")));
            p.put("author", strVal(callQuiet(item, "getAuthor")));
            p.put("authorid", String.valueOf(intVal(callQuiet(item, "getAuthorId"))));
            p.put("message", strVal(callQuiet(item, "getMessage")));
            p.put("first", position == 1 ? "1" : "0");
            p.put("number", position > 0 ? String.valueOf(position) : "");
            p.put("dbdateline", longVal(callQuiet(item, "getDateline")));
            p.put("avatarurl", strVal(callQuiet(item, "getAvatarUrl")));
            postArray.put(p);
        }
        if (postArray.length() == 0) return;

        JSONObject root = new JSONObject();
        root.put("source", "app_model");
        root.put("thread", threadJson);
        root.put("postlist", postArray);

        int page = firstPos > 0 ? ((firstPos - 1) / 40) + 1 : 1;
        String url = CAPTURE_BASE + "&tid=" + tid + "&page=" + page;
        enqueuePayload(context, url, root.toString(), tid, postArray.length());
    }

    private void enqueuePayload(
        HookContext context,
        String url,
        String json,
        String tid,
        int postCount
    ) {
        HookCaptureClient client = context.getCaptureClient();
        if (client != null) client.countHit();
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        long timestamp = System.currentTimeMillis();
        context.getExecutor().submit(() -> {
            try {
                context.log("[Capture OK] tid=" + tid + " posts=" + postCount + " bytes=" + bytes.length);
                HookCaptureClient asyncClient = context.getCaptureClient();
                if (asyncClient != null) {
                    asyncClient.enqueue(url, bytes, "application/json; charset=utf-8", HOST_APP, timestamp);
                    asyncClient.sync();
                }
            } catch (Throwable t) {
                context.log("Capture enqueue failed: " + t.getMessage());
            }
        });
    }

    private synchronized boolean remember(Object obj) {
        Iterator<WeakReference<Object>> it = recent.iterator();
        while (it.hasNext()) {
            Object existing = it.next().get();
            if (existing == null) {
                it.remove();
            } else if (existing == obj) {
                return false;
            }
        }
        recent.addLast(new WeakReference<>(obj));
        while (recent.size() > RECENT_LIMIT) {
            recent.removeFirst();
        }
        return true;
    }

    public static boolean isTargetUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) return false;
        String lowerHost = host.toLowerCase(Locale.ROOT);
        boolean validHost =
            lowerHost.equals("bbs.saraba1st.com") ||
            lowerHost.equals("www.saraba1st.com") ||
            lowerHost.equals("app.saraba1st.com") ||
            lowerHost.equals("stage1st.com") ||
            lowerHost.equals("www.stage1st.com") ||
            lowerHost.endsWith(".saraba1st.com") ||
            lowerHost.endsWith(".stage1st.com");
        if (!validHost) return false;

        String path = uri.getPath();
        String query = uri.getRawQuery();
        if (path == null) return false;
        if (path.endsWith("/api/mobile/index.php") && query != null && query.contains("module=viewthread")) {
            return true;
        }
        return path.endsWith("/api/app/thread/page");
    }

    private static Object callQuiet(Object target, String methodName) {
        if (target == null) return null;
        try {
            return ReflectionHelper.callMethod(target, methodName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String strVal(Object obj) {
        return obj != null ? obj.toString() : "";
    }

    private static int intVal(Object obj) {
        if (obj instanceof Number) return ((Number) obj).intValue();
        if (obj instanceof String) {
            try { return Integer.parseInt(((String) obj).trim()); } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private static long longVal(Object obj) {
        if (obj instanceof Number) return ((Number) obj).longValue();
        if (obj instanceof String) {
            try { return Long.parseLong(((String) obj).trim()); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    private static boolean boolVal(Object obj) {
        return obj instanceof Boolean && (Boolean) obj;
    }

    private static int parsePositiveInt(String text) {
        if (text == null || text.isEmpty()) return 0;
        try {
            int value = Integer.parseInt(text.trim());
            return Math.max(value, 0);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
