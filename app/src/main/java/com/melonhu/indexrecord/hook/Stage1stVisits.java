package com.melonhu.indexrecord.hook;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.WeakHashMap;
import org.json.JSONObject;

/** S1-Next's two actual reader activities. The gateway, network callbacks, page changes,
 * returning from a child activity and configuration recreation are not new visits. */
public final class Stage1stVisits implements Application.ActivityLifecycleCallbacks {
    public static final String EVENT = "indexrecord://visit/stage1st";
    private static final String POST_LIST = "me.ykrank.s1next.view.page.post.postlist.PostListActivity";
    private static final String APP_LIST = "me.ykrank.s1next.view.page.app.AppPostListActivity";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final WeakHashMap<Activity, String> pending = new WeakHashMap<>();
    private final HookContext context;

    Stage1stVisits(HookContext context) { this.context = context; }

    static boolean reader(String name) {
        return POST_LIST.equals(name) || APP_LIST.equals(name);
    }

    /** See ykrank/S1-Next, view/page/post/postlist/PostListActivity.kt and
     * view/page/app/AppPostListActivity.kt. The thread id must be explicit. */
    @SuppressWarnings("deprecation")
    static String target(String name, Bundle extras) throws Exception {
        if (extras == null || !reader(name)) return null;
        Object value;
        if (APP_LIST.equals(name)) {
            value = extras.get("thread_id");
        } else {
            Object thread = extras.get("thread");
            Object arg = thread != null ? thread : extras.get("thread_link");
            if (arg == null) return null;
            value = ReflectionHelper.callMethod(arg, thread != null ? "getId" : "getThreadId");
        }
        return validId(value) ? value.toString() : null;
    }

    public static boolean validId(Object value) {
        return (value instanceof String || value instanceof Integer || value instanceof Long) &&
            value.toString().matches("[1-9][0-9]{0,17}");
    }

    @Override public void onActivityCreated(Activity activity, Bundle restored) {
        try {
            String name = activity.getClass().getName();
            if (restored != null || !reader(name)) return;
            String tid = target(name, activity.getIntent().getExtras());
            if (tid != null) pending.put(activity, tid);
        } catch (Throwable ignored) {
            // An unrecognized host revision is not evidence of a view.
        }
    }

    @Override public void onActivityResumed(Activity activity) {
        String tid = pending.get(activity);
        if (tid == null) return;
        ui.postAtTime(() -> {
            try {
                if (!tid.equals(pending.get(activity)) || activity.isFinishing() ||
                    activity.isDestroyed() || !activity.hasWindowFocus()) return;
                pending.remove(activity);
                long at = System.currentTimeMillis();
                context.getExecutor().submit(() -> record(tid, at));
            } catch (Throwable ignored) {
                // Scope changes, disappearing windows or a stopped executor must not affect the host.
            }
        }, activity, android.os.SystemClock.uptimeMillis() + 1000);
    }

    private void record(String tid, long at) {
        HookCaptureClient client = context.getCaptureClient();
        if (client == null) return;
        try {
            byte[] bytes = new JSONObject().put("tid", tid)
                .put("eventId", UUID.randomUUID().toString()).toString().getBytes(StandardCharsets.UTF_8);
            client.enqueue(EVENT, bytes, "application/json", Stage1stHook.HOST_APP, at);
            client.sync();
        } catch (Exception ignored) {
            // A failed transfer stays in the normal durable capture queue.
        }
    }

    @Override public void onActivityPaused(Activity activity) { ui.removeCallbacksAndMessages(activity); }
    @Override public void onActivityDestroyed(Activity activity) {
        ui.removeCallbacksAndMessages(activity);
        pending.remove(activity);
    }
    @Override public void onActivityStarted(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
}
