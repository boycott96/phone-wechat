package com.phonewechat.ai;

import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;

final class AutomationCoordinator {
    /** 无障碍要走完"打开聊天→填字→发送→确认"，比单纯填字需要更宽裕的时间。 */
    static final long TIMEOUT_MS = 20_000;

    static final int STATE_FOCUS = 0;
    static final int STATE_FILL = 1;
    static final int STATE_VERIFY = 2;
    static final int STATE_CONFIRM = 3;

    static final class Task {
        final String conversation;
        final String reply;
        final long expiresAt;
        int state = STATE_FOCUS;
        int attempts;
        int focusTries;
        int loggedState = -1;

        Task(String conversation, String reply) {
            this.conversation = conversation;
            this.reply = reply;
            this.expiresAt = System.currentTimeMillis() + TIMEOUT_MS;
        }
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Task pending;
    private static Runnable watchdog;

    private AutomationCoordinator() {}

    static synchronized boolean start(Context context, String conversation, String reply,
                                      PendingIntent contentIntent) {
        Context app = context.getApplicationContext();
        String unavailable = unavailableReason(app);
        if (unavailable != null) {
            Diagnostics.step(app, "自动发送未启动", unavailable);
            return false;
        }
        if (pending != null && pending.expiresAt > System.currentTimeMillis()) {
            Diagnostics.step(app, "自动发送未启动", "已有进行中的任务：" + pending.conversation);
            return false;
        }
        clearWatchdog();
        pending = new Task(conversation, reply);
        try {
            contentIntent.send();
        } catch (PendingIntent.CanceledException error) {
            pending = null;
            Diagnostics.step(app, "自动发送未启动", "contentIntent 已取消，无法打开微信聊天");
            return false;
        }

        Diagnostics.step(app, "自动发送已启动 · " + conversation,
                "已拉起微信聊天\n回复：" + reply
                        + "\n无障碍实例：" + (WeChatAccessibilityService.hasInstance() ? "在线" : "离线")
                        + "\n将在 " + (TIMEOUT_MS / 1000) + " 秒内尝试填字并发送");

        // 不依赖微信是否抛无障碍事件：立刻 kick，并挂硬超时。
        // 旧逻辑只在 onAccessibilityEvent 里 scheduleTimeout——若一个事件都收不到，
        // 任务会在 peek() 里静默过期，表现就是「只打开了聊天、什么都没干、也没有失败提示」。
        WeChatAccessibilityService.kick(app);
        final Task task = pending;
        watchdog = () -> onWatchdog(app, task);
        main.postDelayed(watchdog, TIMEOUT_MS);
        return true;
    }

    private static void onWatchdog(Context app, Task task) {
        // 不在这里清 pending：交给 fail() 统一接管，避免「先置空再 fail 被当成已取消」。
        synchronized (AutomationCoordinator.class) {
            if (pending != task) return;
        }
        WeChatAccessibilityService.abortExternal(app, task,
                "硬超时：无障碍在时限内未完成填字/发送（可能未收到界面事件，或找不到输入框）");
    }

    private static synchronized void clearWatchdog() {
        if (watchdog != null) {
            main.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    /** 返回当前无法自动操作微信的原因，null 表示可以。 */
    static String unavailableReason(Context context) {
        if (!WeChatAccessibilityService.isRunning()) {
            return "无障碍服务未运行，请在系统设置里关闭再开启「微信 AI 自动回复」";
        }
        // Android 10+ 禁止后台启动 Activity，悬浮窗权限是官方豁免之一。
        // 没有它，contentIntent.send() 不会报错，但微信根本不会被拉到前台。
        if (!canDrawOverlays(context)) {
            return "缺少「显示在其他应用上层」权限，系统会拦截后台拉起微信";
        }
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power == null || !power.isInteractive()) {
            return "屏幕已熄灭，微信界面不可操作";
        }
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isKeyguardLocked()) {
            return "设备处于锁屏状态，微信界面不可操作";
        }
        return null;
    }

    static boolean canDrawOverlays(Context context) {
        return Settings.canDrawOverlays(context);
    }

    static synchronized Task peek() {
        if (pending != null && pending.expiresAt <= System.currentTimeMillis()) {
            // 交给 watchdog 发失败日志；这里只清引用，避免 process 继续跑。
            pending = null;
        }
        return pending;
    }

    static synchronized void complete() {
        clearWatchdog();
        pending = null;
    }

    /** @return true 表示确实取消了当前任务；false 表示任务早已结束（防重复失败通知）。 */
    static synchronized boolean cancel(Task expected) {
        if (pending != expected) return false;
        clearWatchdog();
        pending = null;
        return true;
    }
}
