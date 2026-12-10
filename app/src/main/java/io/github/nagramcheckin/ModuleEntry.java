package io.github.nagramcheckin;

import android.app.Application;
import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 模块入口（libxposed API 102）。
 *
 * <p>整套模块只有 <b>一个</b> hook 点：{@code Application.attach(Context)}。它只用来拿宿主
 * 的 Context / ClassLoader，然后启动调度器。收发消息全部走裸 TL 请求，不碰 UI、不解析别人的消息，
 * 因此不存在「自动学习」——这正是相对 TGAutoSign 精简掉的部分。</p>
 */
public final class ModuleEntry extends XposedModule {

    private static final String TAG = "NagramCheckIn";

    private static final AtomicBoolean ATTACH_HOOKED = new AtomicBoolean(false);
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile Scheduler scheduler;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        log(Log.INFO, TAG, "模块载入进程 " + param.getProcessName());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!param.isFirstPackage()) return;
        String pkg = param.getPackageName();
        if (!Config.isHost(pkg)) return;

        ClassLoader probe = null;
        try {
            probe = param.getDefaultClassLoader();
        } catch (Throwable ignored) {
        }
        if (!hasTgnet(probe)) {
            log(Log.WARN, TAG, "跳过 " + pkg + "：找不到 org.telegram.tgnet，宿主结构不匹配");
            return;
        }
        if (!ATTACH_HOOKED.compareAndSet(false, true)) return;
        install(probe, pkg);
    }

    private boolean hasTgnet(ClassLoader cl) {
        try {
            Class.forName("org.telegram.tgnet.ConnectionsManager", false, cl);
            Class.forName("org.telegram.tgnet.TLRPC$TL_messages_sendMessage", false, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void install(final ClassLoader cl, final String pkg) {
        Method attach = null;
        try {
            for (Method m : Application.class.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (m.getName().equals("attach") && pt.length == 1 && pt[0] == Context.class) {
                    attach = m;
                    break;
                }
            }
            if (attach == null) attach = Application.class.getDeclaredMethod("attach", Context.class);
            attach.setAccessible(true);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "找不到 Application.attach", t);
        }

        if (attach != null) {
            try {
                hook(attach)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object app = chain.getThisObject();
                            Object ret = chain.proceed();
                            try {
                                Object arg = chain.getArg(0);
                                if (arg instanceof Context) {
                                    boot((Context) arg, app, pkg);
                                }
                            } catch (Throwable t) {
                                log(Log.ERROR, TAG, "启动失败", t);
                            }
                            return ret;
                        });
                log(Log.INFO, TAG, "已挂上 Application.attach → " + pkg);
                return;
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "hook Application.attach 失败，改用 Instrumentation 兜底", t);
            }
        }

        // 兜底：Instrumentation.callApplicationOnCreate 同样能拿到 Application 实例
        try {
            Method m = Class.forName("android.app.Instrumentation", false, ModuleEntry.class.getClassLoader())
                    .getDeclaredMethod("callApplicationOnCreate", Application.class);
            m.setAccessible(true);
            hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object ret = chain.proceed();
                        try {
                            Object app = chain.getArg(0);
                            if (app instanceof Application) {
                                boot((Application) app, app, pkg);
                            }
                        } catch (Throwable t) {
                            log(Log.ERROR, TAG, "启动失败", t);
                        }
                        return ret;
                    });
            log(Log.INFO, TAG, "已挂上 Instrumentation.callApplicationOnCreate → " + pkg);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "兜底 hook 也失败，模块无法工作", t);
        }
    }

    private void boot(Context any, Object appObj, String pkg) {
        // 只跑主进程：:push / :sandbox 之类的子进程里 ConnectionsManager 未必可用，且会重复发送
        String proc = null;
        try {
            if (appObj instanceof Application) proc = ((Application) appObj).getProcessName();
        } catch (Throwable ignored) {
        }
        if (proc != null && proc.contains(":")) {
            log(Log.INFO, TAG, "子进程 " + proc + " 不启动调度器");
            return;
        }
        if (!STARTED.compareAndSet(false, true)) return;

        Context ctx = any.getApplicationContext() != null ? any.getApplicationContext() : any;
        ClassLoader cl = any.getClassLoader();
        try {
            scheduler = new Scheduler(ctx, cl, this);
            scheduler.start();
            log(Log.INFO, TAG, "调度器就绪：pkg=" + pkg + " 进程=" + (proc == null ? "未知" : proc)
                    + " API=" + getApiVersion() + " 框架=" + getFrameworkName() + " " + getFrameworkVersion());
        } catch (Throwable t) {
            STARTED.set(false);
            log(Log.ERROR, TAG, "调度器初始化失败", t);
        }
    }
}
