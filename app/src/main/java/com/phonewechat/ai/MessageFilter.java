package com.phonewechat.ai;

import java.util.Locale;

/** 决定哪些微信消息完全不处理，以及哪些只给建议、不自动发送。 */
final class MessageFilter {

    /** 系统与服务类会话，任何情况下都不生成回复。 */
    private static final String[] BLOCKED_CONVERSATIONS = {
            "微信支付", "微信团队", "微信运动", "微信安全中心", "微信游戏", "微信收款助手",
            "服务通知", "订阅号", "公众号", "朋友圈", "文件传输助手", "小程序",
            "看一看", "搜一搜", "视频号", "腾讯新闻", "QQ邮箱提醒", "微信支付凭证",
    };

    /** 通知隐藏了正文时的占位文案。 */
    private static final String[] HIDDEN_BODY = {
            "你收到了一条消息", "收到一条新消息", "你有一条新消息", "新消息", "微信消息",
    };

    /** 涉及金钱或账号安全的词，命中后只给建议，绝不自动发送。 */
    private static final String[] SENSITIVE = {
            "转账", "红包", "汇款", "打款", "付款", "收款", "货款", "退款", "报销",
            "验证码", "密码", "银行卡", "身份证", "借钱", "借我", "急用", "还钱",
            "扫码", "二维码", "解封", "被盗", "手机号", "收款码", "余额",
    };

    private MessageFilter() {}

    static boolean isBlockedConversation(String conversation) {
        if (conversation == null || conversation.isEmpty()) return true;
        for (String blocked : BLOCKED_CONVERSATIONS) {
            // 用完全相等而不是 contains，否则「小程序员」这样的备注名会被误伤。
            if (conversation.equals(blocked)) return true;
        }
        return conversation.endsWith("订阅号消息") || conversation.endsWith("服务通知");
    }

    /**
     * 整条消息只是一个 [图片] / [转账] 之类的占位符，说明不是文本消息，
     * 对它生成回复没有意义，收到转账时自动回复更危险。
     */
    static boolean isNonText(String text) {
        String value = text == null ? "" : text.trim();
        if (value.length() >= 3 && value.length() <= 14
                && value.charAt(0) == '[' && value.charAt(value.length() - 1) == ']') {
            return true;
        }
        return value.endsWith("拍了拍我") || value.contains("撤回了一条消息");
    }

    /** 通知没有携带正文，无法生成回复。 */
    static boolean isHiddenBody(String text) {
        String value = text == null ? "" : text.trim();
        for (String hidden : HIDDEN_BODY) {
            if (value.equals(hidden) || value.equals("[" + hidden + "]")) return true;
        }
        return false;
    }

    static boolean isSensitive(String text) {
        if (text == null) return false;
        String value = text.toLowerCase(Locale.ROOT);
        for (String word : SENSITIVE) {
            if (value.contains(word)) return true;
        }
        return false;
    }

    /** 命中时给出可展示的原因，用于通知里说明为什么没有自动发送。 */
    static String sensitiveReason(String text) {
        if (text == null) return null;
        String value = text.toLowerCase(Locale.ROOT);
        for (String word : SENSITIVE) {
            if (value.contains(word)) return word;
        }
        return null;
    }
}
