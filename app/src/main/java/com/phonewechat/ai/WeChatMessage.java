package com.phonewechat.ai;

import android.app.Notification;
import android.os.Bundle;
import android.os.Parcelable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

final class WeChatMessage {
    /** 传给模型的最多历史条数。 */
    private static final int MAX_HISTORY = 6;
    /** "昵称: 内容"，群聊通知的常见形态；只作为疑似判据，不用来直接丢弃。 */
    private static final Pattern SENDER_PREFIX = Pattern.compile("^[^\\s:：]{1,16}[:：]\\s?\\S.*$");
    private static final Pattern NEW_MESSAGE_COUNT = Pattern.compile("\\s*[（(]\\d+条新消息[)）]$");

    final String conversation;
    final String text;
    /** 按时间从早到晚，最后一条对应 text。 */
    final List<String> history;
    final long timestamp;
    /** 确定是群聊，直接忽略。 */
    final boolean group;
    /** 疑似群聊，仍给建议但不自动发送。 */
    final boolean maybeGroup;

    private WeChatMessage(String conversation, String text, List<String> history,
                          long timestamp, boolean group, boolean maybeGroup) {
        this.conversation = conversation;
        this.text = text;
        this.history = history;
        this.timestamp = timestamp;
        this.group = group;
        this.maybeGroup = maybeGroup;
    }

    @SuppressWarnings("deprecation") // getParcelableArray(String, Class) 需要 API 33
    static WeChatMessage from(Notification notification) {
        Bundle extras = notification.extras;
        // MessagingStyle 只在群聊里设置 conversationTitle，这比按正则猜可靠。
        String conversationTitle = clean(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));
        String title = clean(extras.getCharSequence(Notification.EXTRA_TITLE));
        String conversation = stripCount(conversationTitle.isEmpty() ? title : conversationTitle);

        List<String> history = new ArrayList<>();
        String text = "";
        String lastSender = "";
        long timestamp = 0L;
        Parcelable[] bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
        if (bundles != null) {
            int from = Math.max(0, bundles.length - MAX_HISTORY);
            for (int i = from; i < bundles.length; i++) {
                if (!(bundles[i] instanceof Bundle)) continue;
                Bundle entry = (Bundle) bundles[i];
                String body = clean(entry.getCharSequence("text"));
                if (body.isEmpty()) continue;
                String sender = clean(entry.getCharSequence("sender"));
                history.add(sender.isEmpty() || sender.equals(conversation)
                        ? body : sender + "：" + body);
                text = body;
                lastSender = sender;
                long time = entry.getLong("time", 0L);
                if (time > 0L) timestamp = time;
            }
        }
        if (text.isEmpty()) {
            text = clean(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (text.isEmpty()) text = clean(extras.getCharSequence(Notification.EXTRA_TEXT));
            history = text.isEmpty() ? Collections.emptyList() : Collections.singletonList(text);
        }
        if (timestamp <= 0L) timestamp = notification.when;

        // 只有系统明确标注 isGroupConversation 才直接丢弃。
        // conversationTitle 按规范只用于群聊，但微信是否遵守未经真机验证，
        // 所以它只降级为"疑似"——猜错时最多是少了自动发送，而不是整个 App 静默失效。
        boolean group = extras.getBoolean("android.isGroupConversation", false);
        boolean maybeGroup = !group
                && (!conversationTitle.isEmpty()
                || SENDER_PREFIX.matcher(text).matches()
                || (!lastSender.isEmpty() && !lastSender.equals(conversation)));
        return new WeChatMessage(conversation, text, history, timestamp, group, maybeGroup);
    }

    boolean isUsable() {
        return !conversation.isEmpty() && !text.isEmpty()
                && !MessageFilter.isHiddenBody(text)
                && !MessageFilter.isNonText(text)
                && !MessageFilter.isBlockedConversation(conversation);
    }

    private static String clean(CharSequence value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String stripCount(String title) {
        return NEW_MESSAGE_COUNT.matcher(title).replaceFirst("").trim();
    }
}
