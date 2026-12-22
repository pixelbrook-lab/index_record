package com.melonhu.indexrecord.hook;

import android.app.Application;
import android.content.Context;
import android.util.Log;
import com.melonhu.indexrecord.sync.HookCaptureClient;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class HookContext {

    private final XposedInterface xposed;
    private final String packageName;
    private final String processName;
    private final String tag;
    private final ExecutorService executor;
    private final List<Consumer<Context>> attachListeners = new ArrayList<>();
    private boolean attachHookInstalled = false;
    private volatile Context androidContext;
    private volatile Application attachedApplication;
    private volatile HookCaptureClient captureClient;

    public HookContext(
        XposedInterface xposed,
        String packageName,
        String processName,
        String tag
    ) {
        this.xposed = xposed;
        this.packageName = packageName;
        this.processName = processName;
        this.tag = tag;
        this.executor = Executors.newSingleThreadExecutor();
    }

    public XposedInterface getXposed() {
        return xposed;
    }

    public String getPackageName() {
        return packageName;
    }

    public String getProcessName() {
        return processName;
    }

    public String getTag() {
        return tag;
    }

    public ExecutorService getExecutor() {
        return executor;
    }

    public Context getAndroidContext() {
        return androidContext;
    }

    public Application getAttachedApplication() {
        return attachedApplication;
    }

    public HookCaptureClient getCaptureClient() {
        return captureClient;
    }

    public void log(String message) {
        xposed.log(Log.INFO, tag, message);
        Log.i(tag, message);
    }

    public void log(String message, Throwable tr) {
        xposed.log(Log.ERROR, tag, message, tr);
        Log.e(tag, message, tr);
    }

    public synchronized void onApplicationAttach(Consumer<Context> onAttached) {
        if (androidContext != null) {
            if (onAttached != null) {
                try {
                    onAttached.accept(androidContext);
                } catch (Throwable t) {
                    log("Error in late onAttached callback", t);
                }
            }
            return;
        }
        if (onAttached != null) {
            attachListeners.add(onAttached);
        }
        if (attachHookInstalled) {
            return;
        }
        attachHookInstalled = true;
        try {
            Method attachMethod = ReflectionHelper.findMethodExact(
                Application.class,
                "attach",
                Context.class
            );
            xposed.hook(attachMethod).intercept(chain -> {
                Object result = chain.proceed();
                List<Consumer<Context>> callbacks = null;
                Context attached = null;
                synchronized (HookContext.this) {
                    if (androidContext == null) {
                        attached = (Context) chain.getArg(0);
                        if (attached != null) {
                            attachedApplication = (Application) chain.getThisObject();
                            androidContext = attached;
                            HookCaptureClient client = new HookCaptureClient(
                                attached,
                                executor,
                                tag,
                                (msg, err) -> {
                                    if (err != null) {
                                        log(msg, err);
                                    } else {
                                        log(msg);
                                    }
                                }
                            );
                            captureClient = client;
                            log("Context attached, setting up host hooks.");
                            callbacks = new ArrayList<>(attachListeners);
                            attachListeners.clear();
                        }
                    }
                }
                if (callbacks != null && attached != null) {
                    for (Consumer<Context> cb : callbacks) {
                        try {
                            cb.accept(attached);
                        } catch (Throwable t) {
                            log("Error in onAttached callback", t);
                        }
                    }
                    HookCaptureClient client = captureClient;
                    if (client != null) {
                        client.registerReceiver();
                        executor.submit(client::sync);
                    }
                }
                return result;
            });
        } catch (Throwable t) {
            attachHookInstalled = false;
            log("Failed to hook Application.attach", t);
        }
    }
}
