package com.melonhu.indexrecord.hook;

import androidx.annotation.NonNull;
import io.github.libxposed.api.XposedModule;

public class IndexRecordModule extends XposedModule {

    private static final String TAG = "IndexRecord: ";

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        String packageName = param.getPackageName();
        String processName = param.getApplicationInfo().processName;
        ClassLoader classLoader = param.getClassLoader();

        PlatformHook hook = null;
        String hookTag = TAG;

        switch (packageName) {
            case ZhihuHook.HOST_APP:
            case ZhihuHook.ZHIHU_PLUS:
            case ZhihuHook.ZHIHU_PLUS_LITE:
                hook = new ZhihuHook();
                hookTag = "ZhihuRecord: ";
                break;
            case DoubanHook.HOST_APP:
                hook = new DoubanHook();
                hookTag = "DoubanRecord: ";
                break;
            case XHook.HOST_APP:
                hook = new XHook();
                hookTag = "XRecord: ";
                break;
            case ThreadsHook.HOST_APP:
                hook = new ThreadsHook();
                hookTag = "ThreadsRecord: ";
                break;
            case RedditHook.HOST_APP:
                hook = new RedditHook();
                hookTag = "RedditRecord: ";
                break;
            case TiebaHook.HOST_APP:
            case TiebaHook.TIEBA_LITE:
                hook = new TiebaHook();
                hookTag = "TiebaRecord: ";
                break;
            case CoolapkHook.HOST_APP:
                hook = new CoolapkHook();
                hookTag = "CoolapkRecord: ";
                break;
            case HupuHook.HOST_APP:
                hook = new HupuHook();
                hookTag = "HupuRecord: ";
                break;
            case XiaoheiheHook.HOST_APP:
                hook = new XiaoheiheHook();
                hookTag = "XiaoheiheRecord: ";
                break;
            case BlueskyHook.HOST_APP:
                hook = new BlueskyHook();
                hookTag = "BlueskyRecord: ";
                break;
            case NgaHook.HOST_APP:
                hook = new NgaHook();
                hookTag = "NgaRecord: ";
                break;
            case BilibiliHook.HOST_APP:
            case BilibiliHook.INTERNATIONAL:
                hook = new BilibiliHook();
                hookTag = "BilibiliRecord: ";
                break;
            case "com.sina.weibo":
            case "com.weico.international":
                hook = new WeiboHook();
                hookTag = "WeiboRecord: ";
                break;
            case NeteaseCloudMusicHook.HOST_APP:
                hook = new NeteaseCloudMusicHook();
                hookTag = "NeteaseRecord: ";
                break;
            case XiaohongshuHook.HOST_APP:
                hook = new XiaohongshuHook();
                hookTag = "XiaohongshuRecord: ";
                break;
            case Stage1stHook.HOST_APP:
                hook = new Stage1stHook();
                hookTag = "Stage1stRecord: ";
                break;
            default:
                detach();
                return;
        }

        HookContext context = new HookContext(
            this,
            packageName,
            processName,
            hookTag
        );
        context.log("Loaded in " + packageName + " (" + processName + ")");
        hook.init(context, classLoader);
        new MediaRelayHook().init(context, classLoader);
    }
}
