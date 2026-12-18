package com.melonhu.indexrecord.hook;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Universal opportunistic image relay hook shared across all scoped host apps.
 * When the user enables "Mobile-side image relay to NAS" in Index Record settings:
 * 1. Channel A: Unobfuscated OkHttp3 (OkHttpClient$Builder.build -> proxy Interceptor)
 *               + Channel A2: RealCall.getResponseWithInterceptorChain fallback for pre-built singletons
 * 2. Channel B: Standard HttpURLConnection (HttpURLConnectionImpl.getInputStream)
 * 3. Channel C: R8-obfuscation-resilient Glide dynamic discovery via GeneratedAppGlideModuleImpl
 *               and direct com.bumptech.glide.Registry fallback
 * 4. Channel D: Fresco pipeline discovery (NetworkFetchProducer / OkHttpNetworkFetcher)
 *
 * Strictly zero extra requests, zero cookie/auth header reads, bounded worker queue,
 * identity-based weak reference tracking, magic-byte & header-dimension verified.
 */
public final class MediaRelayHook {

    private static final String PROVIDER_AUTHORITY = "com.melonhu.indexrecord.provider";
    private static final String PROVIDER_ROOT_STR = "content://" + PROVIDER_AUTHORITY;
    private static final String MEDIA_RELAY_URI_STR = "content://" + PROVIDER_AUTHORITY + "/media_relay";
    private static final String METHOD_GET_CONFIG = "get_media_relay_config";
    private static final String INTERCEPTOR_TAG = "IndexRecordMediaRelayInterceptor";

    static final int MIN_IMAGE_BYTES = 6 * 1024;
    static final int MAX_IMAGE_BYTES = 15 * 1024 * 1024;
    static final int MIN_IMAGE_SIDE_PX = 96;
    static final int MIN_IMAGE_MIN_AXIS_PX = 48;

    private static final long CONFIG_TTL_MS = 60_000L;
    private static final long CONFIG_FAIL_BACKOFF_MS = 120_000L;
    private static final int MAX_RECENT_URLS = 2000;

    private static final Set<String> BLOCKED_NOISE_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "tieba-ares.cdn.bcebos.com",
        "tb.himg.baidu.com",
        "tb1.bdstatic.com",
        "tb2.bdstatic.com",
        "gss0.bdstatic.com",
        "static.hdslb.com",
        "face.t.sinajs.cn",
        "h5.sinaimg.cn"
    )));

    private static final String[] BLOCKED_NOISE_PATH_SEGMENTS = new String[]{
        "/smiley/",
        "/emoticon/",
        "/emoticons/",
        "/emoji/",
        "/avatar/",
        "/avatars/",
        "/sys/portrait/",
        "/badge/",
        "/medal/"
    };

    private final Set<ClassLoader> hookedOkHttpLoaders = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedRealCallClasses = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedUrlConnClasses = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedGlideModules = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedRegistryClasses = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedModelLoaderClasses = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedFetcherClasses = Collections.synchronizedSet(new HashSet<>());
    private final Set<Class<?>> hookedFrescoClasses = Collections.synchronizedSet(new HashSet<>());

    private final IdentityWeakMap<Object, String> fetcherUrlMap = new IdentityWeakMap<>();
    private final IdentityWeakMap<Object, Boolean> handledOkHttpResponses = new IdentityWeakMap<>();

    private final Map<String, Boolean> recentUrls = Collections.synchronizedMap(
        new LinkedHashMap<String, Boolean>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_RECENT_URLS;
            }
        }
    );
    private final Set<String> inFlightUrls = ConcurrentHashMap.newKeySet();

    private final ExecutorService relayExecutor = new ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(48),
        r -> {
            Thread t = new Thread(r, "IndexRecord-MediaRelay");
            t.setPriority(Thread.MIN_PRIORITY);
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.AbortPolicy()
    );

    private final ExecutorService configExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "IndexRecord-RelayConfig");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean configRefreshInFlight = new AtomicBoolean(false);
    private volatile boolean cachedEnabled = false;
    private volatile long nextConfigRefreshAtMs = 0L;
    private volatile boolean configInitialized = false;

    public void init(HookContext context, ClassLoader classLoader) {
        installAll(context, classLoader);
        context.onApplicationAttach(attachedContext -> {
            installAll(context, attachedContext.getClassLoader());
            triggerAsyncConfigRefresh(context);
        });
    }

    private void installAll(HookContext context, ClassLoader loader) {
        if (loader == null) return;
        installOkHttpRelay(context, loader);
        installOkHttpRealCallFallback(context, loader);
        installHttpUrlConnectionRelay(context, loader);
        installGlideDynamicRelay(context, loader);
        installFrescoRelay(context, loader);
    }

    private boolean isRelayEnabled(HookContext context) {
        Context androidCtx = context.getAndroidContext();
        if (androidCtx == null) return false;
        long now = System.currentTimeMillis();
        if (now < nextConfigRefreshAtMs) {
            return cachedEnabled;
        }
        // Never perform blocking cross-process Binder IPC on the host main thread.
        if (isMainThread() || configInitialized) {
            triggerAsyncConfigRefresh(context);
            return cachedEnabled;
        }
        // Background thread first-time probe: refresh once safely with backoff on failure.
        refreshConfigSafely(androidCtx);
        return cachedEnabled;
    }

    private void triggerAsyncConfigRefresh(HookContext context) {
        Context androidCtx = context.getAndroidContext();
        if (androidCtx == null) return;
        if (!configRefreshInFlight.compareAndSet(false, true)) return;
        try {
            configExecutor.execute(() -> {
                try {
                    refreshConfigSafely(androidCtx);
                } finally {
                    configRefreshInFlight.set(false);
                }
            });
        } catch (Throwable ignored) {
            configRefreshInFlight.set(false);
        }
    }

    private void refreshConfigSafely(Context androidCtx) {
        long now = System.currentTimeMillis();
        try {
            Bundle res = androidCtx.getContentResolver().call(
                Uri.parse(PROVIDER_ROOT_STR),
                METHOD_GET_CONFIG,
                null,
                null
            );
            cachedEnabled = res != null && res.getBoolean("enabled", false);
            configInitialized = true;
            nextConfigRefreshAtMs = now + CONFIG_TTL_MS;
        } catch (Throwable ignored) {
            // Back off longer on Binder failure (e.g. HyperOS background launch restriction)
            cachedEnabled = false;
            configInitialized = true;
            nextConfigRefreshAtMs = now + CONFIG_FAIL_BACKOFF_MS;
        }
    }

    private static boolean isMainThread() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && main.getThread() == Thread.currentThread();
        } catch (Throwable ignored) {
            return false;
        }
    }

    // =========================================================================
    // Channel A: Standard OkHttp3 Interceptor & Channel A2: RealCall Fallback
    // =========================================================================

    private void installOkHttpRelay(HookContext context, ClassLoader loader) {
        if (!hookedOkHttpLoaders.add(loader)) return;
        Class<?> builderClass = ReflectionHelper.findClassIfExists("okhttp3.OkHttpClient$Builder", loader);
        if (builderClass == null) {
            hookedOkHttpLoaders.remove(loader);
            return;
        }
        Method buildMethod = ReflectionHelper.findMethodExactIfExists(builderClass, "build");
        if (buildMethod == null) {
            hookedOkHttpLoaders.remove(loader);
            return;
        }
        try {
            context.getXposed().hook(buildMethod).intercept(chain -> {
                Object builder = chain.getThisObject();
                attachOkHttpInterceptor(context, builder, loader);
                return chain.proceed();
            });
            context.log("[MediaRelay] OkHttp3 relay hook installed");
        } catch (Throwable t) {
            hookedOkHttpLoaders.remove(loader);
        }
    }

    private void installOkHttpRealCallFallback(HookContext context, ClassLoader loader) {
        String[] realCallNames = new String[]{
            "okhttp3.internal.connection.RealCall",
            "okhttp3.RealCall"
        };
        String[] methodNames = new String[]{
            "getResponseWithInterceptorChain$okhttp",
            "getResponseWithInterceptorChain"
        };
        for (String className : realCallNames) {
            Class<?> realCallClass = ReflectionHelper.findClassIfExists(className, loader);
            if (realCallClass == null || !hookedRealCallClasses.add(realCallClass)) continue;
            boolean hookedAny = false;
            for (String mName : methodNames) {
                Method target = ReflectionHelper.findMethodExactIfExists(realCallClass, mName);
                if (target == null) continue;
                try {
                    context.getXposed().hook(target).intercept(chain -> {
                        Object response = chain.proceed();
                        if (response != null && isRelayEnabled(context)) {
                            inspectOkHttpResponse(context, null, response);
                        }
                        return response;
                    });
                    hookedAny = true;
                    context.log("[MediaRelay] OkHttp3 RealCall fallback hooked: " + className + "." + mName);
                    break;
                } catch (Throwable ignored) {}
            }
            if (!hookedAny) {
                hookedRealCallClasses.remove(realCallClass);
            }
        }
    }

    private void attachOkHttpInterceptor(HookContext context, Object builder, ClassLoader loader) {
        try {
            Class<?> interceptorClass = ReflectionHelper.findClassIfExists("okhttp3.Interceptor", loader);
            if (interceptorClass == null) return;

            Object installed = ReflectionHelper.callMethod(builder, "interceptors");
            if (installed instanceof List<?>) {
                for (Object candidate : (List<?>) installed) {
                    if (candidate != null && INTERCEPTOR_TAG.equals(candidate.toString())) {
                        return;
                    }
                }
            }

            Object interceptor = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{interceptorClass},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if ("intercept".equals(name)) {
                            return handleOkHttpIntercept(context, args[0]);
                        }
                        if ("toString".equals(name)) return INTERCEPTOR_TAG;
                        if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        return null;
                    }
                }
            );
            ReflectionHelper.callMethod(builder, "addInterceptor", interceptor);
        } catch (Throwable ignored) {}
    }

    private Object handleOkHttpIntercept(HookContext context, Object chain) throws Throwable {
        Object request = ReflectionHelper.callMethod(chain, "request");
        Object response;
        try {
            response = ReflectionHelper.callMethod(chain, "proceed", request);
        } catch (Throwable t) {
            Throwable unwrapped = unwrapInvocationTarget(t);
            throw unwrapped;
        }

        if (response != null && isRelayEnabled(context)) {
            inspectOkHttpResponse(context, request, response);
        }
        return response;
    }

    private void inspectOkHttpResponse(HookContext context, Object requestHint, Object response) {
        if (handledOkHttpResponses.putIfAbsent(response, Boolean.TRUE) != null) {
            return;
        }
        try {
            int code = (int) ReflectionHelper.callMethod(response, "code");
            if (code != 200) return;
            Object request = requestHint != null ? requestHint : ReflectionHelper.callMethod(response, "request");
            if (request == null) return;
            Object urlObj = ReflectionHelper.callMethod(request, "url");
            String url = urlObj != null ? urlObj.toString() : "";
            String contentType = (String) ReflectionHelper.callMethod(response, "header", "Content-Type");
            if (!isRelayCandidateUrl(url) || !isImageContentType(contentType)) return;
            if (recentUrls.containsKey(url) || inFlightUrls.contains(url)) return;

            Object body = ReflectionHelper.callMethod(response, "body");
            if (body == null) return;
            long cl = (long) ReflectionHelper.callMethod(body, "contentLength");
            if (cl > MAX_IMAGE_BYTES || (cl >= 0 && cl < MIN_IMAGE_BYTES)) return;

            Object peeked = ReflectionHelper.callMethod(response, "peekBody", (long) MAX_IMAGE_BYTES + 1L);
            if (peeked != null) {
                byte[] bytes = (byte[]) ReflectionHelper.callMethod(peeked, "bytes");
                submitImageCandidate(context, url, contentType, bytes);
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // Channel B: Standard HttpURLConnection
    // =========================================================================

    private void installHttpUrlConnectionRelay(HookContext context, ClassLoader loader) {
        String[] candidates = new String[]{
            "com.android.okhttp.internal.huc.HttpURLConnectionImpl",
            "sun.net.www.protocol.http.HttpURLConnection"
        };
        for (String name : candidates) {
            Class<?> clazz = ReflectionHelper.findClassIfExists(name, loader);
            if (clazz == null || !hookedUrlConnClasses.add(clazz)) continue;
            Method getIn = ReflectionHelper.findMethodExactIfExists(clazz, "getInputStream");
            if (getIn == null) {
                hookedUrlConnClasses.remove(clazz);
                continue;
            }
            try {
                context.getXposed().hook(getIn).intercept(chain -> {
                    Object res = chain.proceed();
                    if (!(res instanceof InputStream) || res instanceof RelayTeeInputStream) return res;
                    if (!isRelayEnabled(context)) return res;
                    Object self = chain.getThisObject();
                    if (!(self instanceof HttpURLConnection)) return res;
                    HttpURLConnection conn = (HttpURLConnection) self;
                    URL urlObj = conn.getURL();
                    String url = urlObj != null ? urlObj.toString() : "";
                    if (!isRelayCandidateUrl(url) || recentUrls.containsKey(url) || inFlightUrls.contains(url)) return res;
                    String ct = conn.getContentType();
                    if (!isImageContentType(ct)) return res;
                    long cl = conn.getContentLengthLong();
                    if (cl > MAX_IMAGE_BYTES || (cl >= 0 && cl < MIN_IMAGE_BYTES)) return res;
                    return new RelayTeeInputStream((InputStream) res, MAX_IMAGE_BYTES,
                        bytes -> submitImageCandidate(context, url, ct, bytes));
                });
                context.log("[MediaRelay] HttpURLConnection relay hook installed: " + name);
            } catch (Throwable ignored) {
                hookedUrlConnClasses.remove(clazz);
            }
        }
    }

    // =========================================================================
    // Channel C: R8-Obfuscation-Resilient Glide Dynamic Discovery + Direct Registry Fallback
    // =========================================================================

    private void installGlideDynamicRelay(HookContext context, ClassLoader loader) {
        Class<?> directRegistry = ReflectionHelper.findClassIfExists("com.bumptech.glide.Registry", loader);
        if (directRegistry != null) {
            hookGlideRegistry(context, directRegistry);
        }

        Class<?> genModule = ReflectionHelper.findClassIfExists(
            "com.bumptech.glide.GeneratedAppGlideModuleImpl",
            loader
        );
        if (genModule == null || !hookedGlideModules.add(genModule)) return;
        int hooked = 0;
        for (Method m : genModule.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 3 && Context.class.isAssignableFrom(pts[0]) && m.getReturnType() == void.class) {
                try {
                    m.setAccessible(true);
                    context.getXposed().hook(m).intercept(chain -> {
                        Object registry = chain.getArg(2);
                        if (registry != null) {
                            hookGlideRegistry(context, registry.getClass());
                        }
                        return chain.proceed();
                    });
                    hooked++;
                } catch (Throwable ignored) {}
            }
        }
        if (hooked > 0) {
            context.log("[MediaRelay] Glide dynamic discovery armed on GeneratedAppGlideModuleImpl (" + hooked + ")");
        } else {
            hookedGlideModules.remove(genModule);
        }
    }

    private void hookGlideRegistry(HookContext context, Class<?> registryClass) {
        if (registryClass == null || !hookedRegistryClasses.add(registryClass)) return;
        for (Method m : registryClass.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] pts = m.getParameterTypes();
            // Registry.getModelLoaders(Object model): List<ModelLoader> — unique JDK-type signature
            if (pts.length == 1 && pts[0] == Object.class && List.class.isAssignableFrom(m.getReturnType())) {
                try {
                    m.setAccessible(true);
                    context.getXposed().hook(m).intercept(chain -> {
                        Object result = chain.proceed();
                        if (result instanceof List<?>) {
                            Object model = chain.getArg(0);
                            String url = extractHttpUrl(model);
                            if (url != null) {
                                for (Object loaderObj : (List<?>) result) {
                                    if (loaderObj != null) {
                                        hookGlideModelLoader(context, loaderObj.getClass());
                                    }
                                }
                            }
                        }
                        return result;
                    });
                    context.log("[MediaRelay] Glide Registry hooked: " + registryClass.getName() + "." + m.getName());
                    return;
                } catch (Throwable ignored) {}
            }
        }
        hookedRegistryClasses.remove(registryClass);
    }

    private void hookGlideModelLoader(HookContext context, Class<?> loaderClass) {
        if (loaderClass == null || !hookedModelLoaderClasses.add(loaderClass)) return;
        for (Method m : loaderClass.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] pts = m.getParameterTypes();
            // ModelLoader.buildLoadData(Model, int width, int height, Options) -> LoadData
            if (pts.length == 4 && pts[1] == int.class && pts[2] == int.class && m.getReturnType() != void.class && !m.getReturnType().isPrimitive()) {
                try {
                    m.setAccessible(true);
                    context.getXposed().hook(m).intercept(chain -> {
                        Object loadData = chain.proceed();
                        if (loadData != null) {
                            String url = extractHttpUrl(chain.getArg(0));
                            if (url != null) {
                                Object fetcher = findInputStreamFetcher(loadData);
                                if (fetcher != null) {
                                    hookGlideDataFetcher(context, fetcher.getClass());
                                    rememberFetcherUrl(fetcher, url);
                                }
                            }
                        }
                        return loadData;
                    });
                } catch (Throwable ignored) {}
            }
        }
    }

    private void rememberFetcherUrl(Object fetcher, String url) {
        if (fetcher != null && url != null) {
            fetcherUrlMap.put(fetcher, url);
        }
    }

    private Object findInputStreamFetcher(Object loadData) {
        for (Class<?> c = loadData.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(loadData);
                    if (val == null || val instanceof List<?> || val instanceof String) continue;
                    if (isInputStreamDataFetcher(val)) {
                        return val;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private boolean isInputStreamDataFetcher(Object candidate) {
        Class<?> clazz = candidate.getClass();
        Method getClassMethod = null;
        Method loadDataMethod = null;
        for (Method m : clazz.getMethods()) {
            if (m.getDeclaringClass() == Object.class) continue;
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 0 && m.getReturnType() == Class.class) {
                getClassMethod = m;
            } else if (pts.length == 2 && m.getReturnType() == void.class && pts[1].isInterface()) {
                if (isGlideDataCallbackInterface(pts[1])) {
                    loadDataMethod = m;
                }
            }
        }
        if (getClassMethod == null || loadDataMethod == null) return false;
        try {
            Object dataClass = getClassMethod.invoke(candidate);
            return dataClass == InputStream.class;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isGlideDataCallbackInterface(Class<?> iface) {
        if (!iface.isInterface()) return false;
        boolean hasObjectArg = false;
        boolean hasExceptionArg = false;
        int count = 0;
        for (Method m : iface.getMethods()) {
            count++;
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 1 && m.getReturnType() == void.class) {
                if (pts[0] == Object.class) hasObjectArg = true;
                else if (Throwable.class.isAssignableFrom(pts[0])) hasExceptionArg = true;
            }
        }
        return count == 2 && hasObjectArg && hasExceptionArg;
    }

    private void hookGlideDataFetcher(HookContext context, Class<?> fetcherClass) {
        if (fetcherClass == null || !hookedFetcherClasses.add(fetcherClass)) return;
        for (Method m : fetcherClass.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 2 && m.getReturnType() == void.class && isGlideDataCallbackInterface(pts[1])) {
                final Class<?> callbackIface = pts[1];
                try {
                    m.setAccessible(true);
                    context.getXposed().hook(m).intercept(chain -> {
                        if (!isRelayEnabled(context)) {
                            return chain.proceed();
                        }
                        Object self = chain.getThisObject();
                        String url = self != null ? fetcherUrlMap.get(self) : null;
                        Object origCb = chain.getArg(1);
                        if (url == null || origCb == null || !isRelayCandidateUrl(url) ||
                            recentUrls.containsKey(url) || inFlightUrls.contains(url)) {
                            return chain.proceed();
                        }
                        Object wrappedCb = Proxy.newProxyInstance(
                            callbackIface.getClassLoader(),
                            new Class<?>[]{callbackIface},
                            (proxy, cbMethod, cbArgs) -> {
                                if (cbArgs != null && cbArgs.length == 1 && cbArgs[0] instanceof InputStream && !(cbArgs[0] instanceof RelayTeeInputStream)) {
                                    cbArgs[0] = new RelayTeeInputStream((InputStream) cbArgs[0], MAX_IMAGE_BYTES,
                                        bytes -> submitImageCandidate(context, url, "", bytes));
                                }
                                try {
                                    return cbMethod.invoke(origCb, cbArgs);
                                } catch (InvocationTargetException ite) {
                                    throw unwrapInvocationTarget(ite);
                                }
                            }
                        );
                        Object[] newArgs = new Object[]{chain.getArg(0), wrappedCb};
                        return chain.proceed(newArgs);
                    });
                    context.log("[MediaRelay] Glide DataFetcher hooked: " + fetcherClass.getName());
                } catch (Throwable ignored) {}
            }
        }
    }

    // =========================================================================
    // Channel D: Fresco ImagePipeline / NetworkFetchProducer Discovery
    // =========================================================================

    private void installFrescoRelay(HookContext context, ClassLoader loader) {
        Class<?> producerClass = ReflectionHelper.findClassIfExists(
            "com.facebook.imagepipeline.producers.NetworkFetchProducer",
            loader
        );
        if (producerClass != null && hookedFrescoClasses.add(producerClass)) {
            int hooked = 0;
            for (Method m : producerClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
                Class<?>[] pts = m.getParameterTypes();
                // NetworkFetchProducer.onResponse(FetchState, InputStream, int)
                if (pts.length == 3 && InputStream.class.isAssignableFrom(pts[1]) && pts[2] == int.class) {
                    try {
                        m.setAccessible(true);
                        context.getXposed().hook(m).intercept(chain -> {
                            Object streamArg = chain.getArg(1);
                            if (!(streamArg instanceof InputStream) || streamArg instanceof RelayTeeInputStream) {
                                return chain.proceed();
                            }
                            if (!isRelayEnabled(context)) {
                                return chain.proceed();
                            }
                            int contentLen = chain.getArg(2) instanceof Integer ? (Integer) chain.getArg(2) : -1;
                            if (contentLen > MAX_IMAGE_BYTES || (contentLen > 0 && contentLen < MIN_IMAGE_BYTES)) {
                                return chain.proceed();
                            }
                            String url = extractFrescoFetchStateUrl(chain.getArg(0));
                            if (url == null || !isRelayCandidateUrl(url) ||
                                recentUrls.containsKey(url) || inFlightUrls.contains(url)) {
                                return chain.proceed();
                            }
                            InputStream tee = new RelayTeeInputStream((InputStream) streamArg, MAX_IMAGE_BYTES,
                                bytes -> submitImageCandidate(context, url, "", bytes));
                            Object[] newArgs = new Object[]{chain.getArg(0), tee, chain.getArg(2)};
                            return chain.proceed(newArgs);
                        });
                        hooked++;
                    } catch (Throwable ignored) {}
                }
            }
            if (hooked > 0) {
                context.log("[MediaRelay] Fresco NetworkFetchProducer hooked (" + hooked + ")");
            } else {
                hookedFrescoClasses.remove(producerClass);
            }
        }
    }

    private static String extractFrescoFetchStateUrl(Object fetchState) {
        if (fetchState == null) return null;
        try {
            Object uriObj = ReflectionHelper.callMethod(fetchState, "getUri");
            if (uriObj != null) {
                String u = uriObj.toString().trim();
                if (isRelayCandidateUrl(u)) return u;
            }
        } catch (Throwable ignored) {}

        // Fallback: scan FetchState fields for Uri / ImageRequest / ProducerContext carrying an HTTP URL
        for (Class<?> c = fetchState.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(fetchState);
                    if (val == null) continue;
                    if (val instanceof Uri) {
                        String u = val.toString().trim();
                        if (isRelayCandidateUrl(u)) return u;
                    }
                    // ProducerContext.getImageRequest().getSourceUri()
                    try {
                        Object req = ReflectionHelper.callMethod(val, "getImageRequest");
                        if (req != null) {
                            Object srcUri = ReflectionHelper.callMethod(req, "getSourceUri");
                            if (srcUri != null) {
                                String u = srcUri.toString().trim();
                                if (isRelayCandidateUrl(u)) return u;
                            }
                        }
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    // =========================================================================
    // Shared Validation, Magic-Byte & Dimension Check, Tee Stream & Provider Handoff
    // =========================================================================

    private void submitImageCandidate(HookContext context, String url, String contentType, byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length < MIN_IMAGE_BYTES || rawBytes.length > MAX_IMAGE_BYTES) return;
        if (!isRelayCandidateUrl(url)) return;
        String detectedMime = detectImageMime(rawBytes);
        if (detectedMime == null) return;
        if (!passesDimensionFilter(rawBytes, detectedMime)) return;
        String finalMime = (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("image/"))
            ? contentType.split(";", 2)[0].trim()
            : detectedMime;

        final String hostApp = context.getPackageName();
        // Ownership of `rawBytes` transfers directly to the worker (no redundant rawBytes.clone()).
        submitWithBoundedQueue(
            relayExecutor,
            recentUrls,
            inFlightUrls,
            url,
            () -> deliverToProvider(context, url, hostApp, finalMime, rawBytes)
        );
    }

    public interface DeliveryTask {
        boolean run();
    }

    public static boolean submitWithBoundedQueue(
        ExecutorService executor,
        Map<String, Boolean> recentUrlMap,
        Set<String> inFlightUrlSet,
        String url,
        DeliveryTask deliveryTask
    ) {
        if (recentUrlMap.containsKey(url)) return false;
        if (!inFlightUrlSet.add(url)) return false;
        try {
            executor.execute(() -> {
                try {
                    boolean delivered = deliveryTask.run();
                    if (delivered) {
                        recentUrlMap.put(url, Boolean.TRUE);
                    }
                } finally {
                    inFlightUrlSet.remove(url);
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            inFlightUrlSet.remove(url);
            return false;
        } catch (Throwable ignored) {
            inFlightUrlSet.remove(url);
            return false;
        }
    }

    private boolean deliverToProvider(HookContext context, String url, String hostApp, String contentType, byte[] bytes) {
        Context androidCtx = context.getAndroidContext();
        if (androidCtx == null) return false;
        String token = "m_" + UUID.randomUUID().toString().replace("-", "");
        try {
            Uri payloadUri = Uri.parse("content://" + PROVIDER_AUTHORITY + "/media_payload/" + token);
            ParcelFileDescriptor pfd = androidCtx.getContentResolver().openFileDescriptor(payloadUri, "w");
            if (pfd == null) return false;
            try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pfd)) {
                out.write(bytes);
                out.flush();
            }
            ContentValues values = new ContentValues();
            values.put("url", url);
            values.put("hostApp", hostApp);
            values.put("contentType", contentType);
            values.put("payloadToken", token);
            values.put("timestamp", System.currentTimeMillis());
            Uri inserted = androidCtx.getContentResolver().insert(Uri.parse(MEDIA_RELAY_URI_STR), values);
            if (inserted == null) {
                // Provider rejected (e.g. feature toggled off in main app); refresh cached config soon.
                nextConfigRefreshAtMs = 0L;
                return false;
            }
            return true;
        } catch (Throwable ignored) {
            // Never affect host app stability
            return false;
        }
    }

    private static Throwable unwrapInvocationTarget(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur instanceof InvocationTargetException && depth < 8) {
            Throwable target = ((InvocationTargetException) cur).getTargetException();
            if (target == null || target == cur) break;
            cur = target;
            depth++;
        }
        return cur;
    }

    private static String extractHttpUrl(Object model) {
        if (model == null) return null;
        if (model instanceof String) {
            String s = ((String) model).trim();
            return isRelayCandidateUrl(s) ? s : null;
        }
        String s = model.toString();
        if (s != null) {
            s = s.trim();
            if (isRelayCandidateUrl(s)) return s;
        }
        // Fallback for obfuscated/custom GlideUrl wrappers whose toString() isn't the raw URL
        for (Class<?> c = model.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(model);
                    if (v instanceof String) {
                        String cand = ((String) v).trim();
                        if (isRelayCandidateUrl(cand)) return cand;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    public static boolean isRelayCandidateUrl(String url) {
        if (url == null || url.length() < 12 || url.length() > 4096) return false;
        if (!url.regionMatches(true, 0, "https://", 0, 8) && !url.regionMatches(true, 0, "http://", 0, 7)) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String h = host.toLowerCase(Locale.ROOT);
            if ("localhost".equals(h) || h.endsWith(".local") || h.endsWith(".lan") ||
                h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") ||
                h.startsWith("169.254.") || "::1".equals(h) || "[::1]".equals(h)) {
                return false;
            }
            if (h.startsWith("172.")) {
                String[] parts = h.split("\\.");
                if (parts.length == 4) {
                    int second = Integer.parseInt(parts[1]);
                    if (second >= 16 && second <= 31) return false;
                }
            }
            if (BLOCKED_NOISE_HOSTS.contains(h)) {
                return false;
            }
            String path = uri.getPath();
            if (path != null) {
                String lp = path.toLowerCase(Locale.ROOT);
                if (lp.endsWith(".svg") || lp.endsWith(".ico") || lp.endsWith(".js") ||
                    lp.endsWith(".css") || lp.endsWith(".html") || lp.endsWith(".json")) {
                    return false;
                }
                for (String blockedSeg : BLOCKED_NOISE_PATH_SEGMENTS) {
                    if (lp.contains(blockedSeg)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isImageContentType(String contentType) {
        if (contentType == null) return false;
        String ct = contentType.toLowerCase(Locale.ROOT).trim();
        if (!ct.startsWith("image/")) return false;
        return !ct.contains("svg") && !ct.contains("icon");
    }

    public static String detectImageMime(byte[] data) {
        if (data == null || data.length < 12) return null;
        int b0 = data[0] & 0xFF;
        int b1 = data[1] & 0xFF;
        int b2 = data[2] & 0xFF;
        int b3 = data[3] & 0xFF;
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return "image/jpeg";
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return "image/png";
        // GIF: GIF87a / GIF89a
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return "image/gif";
        // WebP: RIFF....WEBP
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "image/webp";
        }
        // HEIF / HEIC / AVIF: ....ftyp(avif|heic|heix|mif1|msf1)
        if (data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
            String brand = new String(data, 8, 4, StandardCharsets.US_ASCII);
            if ("avif".equals(brand) || "avis".equals(brand)) return "image/avif";
            if ("heic".equals(brand) || "heix".equals(brand) || "mif1".equals(brand) || "msf1".equals(brand)) {
                return "image/heif";
            }
        }
        return null;
    }

    /**
     * Parses image header dimensions (PNG / GIF / JPEG / WebP) in O(1) without full bitmap decoding
     * and filters out tiny UI icons/badges/avatars while never rejecting unrecognized headers (e.g. HEIF/AVIF).
     */
    public static boolean passesDimensionFilter(byte[] data, String mime) {
        int[] dims = extractImageDimensions(data, mime);
        if (dims == null) return true;
        int w = dims[0];
        int h = dims[1];
        if (w <= 0 || h <= 0) return true;
        if (w < MIN_IMAGE_MIN_AXIS_PX || h < MIN_IMAGE_MIN_AXIS_PX) return false;
        return w >= MIN_IMAGE_SIDE_PX || h >= MIN_IMAGE_SIDE_PX;
    }

    static int[] extractImageDimensions(byte[] data, String mime) {
        if (data == null || mime == null) return null;
        if ("image/png".equals(mime) && data.length >= 24) {
            int w = readIntBE(data, 16);
            int h = readIntBE(data, 20);
            return new int[]{w, h};
        }
        if ("image/gif".equals(mime) && data.length >= 10) {
            int w = (data[6] & 0xFF) | ((data[7] & 0xFF) << 8);
            int h = (data[8] & 0xFF) | ((data[9] & 0xFF) << 8);
            return new int[]{w, h};
        }
        if ("image/jpeg".equals(mime) && data.length >= 16) {
            int i = 2;
            while (i + 9 < data.length) {
                if ((data[i] & 0xFF) != 0xFF) break;
                int marker = data[i + 1] & 0xFF;
                while (marker == 0xFF && i + 2 < data.length) {
                    i++;
                    marker = data[i + 1] & 0xFF;
                }
                if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    i += 2;
                    continue;
                }
                if (i + 4 > data.length) break;
                int segLen = ((data[i + 2] & 0xFF) << 8) | (data[i + 3] & 0xFF);
                if (segLen < 2 || i + 2 + segLen > data.length) break;
                if ((marker >= 0xC0 && marker <= 0xC3) ||
                    (marker >= 0xC5 && marker <= 0xC7) ||
                    (marker >= 0xC9 && marker <= 0xCB) ||
                    (marker >= 0xCD && marker <= 0xCF)) {
                    if (i + 9 <= data.length) {
                        int h = ((data[i + 5] & 0xFF) << 8) | (data[i + 6] & 0xFF);
                        int w = ((data[i + 7] & 0xFF) << 8) | (data[i + 8] & 0xFF);
                        return new int[]{w, h};
                    }
                    break;
                }
                i += 2 + segLen;
            }
        }
        if ("image/webp".equals(mime) && data.length >= 30) {
            String chunk = new String(data, 12, 4, StandardCharsets.US_ASCII);
            if ("VP8X".equals(chunk)) {
                int w = 1 + ((data[24] & 0xFF) | ((data[25] & 0xFF) << 8) | ((data[26] & 0xFF) << 16));
                int h = 1 + ((data[27] & 0xFF) | ((data[28] & 0xFF) << 8) | ((data[29] & 0xFF) << 16));
                return new int[]{w, h};
            }
            if ("VP8 ".equals(chunk) && data[23] == (byte) 0x9D && data[24] == (byte) 0x01 && data[25] == (byte) 0x2A) {
                int w = ((data[26] & 0xFF) | ((data[27] & 0xFF) << 8)) & 0x3FFF;
                int h = ((data[28] & 0xFF) | ((data[29] & 0xFF) << 8)) & 0x3FFF;
                return new int[]{w, h};
            }
            if ("VP8L".equals(chunk) && data[20] == (byte) 0x2F) {
                int b0 = data[21] & 0xFF;
                int b1 = data[22] & 0xFF;
                int b2 = data[23] & 0xFF;
                int b3 = data[24] & 0xFF;
                int w = 1 + (b0 | ((b1 & 0x3F) << 8));
                int h = 1 + (((b1 & 0xC0) >> 6) | (b2 << 2) | ((b3 & 0x0F) << 10));
                return new int[]{w, h};
            }
        }
        return null;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) |
            ((b[off + 1] & 0xFF) << 16) |
            ((b[off + 2] & 0xFF) << 8) |
            (b[off + 3] & 0xFF);
    }

    public interface ByteArrayConsumer {
        void accept(byte[] bytes);
    }

    /**
     * Thread-safe identity-keyed weak map: avoids equals() collisions across distinct fetcher/response objects
     * while allowing GC to collect reclaimed host objects cleanly.
     */
    public static final class IdentityWeakMap<K, V> {
        private final ConcurrentHashMap<IdentityWeakKey, V> map = new ConcurrentHashMap<>();
        private final ReferenceQueue<Object> queue = new ReferenceQueue<>();

        public IdentityWeakMap() {}

        public V get(K key) {
            if (key == null) return null;
            expungeStaleEntries();
            return map.get(new IdentityWeakKey(key, null));
        }

        public V put(K key, V value) {
            if (key == null || value == null) return null;
            expungeStaleEntries();
            return map.put(new IdentityWeakKey(key, queue), value);
        }

        public V putIfAbsent(K key, V value) {
            if (key == null || value == null) return null;
            expungeStaleEntries();
            return map.putIfAbsent(new IdentityWeakKey(key, queue), value);
        }

        public int size() {
            expungeStaleEntries();
            return map.size();
        }

        private void expungeStaleEntries() {
            Reference<?> ref;
            while ((ref = queue.poll()) != null) {
                map.remove(ref);
            }
        }

        private static final class IdentityWeakKey extends WeakReference<Object> {
            private final int identityHash;

            IdentityWeakKey(Object referent, ReferenceQueue<Object> queue) {
                super(referent, queue);
                this.identityHash = System.identityHashCode(referent);
            }

            @Override
            public int hashCode() {
                return identityHash;
            }

            @Override
            public boolean equals(Object o) {
                if (this == o) return true;
                if (!(o instanceof IdentityWeakKey)) return false;
                Object self = get();
                return self != null && self == ((IdentityWeakKey) o).get();
            }
        }
    }

    public static final class RelayTeeInputStream extends FilterInputStream {
        private static final int SKIP_BUFFER_SIZE = 8192;
        private final int maxBytes;
        private final ByteArrayConsumer onComplete;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(16384);
        private boolean finished = false;
        private boolean overflow = false;

        public RelayTeeInputStream(InputStream in, int maxBytes, ByteArrayConsumer onComplete) {
            super(in);
            this.maxBytes = maxBytes;
            this.onComplete = onComplete;
        }

        @Override
        public boolean markSupported() {
            // Force outer decoders (e.g. Glide RecyclableBufferedInputStream) to buffer mark/reset
            // externally so our tee buffer strictly observes a linear 0..EOF byte stream once.
            return false;
        }

        @Override
        public synchronized void mark(int readlimit) {
            // no-op because markSupported() is false
        }

        @Override
        public synchronized void reset() throws IOException {
            throw new IOException("mark/reset not supported");
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b == -1) {
                finish(true);
            } else if (!overflow) {
                if (buffer.size() < maxBytes) {
                    buffer.write(b);
                } else {
                    overflow = true;
                    buffer.reset();
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n == -1) {
                finish(true);
            } else if (n > 0 && !overflow) {
                if (buffer.size() + n <= maxBytes) {
                    buffer.write(b, off, n);
                } else {
                    overflow = true;
                    buffer.reset();
                }
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0L) return 0L;
            byte[] skipBuf = new byte[(int) Math.min(SKIP_BUFFER_SIZE, n)];
            long remaining = n;
            while (remaining > 0L) {
                int toRead = (int) Math.min(skipBuf.length, remaining);
                int read = read(skipBuf, 0, toRead);
                if (read == -1) break;
                remaining -= read;
            }
            return n - remaining;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                // Only submit buffer on close if EOF was already reached so truncated probes are ignored
                finish(false);
            }
        }

        private synchronized void finish(boolean reachedEof) {
            if (finished || overflow) return;
            if (!reachedEof) {
                finished = true;
                buffer.reset();
                return;
            }
            finished = true;
            byte[] bytes = buffer.toByteArray();
            buffer.reset();
            onComplete.accept(bytes);
        }
    }
}
