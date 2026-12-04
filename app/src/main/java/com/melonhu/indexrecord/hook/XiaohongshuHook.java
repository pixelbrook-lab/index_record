package com.melonhu.indexrecord.hook;

import android.app.Application;
import android.os.Build;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.brotli.dec.BrotliInputStream;

public class XiaohongshuHook implements PlatformHook {

    public static final String HOST_APP = "com.xingin.xhs";
    private static final long MAX_PEEK_BYTES = 5 * 1024 * 1024L;

    private final Set<ClassLoader> hookedLoaders = Collections.synchronizedSet(new HashSet<>());
    private final OkHttpHookHelper okHttpHelper = new OkHttpHookHelper();

    @Override
    public void init(HookContext context, ClassLoader classLoader) {
        if (Build.VERSION.SDK_INT >= 28 && !HOST_APP.equals(Application.getProcessName())) {
            return;
        }
        context.onApplicationAttach(attachedContext ->
            setupHooks(context, attachedContext.getClassLoader())
        );
        setupHooks(context, classLoader);
    }

    private void setupHooks(HookContext context, ClassLoader classLoader) {
        if (classLoader == null || !hookedLoaders.add(classLoader)) {
            return;
        }
        // Xiaohongshu routes API traffic through cronet_transport_for_okhttp (bypassing okhttp3.RealCall),
        // but all Retrofit calls converge exactly once at retrofit2.OkHttpCall.parseResponse(okhttp3.Response).
        boolean hooked = hookRetrofitOkHttpCall(context, classLoader);
        if (!hooked) {
            hooked = hookRealCall(
                context,
                classLoader,
                "okhttp3.internal.connection.RealCall",
                "getResponseWithInterceptorChain$okhttp"
            );
        }
        if (!hooked) {
            hooked = hookRealCall(
                context,
                classLoader,
                "okhttp3.RealCall",
                "getResponseWithInterceptorChain"
            );
        }
        if (!hooked) {
            hooked = okHttpHelper.setupOkHttpHook(
                context,
                classLoader,
                "XiaohongshuRecordInterceptor",
                XiaohongshuHook::isTargetUrl,
                MAX_PEEK_BYTES,
                (url, contentType, bytes, response) -> enqueueAsync(context, url, contentType, null, bytes)
            );
        }
        if (!hooked) {
            hookedLoaders.remove(classLoader);
            context.log("No OkHttp/Retrofit hook target found in classLoader: " + classLoader);
        }
    }

    private boolean hookRetrofitOkHttpCall(HookContext context, ClassLoader classLoader) {
        Class<?> okHttpCallClass = ReflectionHelper.findClassIfExists("retrofit2.OkHttpCall", classLoader);
        Class<?> responseClass = ReflectionHelper.findClassIfExists("okhttp3.Response", classLoader);
        if (okHttpCallClass == null || responseClass == null) {
            return false;
        }
        Method parseResponse = ReflectionHelper.findMethodExactIfExists(
            okHttpCallClass,
            "parseResponse",
            responseClass
        );
        if (parseResponse == null) {
            return false;
        }
        try {
            context.getXposed().hook(parseResponse).intercept(chain -> {
                Object response = chain.getArg(0);
                if (response != null) {
                    try {
                        Object request = ReflectionHelper.callMethod(response, "request");
                        Object urlObj = request != null ? ReflectionHelper.callMethod(request, "url") : null;
                        String url = urlObj != null ? urlObj.toString() : "";
                        if (isTargetUrl(url)) {
                            captureResponse(context, response, url);
                        }
                    } catch (Throwable t) {
                        context.log("OkHttpCall.parseResponse capture error: " + t.getMessage());
                    }
                }
                return chain.proceed();
            });
            context.log("Hooked retrofit2.OkHttpCall.parseResponse");
            return true;
        } catch (Throwable t) {
            context.log("Failed to hook retrofit2.OkHttpCall.parseResponse: " + t.getMessage());
            return false;
        }
    }

    private boolean hookRealCall(
        HookContext context,
        ClassLoader classLoader,
        String className,
        String methodName
    ) {
        Class<?> realCallClass = ReflectionHelper.findClassIfExists(className, classLoader);
        if (realCallClass == null) return false;
        Method targetMethod = ReflectionHelper.findMethodExactIfExists(realCallClass, methodName);
        if (targetMethod == null) return false;

        try {
            context.getXposed().hook(targetMethod).intercept(chain -> {
                Object response = chain.proceed();
                if (response != null) {
                    try {
                        Object request = ReflectionHelper.callMethod(response, "request");
                        Object urlObj = request != null ? ReflectionHelper.callMethod(request, "url") : null;
                        String url = urlObj != null ? urlObj.toString() : "";
                        if (isTargetUrl(url)) {
                            captureResponse(context, response, url);
                        }
                    } catch (Throwable t) {
                        context.log("RealCall error: " + t.getMessage());
                    }
                }
                return response;
            });
            context.log("Hooked " + className + "." + methodName);
            return true;
        } catch (Throwable t) {
            context.log("Failed to hook " + className + "." + methodName + ": " + t.getMessage());
            return false;
        }
    }

    private void captureResponse(HookContext context, Object response, String url) throws Exception {
        HookCaptureClient client = context.getCaptureClient();
        if (client != null) client.countHit();
        Object codeObj = ReflectionHelper.callMethod(response, "code");
        if (codeObj instanceof Integer) {
            int code = (Integer) codeObj;
            if (code < 200 || code >= 300) {
                return;
            }
        }
        String contentType = (String) ReflectionHelper.callMethod(response, "header", "Content-Type");
        if (!isJsonOrText(contentType)) {
            if (client != null) client.countRejectedContentType();
            return;
        }
        String contentEncoding = (String) ReflectionHelper.callMethod(response, "header", "Content-Encoding");
        Object peekedBody = ReflectionHelper.callMethod(response, "peekBody", MAX_PEEK_BYTES);
        byte[] bytes = peekedBody != null
            ? (byte[]) ReflectionHelper.callMethod(peekedBody, "bytes")
            : null;
        if (bytes == null || bytes.length == 0) {
            if (client != null) client.countRejectedEmptyBody();
            return;
        }
        enqueueAsync(context, url, contentType, contentEncoding, bytes);
    }

    private void enqueueAsync(
        HookContext context,
        String url,
        String contentType,
        String contentEncoding,
        byte[] bytes
    ) {
        long timestamp = System.currentTimeMillis();
        context.getExecutor().submit(() -> {
            try {
                byte[] payload = decompressIfNeeded(bytes, contentEncoding);
                context.log("[Capture OK] bytes=" + payload.length + " path=" + extractPath(url));
                HookCaptureClient asyncClient = context.getCaptureClient();
                if (asyncClient != null) {
                    asyncClient.enqueue(url, payload, contentType, HOST_APP, timestamp);
                    asyncClient.sync();
                }
            } catch (Throwable t) {
                context.log("Capture enqueue failed: " + t.getMessage());
            }
        });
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
        if (host == null || (
            !"edith.xiaohongshu.com".equalsIgnoreCase(host) &&
            !"rec.xiaohongshu.com".equalsIgnoreCase(host)
        )) {
            return false;
        }
        String path = uri.getPath();
        if (path == null) return false;
        switch (path) {
            case "/api/sns/v1/note/imagefeed":
            case "/api/sns/v1/note/feed":
            case "/api/sns/v2/note/feed":
            case "/api/sns/v3/note/videofeed":
            case "/api/sns/v4/note/videofeed":
            case "/api/sns/v5/note/comment/list":
            case "/api/sns/v4/note/comment":
            case "/api/sns/v3/note/comment/sub_comments":
            case "/api/sns/v5/note/comment/sub/list":
                return true;
            default:
                return false;
        }
    }

    private static String extractPath(String url) {
        try {
            String p = URI.create(url).getPath();
            return p != null ? p : "";
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static boolean isJsonOrText(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("json") || lower.contains("text");
    }

    private static byte[] decompressIfNeeded(byte[] raw, String contentEncoding) {
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = gis.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            } catch (Throwable ignored) {
                return raw;
            }
        }
        if (contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("br")
            && (raw.length == 0 || (raw[0] != '{' && raw[0] != '['))) {
            try (BrotliInputStream bis = new BrotliInputStream(new ByteArrayInputStream(raw));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = bis.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            } catch (Throwable ignored) {
                return raw;
            }
        }
        return raw;
    }
}
