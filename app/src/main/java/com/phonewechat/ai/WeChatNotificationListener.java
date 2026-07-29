package com.phonewechat.ai;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

public class WeChatNotificationListener extends NotificationListenerService {
    private static final String WECHAT_PACKAGE = "com.tencent.mm";
    /** 建议模式的去抖，避免对方连发时每条都打一次接口。 */
    private static final long SUGGESTION_DEBOUNCE_MS = 4_000;
    /** 对方持续发消息时，延迟最多累计推迟这么久，否则话痨联系人永远等不到回复。 */
    private static final long MAX_DEFER_MS = 60_000;
    /** 从收到消息到准备发送超过这个时长就放弃自动发送，避免回复几分钟前的话题。 */
    private static final long MAX_AGE_MS = 5 * 60_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, Runnable> scheduled = new HashMap<>();
    private final Map<String, Long> firstQueuedAt = new HashMap<>();
    private final Map<String, Seen> lastSeen = new LinkedHashMap<String, Seen>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Seen> eldest) {
            return size() > 100;
        }
    };

    private static final class Seen {
        final long timestamp;
        final int textHash;

        Seen(long timestamp, int textHash) {
            this.timestamp = timestamp;
            this.textHash = textHash;
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (!WECHAT_PACKAGE.equals(sbn.getPackageName()) || !AppPreferences.isEnabled(this)) {
            return;
        }
        Notification notification = sbn.getNotification();
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0
                || Notification.CATEGORY_CALL.equals(notification.category)) {
            return;
        }

        Context context = getApplicationContext();
        WeChatMessage message = WeChatMessage.from(notification);
        String key = sbn.getKey();
        String verdict = entryVerdict(key, message);
        if (Diagnostics.isEnabled(context)) {
            Diagnostics.log(context, "通知解析 · " + message.conversation,
                    Diagnostics.describe(message, verdict));
        }
        if (verdict != null) return;

        PendingIntent contentIntent = notification.contentIntent;
        RemoteReply remoteReply = findRemoteReply(notification);
        long receivedAt = System.currentTimeMillis();
        long delay = mayAutoSend(context, message)
                ? AppPreferences.delayMs(context) : SUGGESTION_DEBOUNCE_MS;
        schedule(key, delay,
                () -> generate(context, key, receivedAt, message, contentIntent, remoteReply));
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // 用户自己处理掉了这条消息，等待中的自动回复就没必要再发。
        if (sbn == null) return;
        cancelScheduled(sbn.getKey());
        // 这条会话的推迟预算一并清零，否则下一条新消息会继承旧预算、直接跳过延迟窗口。
        firstQueuedAt.remove(sbn.getKey());
    }

    @Override
    public void onListenerDisconnected() {
        handler.removeCallbacksAndMessages(null);
        scheduled.clear();
        firstQueuedAt.clear();
        super.onListenerDisconnected();
    }

    /** 返回不处理的原因，null 表示继续。 */
    private String entryVerdict(String key, WeChatMessage message) {
        if (message.conversation.isEmpty()) return "丢弃：无法识别会话名";
        if (MessageFilter.isBlockedConversation(message.conversation)) return "丢弃：系统或服务类会话";
        if (message.text.isEmpty()) return "丢弃：通知没有正文";
        if (MessageFilter.isHiddenBody(message.text)) return "丢弃：通知隐藏了消息内容";
        if (MessageFilter.isNonText(message.text)) return "丢弃：非文本消息";
        if (message.group) return "丢弃：系统标注为群聊";
        if (isDuplicate(key, message)) return "丢弃：与上一条重复";
        return null;
    }

    private void generate(Context context, String key, long receivedAt, WeChatMessage message,
                          PendingIntent contentIntent, RemoteReply remoteReply) {
        AiClient.generate(context, message, new AiClient.Callback() {
            @Override
            public void onSuccess(AiClient.Reply reply) {
                deliver(context, key, receivedAt, message, reply, contentIntent, remoteReply);
            }

            @Override
            public void onError(String error) {
                ReplyNotifier.showError(context, "回复生成失败",
                        message.conversation + "：" + error);
            }
        });
    }

    private void deliver(Context context, String key, long receivedAt, WeChatMessage message,
                         AiClient.Reply reply, PendingIntent contentIntent, RemoteReply remoteReply) {
        // 生成耗时可能长达一分钟，期间用户很可能已经自己回了，这里必须再确认一次。
        boolean stale = !stillActive(key);
        String blocked = stale ? "消息已被处理或通知已清除"
                : autoSendBlockReason(context, receivedAt, message, reply);
        if (stale) {
            Diagnostics.log(context, "发送决策 · " + message.conversation,
                    "回复：" + reply.text
                            + "\n超长：" + reply.overLength
                            + "\n通知仍在：false"
                            + "\n结果：消息已被处理或通知已清除");
            return;
        }

        if (blocked == null) {
            long cooldown = AppPreferences.cooldownMs(context);
            if (remoteReply != null && ReplySender.sendRemoteInput(
                    context, remoteReply.pendingIntent, remoteReply.resultKey, reply.text)) {
                AppPreferences.noteAutoSend(context, message.conversation, cooldown);
                ReplyNotifier.showSent(context, message.conversation, reply.text, true);
                Diagnostics.log(context, "发送决策 · " + message.conversation,
                        "回复：" + reply.text
                                + "\n通知仍在：true"
                                + "\n结果：已通过通知 RemoteInput 发送");
                return;
            }
            if (contentIntent != null && AutomationCoordinator.start(
                    context, message.conversation, reply.text, contentIntent)) {
                AppPreferences.noteAutoSend(context, message.conversation, cooldown);
                Diagnostics.log(context, "发送决策 · " + message.conversation,
                        "回复：" + reply.text
                                + "\n通知仍在：true"
                                + "\n结果：已启动无障碍自动发送（后续进度见下方日志）");
                return;
            }
            blocked = AutomationCoordinator.unavailableReason(context);
            if (blocked == null) blocked = "无法启动自动发送（contentIntent 为空或已被占用）";
        }
        Diagnostics.log(context, "发送决策 · " + message.conversation,
                "回复：" + reply.text
                        + "\n超长：" + reply.overLength
                        + "\n通知仍在：true"
                        + "\n结果：仅建议 · " + blocked);
        ReplyNotifier.showSuggestion(context, message.conversation, reply.text, blocked,
                contentIntent, remoteReply);
    }

    /** 粗判是否值得为这条消息等待完整延迟窗口，真正的门槛在 {@link #autoSendBlockReason} 里。 */
    private boolean mayAutoSend(Context context, WeChatMessage message) {
        return AppPreferences.isAutoSend(context)
                && AppPreferences.isAllowed(context, message.conversation)
                && (!message.maybeGroup
                || AppPreferences.isExplicitlyListed(context, message.conversation))
                && sensitiveReason(context, message, null) == null;
    }

    /** 返回不能自动发送的原因，null 表示可以自动发送。 */
    private String autoSendBlockReason(Context context, long receivedAt, WeChatMessage message,
                                       AiClient.Reply reply) {
        if (!AppPreferences.isAutoSend(context)) return "未开启自动发送";
        if (!AppPreferences.isAllowed(context, message.conversation)) {
            return "「" + message.conversation + "」不在自动发送名单内";
        }
        if (message.maybeGroup && !AppPreferences.isExplicitlyListed(context, message.conversation)) {
            return "疑似群聊（把「" + message.conversation + "」写进名单可强制自动回复）";
        }
        String sensitive = sensitiveReason(context, message, reply);
        if (sensitive != null) return "内容涉及「" + sensitive + "」，需要本人确认";
        if (reply.overLength) return "回复超过 " + AiClient.MAX_AUTO_SEND_CHARS + " 字，请先确认";
        if (System.currentTimeMillis() - receivedAt > MAX_AGE_MS) return "消息已超过 5 分钟，不再自动回复";
        if (AppPreferences.inCooldown(context, message.conversation,
                AppPreferences.cooldownMs(context))) {
            return "该会话刚刚自动回复过";
        }
        return null;
    }

    /** 收到的每一条历史和 AI 生成的回复都要过一遍，模型自己也可能写出卡号或验证码。 */
    private String sensitiveReason(Context context, WeChatMessage message, AiClient.Reply reply) {
        if (!AppPreferences.blockSensitive(context)) return null;
        for (String line : message.history) {
            String hit = MessageFilter.sensitiveReason(line);
            if (hit != null) return hit;
        }
        String hit = MessageFilter.sensitiveReason(message.text);
        if (hit != null) return hit;
        return reply == null ? null : MessageFilter.sensitiveReason(reply.text);
    }

    private void schedule(String key, long delay, Runnable action) {
        cancelScheduled(key);
        long now = System.currentTimeMillis();
        Long first = firstQueuedAt.get(key);
        if (first == null) {
            first = now;
            firstQueuedAt.put(key, first);
        }
        // 对方还在连着发时不断重排，但总推迟不超过 MAX_DEFER_MS。
        long budget = Math.max(0, MAX_DEFER_MS - (now - first));
        long effective = Math.min(delay, budget);
        if (effective <= 0) {
            firstQueuedAt.remove(key);
            action.run();
            return;
        }
        Runnable wrapper = () -> {
            scheduled.remove(key);
            firstQueuedAt.remove(key);
            if (stillActive(key)) action.run();
        };
        scheduled.put(key, wrapper);
        handler.postDelayed(wrapper, effective);
    }

    private void cancelScheduled(String key) {
        Runnable existing = scheduled.remove(key);
        if (existing != null) handler.removeCallbacks(existing);
    }

    private boolean stillActive(String key) {
        try {
            StatusBarNotification[] active = getActiveNotifications(new String[]{key});
            return active != null && active.length > 0;
        } catch (SecurityException | IllegalStateException error) {
            return false;
        }
    }

    /**
     * 时间戳变新或正文变化都算新消息。只看时间戳的话，
     * 微信若不更新 when，第二条起会被全部吞掉；只看正文的话，连发两条相同内容会漏一条。
     */
    private synchronized boolean isDuplicate(String key, WeChatMessage message) {
        Seen current = new Seen(message.timestamp, message.text.hashCode());
        Seen previous = lastSeen.put(key, current);
        if (previous == null) return false;
        if (current.textHash != previous.textHash) return false;
        return current.timestamp <= previous.timestamp;
    }

    private RemoteReply findRemoteReply(Notification notification) {
        if (notification.actions == null) return null;
        for (Notification.Action action : notification.actions) {
            RemoteInput[] inputs = action.getRemoteInputs();
            if (inputs == null) continue;
            for (RemoteInput input : inputs) {
                if (input.getAllowFreeFormInput()) {
                    return new RemoteReply(action.actionIntent, input.getResultKey());
                }
            }
        }
        return null;
    }
}
