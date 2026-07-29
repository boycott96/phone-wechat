package com.phonewechat.ai;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** OpenAI 兼容的 /chat/completions 客户端，接口地址、Key、模型和采样参数都来自设置。 */
final class AiClient {
    /** 超过这个长度就不再自动发送，只作为建议展示。 */
    static final int MAX_AUTO_SEND_CHARS = 200;
    /** 上限，纯粹防止异常长的响应撑爆通知。 */
    private static final int HARD_LIMIT_CHARS = 2000;
    private static final String LENGTH_RULE = "回复必须是一句话，不超过 60 个字，不要加引号或解释。";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 45_000;

    static final class Reply {
        final String text;
        /** 太长，通常说明模型答非所问，不适合直接发出去。 */
        final boolean overLength;

        Reply(String text, boolean overLength) {
            this.text = text;
            this.overLength = overLength;
        }
    }

    interface Callback {
        void onSuccess(Reply reply);
        void onError(String message);
    }

    interface TestCallback {
        void onResult(boolean ok, String message);
    }

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2);
    /** 测试单独一条线程，免得排在正在生成的回复后面干等。 */
    private static final ExecutorService TEST_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private AiClient() {}

    static void generate(Context context, WeChatMessage message, Callback callback) {
        AppPreferences.Settings settings = AppPreferences.load(context);
        String invalid = validate(settings.apiUrl, settings.apiKey, settings.model);
        if (invalid != null) {
            MAIN.post(() -> callback.onError(invalid));
            return;
        }

        EXECUTOR.execute(() -> {
            try {
                JSONArray messages = new JSONArray();
                messages.put(role("system", settings.systemPrompt));
                messages.put(role("system", LENGTH_RULE));
                messages.put(role("user", buildPrompt(message)));
                String content = chat(settings, messages);
                String reply = normalizeReply(content);
                if (reply.isEmpty()) throw new IllegalStateException("AI 返回了空回复");
                Reply result = new Reply(shorten(reply, HARD_LIMIT_CHARS),
                        reply.length() > MAX_AUTO_SEND_CHARS);
                MAIN.post(() -> callback.onSuccess(result));
            } catch (Exception error) {
                String failure = describe(error);
                MAIN.post(() -> callback.onError(failure));
            }
        });
    }

    /** 用界面上当前填写的值直接试打一次，不依赖已保存的设置。 */
    static void test(AppPreferences.Settings settings, TestCallback callback) {
        String invalid = validate(settings.apiUrl, settings.apiKey, settings.model);
        if (invalid != null) {
            MAIN.post(() -> callback.onResult(false, invalid));
            return;
        }
        TEST_EXECUTOR.execute(() -> {
            try {
                JSONArray messages = new JSONArray();
                messages.put(role("system", "你是连接测试助手。"));
                messages.put(role("user", "只回复两个字：可用"));
                String content = normalizeReply(chat(settings, messages));
                MAIN.post(() -> callback.onResult(true,
                        "连接正常，模型 " + settings.model + " 返回：" + shorten(content, 60)));
            } catch (Exception error) {
                String message = describe(error);
                MAIN.post(() -> callback.onResult(false, message));
            }
        });
    }

    private static String chat(AppPreferences.Settings settings, JSONArray messages) throws Exception {
        HttpURLConnection connection = null;
        try {
            JSONObject body = new JSONObject();
            body.put("model", settings.model);
            body.put("temperature", AppPreferences.clampTemperature(settings.temperature));
            body.put("max_tokens", AppPreferences.clampMaxTokens(settings.maxTokens));
            body.put("messages", messages);

            connection = (HttpURLConnection) new URL(settings.apiUrl).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Authorization", "Bearer " + settings.apiKey);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            int status = connection.getResponseCode();
            boolean ok = status >= 200 && status < 300;
            String response = readAll(ok ? connection.getInputStream() : connection.getErrorStream());
            if (!ok) throw new IllegalStateException(describeHttp(status, response));
            return new JSONObject(response).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static String validate(String apiUrl, String apiKey, String model) {
        if (apiUrl == null || apiUrl.trim().isEmpty()) return "请填写接口地址";
        if (apiKey == null || apiKey.trim().isEmpty()) return "请填写 API Key";
        if (model == null || model.trim().isEmpty()) return "请填写模型名称";
        String lower = apiUrl.toLowerCase(Locale.ROOT);
        boolean localDebug = lower.startsWith("http://127.0.0.1")
                || lower.startsWith("http://localhost")
                || lower.startsWith("http://10.0.2.2");
        if (!lower.startsWith("https://") && !localDebug) {
            return "接口地址必须使用 HTTPS，聊天内容不能明文外发";
        }
        return null;
    }

    /** 只是提醒，不阻断：自建或 Azure 部署的路径未必长这样。 */
    static boolean looksLikeChatEndpoint(String apiUrl) {
        return apiUrl != null && apiUrl.toLowerCase(Locale.ROOT).contains("/chat/completions");
    }

    private static JSONObject role(String role, String content) throws Exception {
        return new JSONObject().put("role", role).put("content", content);
    }

    /** 把通知里已有的多条消息一并给模型，否则"嗯""你觉得呢"这类消息无从回复。 */
    private static String buildPrompt(WeChatMessage message) {
        StringBuilder builder = new StringBuilder("联系人：").append(message.conversation).append('\n');
        if (message.history.size() > 1) {
            builder.append("最近收到的消息（从早到晚）：\n");
            for (String line : message.history) builder.append("- ").append(line).append('\n');
            builder.append("只针对最后一条回复。");
        } else {
            builder.append("收到的消息：").append(message.text);
        }
        return builder.toString();
    }

    private static String describeHttp(int status, String response) {
        String hint;
        switch (status) {
            case 401: hint = "API Key 无效或已过期"; break;
            case 403: hint = "没有访问权限，请确认 Key 的可用范围"; break;
            case 404: hint = "接口地址或模型名称不存在"; break;
            case 429: hint = "请求过于频繁或额度不足"; break;
            default: hint = status >= 500 ? "服务端错误" : "请求被拒绝";
        }
        return "HTTP " + status + "（" + hint + "）：" + shorten(response, 160);
    }

    private static String describe(Exception error) {
        String message = error.getMessage();
        if (message != null && !message.isEmpty()) return message;
        return error.getClass().getSimpleName();
    }

    private static String readAll(InputStream stream) throws Exception {
        if (stream == null) return "";
        StringBuilder result = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) result.append(line);
        }
        return result.toString();
    }

    private static String normalizeReply(String reply) {
        String value = reply == null ? "" : reply.trim();
        if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String shorten(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }
}
