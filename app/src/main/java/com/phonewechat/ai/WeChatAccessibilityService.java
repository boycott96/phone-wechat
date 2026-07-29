package com.phonewechat.ai;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public class WeChatAccessibilityService extends AccessibilityService {
    private static final String WECHAT_PACKAGE = "com.tencent.mm";
    private static final String[] SEND_LABELS = {"发送", "Send", "發送"};
    private static final int MAX_ATTEMPTS = 6;
    private static final int MAX_FOCUS_TRIES = 4;
    /** 聊天输入框大致在窗口下半部分；键盘弹出后仍相对窗口底部。 */
    private static final float INPUT_MIN_TOP_RATIO = 0.30f;
    /** 会话标题必须出现在顶部标题栏，避免匹配到聊天记录或列表项里的同名文本。 */
    private static final float TITLE_MAX_TOP_RATIO = 0.30f;
    /** 从输入框向上找发送按钮的最大层级。微信布局较深，3 层经常不够。 */
    private static final int SEND_ANCESTOR_LEVELS = 10;
    /** 输入栏容器不会超过窗口的这个比例；再往上就会把消息列表也圈进来。 */
    private static final float SEND_CONTAINER_MAX_HEIGHT_RATIO = 0.50f;
    private static final long THROTTLE_MS = 60;
    /** 动作后主动轮询，避免微信不抛事件导致状态机卡住。 */
    private static final long POLL_DELAY_MS = 220;
    private static final long[] KICK_DELAYS_MS = {300, 700, 1200, 2000, 3500};
    private static final int MAX_TOP_TEXT_SAMPLES = 10;
    private static final int MAX_NODE_DUMP = 24;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable pollRunnable = this::pollOnce;
    private AutomationCoordinator.Task timeoutTask;
    private long lastProcessedAt;
    private long lastDiagAt;
    // 失败时用来说明卡在了哪一步，没有这些信息无法在真机上排查。
    private boolean lastTitleMatched;
    private boolean lastInputFound;
    private boolean lastSendFound;
    private String lastFillMethod = "";
    private String lastTopTexts = "";
    private String lastNodeDump = "";
    private String lastRootInfo = "";

    private static volatile boolean running;
    private static volatile WeChatAccessibilityService instance;

    static boolean isRunning() {
        return running && instance != null;
    }

    static boolean hasInstance() {
        return instance != null;
    }

    /** 任务启动后立刻调用：不依赖微信是否先抛事件。 */
    static void kick(Context context) {
        WeChatAccessibilityService svc = instance;
        if (svc == null) {
            Diagnostics.step(context, "无障碍 kick", "服务实例为空——请到系统设置关闭再开启「微信 AI 自动回复」");
            return;
        }
        svc.handler.post(svc::beginTask);
    }

    /** 协调器硬超时：服务可能根本没跑到 fail()。 */
    static void abortExternal(Context context, AutomationCoordinator.Task task, String reason) {
        WeChatAccessibilityService svc = instance;
        if (svc != null) {
            svc.handler.post(() -> svc.fail(task, reason, null));
            return;
        }
        Diagnostics.step(context, "自动发送失败 · " + task.conversation, reason
                + "\n（无障碍实例已不在，无法清理输入框）\n回复：" + task.reply);
        ReplyNotifier.showError(context, "自动发送失败", reason + "\n回复内容：" + task.reply);
    }

    private void beginTask() {
        AutomationCoordinator.Task task = AutomationCoordinator.peek();
        if (task == null) return;
        scheduleTimeout(task);
        Diagnostics.step(this, "无障碍开始处理 · " + task.conversation,
                "阶段：" + stateName(task.state)
                        + "\n严格校验：" + AppPreferences.strictChatCheck(this));
        // 连续多拍，覆盖「聊天页还在加载」的窗口。
        for (long delay : KICK_DELAYS_MS) {
            handler.postDelayed(this::pollOnce, delay);
        }
        process(task);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        running = true;
        Diagnostics.step(this, "无障碍服务已连接", "可以开始操作微信界面");
    }

    @Override
    public void onDestroy() {
        running = false;
        if (instance == this) instance = null;
        handler.removeCallbacksAndMessages(null);
        Diagnostics.step(this, "无障碍服务已销毁", "系统停用了服务或进程被杀");
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        AutomationCoordinator.Task task = AutomationCoordinator.peek();
        if (task == null) return;
        if (event.getPackageName() != null
                && !WECHAT_PACKAGE.contentEquals(event.getPackageName())) {
            schedulePoll();
            return;
        }

        scheduleTimeout(task);
        long now = System.currentTimeMillis();
        if (now - lastProcessedAt < THROTTLE_MS) {
            schedulePoll();
            return;
        }
        lastProcessedAt = now;
        process(task);
    }

    @Override
    public void onInterrupt() {
        // No continuous feedback to interrupt.
    }

    private void pollOnce() {
        AutomationCoordinator.Task task = AutomationCoordinator.peek();
        if (task == null) return;
        long now = System.currentTimeMillis();
        if (now - lastProcessedAt < THROTTLE_MS) {
            schedulePoll();
            return;
        }
        lastProcessedAt = now;
        process(task);
    }

    private void schedulePoll() {
        handler.removeCallbacks(pollRunnable);
        handler.postDelayed(pollRunnable, POLL_DELAY_MS);
    }

    private void process(AutomationCoordinator.Task task) {
        AccessibilityNodeInfo root = wechatRoot();
        if (root == null) {
            lastRootInfo = "root=null windows=" + windowSummary();
            maybeDiag(task, "尚未拿到微信窗口根节点");
            schedulePoll();
            return;
        }
        ChatView view = null;
        try {
            lastRootInfo = describeRoot(root);
            view = locate(root, task.conversation);
            lastTitleMatched = view.titleMatched;
            lastInputFound = view.input != null;
            lastTopTexts = view.topTexts;
            lastNodeDump = view.nodeDump;
            if (view.input == null) {
                maybeDiag(task, "未找到输入框");
                // 可能停在语音模式：试着点一下「键盘/切换」类按钮。
                trySwitchToTextMode(root);
                schedulePoll();
                return;
            }
            if (!view.titleMatched && AppPreferences.strictChatCheck(this)) {
                maybeDiag(task, "找到输入框但标题未匹配（严格校验开启）");
                schedulePoll();
                return;
            }
            advance(task, root, view.input);
        } finally {
            if (view != null) recycle(view.input);
            recycle(root);
        }
    }

    private void advance(AutomationCoordinator.Task task, AccessibilityNodeInfo root,
                         AccessibilityNodeInfo input) {
        if (task.loggedState != task.state) {
            task.loggedState = task.state;
            Diagnostics.step(this, "阶段 → " + stateName(task.state) + " · " + task.conversation,
                    snapshot(task, "进入该阶段")
                            + "\n输入框文本：\"" + truncate(textOf(input), 40) + "\"");
        }

        switch (task.state) {
            case AutomationCoordinator.STATE_FOCUS: {
                focusInput(input);
                task.focusTries++;
                if (input.isFocused() || task.focusTries >= MAX_FOCUS_TRIES) {
                    task.state = AutomationCoordinator.STATE_FILL;
                }
                schedulePoll();
                return;
            }
            case AutomationCoordinator.STATE_FILL: {
                String existing = textOf(input);
                if (!existing.isEmpty() && !existing.equals(task.reply) && task.attempts == 0) {
                    fail(task, "输入框已有内容，已取消自动发送（\"" + truncate(existing, 30) + "\"）",
                            null);
                    return;
                }
                if (existing.equals(task.reply)) {
                    task.state = AutomationCoordinator.STATE_VERIFY;
                    schedulePoll();
                    return;
                }
                if (!fillInput(input, task.reply)) {
                    if (++task.attempts >= MAX_ATTEMPTS) {
                        fail(task, "无法填写微信输入框（SET_TEXT 与粘贴均失败）", input);
                    } else {
                        schedulePoll();
                    }
                    return;
                }
                task.state = AutomationCoordinator.STATE_VERIFY;
                schedulePoll();
                return;
            }
            case AutomationCoordinator.STATE_VERIFY: {
                String current = textOf(input);
                if (!task.reply.equals(current)) {
                    // 部分版本粘贴后 text 短暂为空或只返回 hint。
                    if (current.isEmpty() && task.attempts < MAX_ATTEMPTS) {
                        task.attempts++;
                        task.state = AutomationCoordinator.STATE_FILL;
                        schedulePoll();
                        return;
                    }
                    if (++task.attempts >= MAX_ATTEMPTS) {
                        fail(task, "输入框内容与回复不一致，已取消自动发送"
                                + "（当前：\"" + truncate(current, 40) + "\"）", input);
                    } else {
                        task.state = AutomationCoordinator.STATE_FILL;
                        schedulePoll();
                    }
                    return;
                }
                AccessibilityNodeInfo send = findSendButton(root, input);
                lastSendFound = send != null;
                if (send == null) {
                    maybeDiag(task, "文字已写入，但未找到发送按钮");
                    schedulePoll();
                    return;
                }
                boolean clicked;
                try {
                    clicked = clickNode(send);
                } finally {
                    recycle(send);
                }
                if (clicked) {
                    Diagnostics.step(this, "已点击发送 · " + task.conversation,
                            "填字方式：" + lastFillMethod);
                    task.state = AutomationCoordinator.STATE_CONFIRM;
                    schedulePoll();
                } else if (++task.attempts >= MAX_ATTEMPTS) {
                    fail(task, "找到发送按钮但点击失败", input);
                } else {
                    schedulePoll();
                }
                return;
            }
            case AutomationCoordinator.STATE_CONFIRM: {
                if (!textOf(input).isEmpty()) {
                    schedulePoll();
                    return;
                }
                boolean echoed = hasMessageBubble(root, task.reply, input);
                handler.removeCallbacks(pollRunnable);
                AutomationCoordinator.complete();
                ReplyNotifier.showSent(this, task.conversation, task.reply, echoed);
                Diagnostics.step(this, "自动发送成功 · " + task.conversation,
                        snapshot(task, "已点击发送" + (echoed ? "，并在聊天区确认到内容" : "，但未找到回显")
                                + "；填字方式：" + lastFillMethod));
                return;
            }
            default:
        }
    }

    private void scheduleTimeout(AutomationCoordinator.Task task) {
        if (timeoutTask == task) return;
        timeoutTask = task;
        lastTitleMatched = false;
        lastInputFound = false;
        lastSendFound = false;
        lastFillMethod = "";
        lastTopTexts = "";
        lastNodeDump = "";
        lastRootInfo = "";
        long delay = Math.max(0, task.expiresAt - System.currentTimeMillis());
        handler.postDelayed(() -> {
            if (AutomationCoordinator.peek() == task) {
                fail(task, "超时：未能走完打开聊天→填字→发送的流程", null);
            }
        }, delay);
    }

    private void fail(AutomationCoordinator.Task task, String reason, AccessibilityNodeInfo input) {
        handler.removeCallbacks(pollRunnable);
        // 与硬超时/事件超时竞态时，只有第一个 cancel 成功的路径会通知用户。
        if (!AutomationCoordinator.cancel(task)) return;
        boolean cleared = input != null
                ? clearIfOurs(input, task.reply)
                : clearLeftover(task);
        String details = reason
                + (cleared ? "；已清除填入微信的内容" : "")
                + "\n回复内容：" + task.reply;
        ReplyNotifier.showError(this, "自动发送失败", details);
        Diagnostics.step(this, "自动发送失败 · " + task.conversation, snapshot(task, reason));
    }

    private void maybeDiag(AutomationCoordinator.Task task, String note) {
        long now = System.currentTimeMillis();
        // 每 1.2s 最多一条进度，避免刷屏。
        if (now - lastDiagAt < 1200) return;
        lastDiagAt = now;
        Diagnostics.step(this, "自动发送进度 · " + task.conversation, snapshot(task, note));
    }

    private String snapshot(AutomationCoordinator.Task task, String reason) {
        return "原因：" + reason
                + "\n阶段：" + stateName(task.state)
                + "　重试：" + task.attempts
                + "\n标题匹配：" + lastTitleMatched
                + "　严格校验：" + AppPreferences.strictChatCheck(this)
                + "\n找到输入框：" + lastInputFound
                + "　找到发送键：" + lastSendFound
                + "\n填字方式：" + (lastFillMethod.isEmpty() ? "（无）" : lastFillMethod)
                + "\n期待的会话名：" + task.conversation
                + "\n窗口：" + (lastRootInfo.isEmpty() ? "（无）" : lastRootInfo)
                + "\n顶部实际文本：" + (lastTopTexts.isEmpty() ? "（无）" : lastTopTexts)
                + (lastNodeDump.isEmpty() ? "" : "\n节点抽样：\n" + lastNodeDump);
    }

    private static String stateName(int state) {
        switch (state) {
            case AutomationCoordinator.STATE_FOCUS: return "聚焦输入框";
            case AutomationCoordinator.STATE_FILL: return "尚未填入文字";
            case AutomationCoordinator.STATE_VERIFY: return "已填字，待点击发送";
            case AutomationCoordinator.STATE_CONFIRM: return "已点击发送，待确认结果";
            default: return String.valueOf(state);
        }
    }

    private boolean clearLeftover(AutomationCoordinator.Task task) {
        if (task.state == AutomationCoordinator.STATE_FOCUS
                || task.state == AutomationCoordinator.STATE_FILL) {
            return false;
        }
        AccessibilityNodeInfo root = wechatRoot();
        if (root == null) return false;
        ChatView view = null;
        try {
            view = locate(root, task.conversation);
            return view.input != null && clearIfOurs(view.input, task.reply);
        } finally {
            if (view != null) recycle(view.input);
            recycle(root);
        }
    }

    private boolean clearIfOurs(AccessibilityNodeInfo input, String reply) {
        return reply.equals(textOf(input)) && setText(input, "");
    }

    private boolean fillInput(AccessibilityNodeInfo input, String value) {
        focusInput(input);

        if (setText(input, value) && value.equals(textOf(input))) {
            lastFillMethod = "SET_TEXT";
            return true;
        }
        if (value.equals(textOf(input))) {
            lastFillMethod = "SET_TEXT(延迟生效)";
            return true;
        }

        if (pasteText(input, value)) {
            lastFillMethod = "PASTE";
            return true;
        }

        // 再点一次输入框后重试 SET_TEXT（部分机型第一次 click 只弹出面板）。
        clickByGesture(input);
        if (setText(input, value)) {
            lastFillMethod = "SET_TEXT(二次)";
            return true;
        }
        if (pasteText(input, value)) {
            lastFillMethod = "PASTE(二次)";
            return true;
        }

        lastFillMethod = "失败 setText支持=" + supportsAction(input,
                AccessibilityNodeInfo.ACTION_SET_TEXT)
                + " paste支持=" + supportsAction(input, AccessibilityNodeInfo.ACTION_PASTE)
                + " editable=" + input.isEditable()
                + " class=" + classNameOf(input);
        return false;
    }

    private void focusInput(AccessibilityNodeInfo input) {
        if (!input.isFocused()) {
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        }
        input.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static boolean setText(AccessibilityNodeInfo input, String value) {
        Bundle arguments = new Bundle();
        arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        return input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
    }

    private boolean pasteText(AccessibilityNodeInfo input, String value) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) return false;

        ClipData previous = null;
        try {
            previous = clipboard.getPrimaryClip();
        } catch (SecurityException ignored) {
            // 部分系统禁止无障碍读剪贴板，仍可写入并粘贴。
        }

        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("wechat-ai-reply", value));
        } catch (SecurityException error) {
            return false;
        }

        focusInput(input);
        String existing = textOf(input);
        if (!existing.isEmpty()) {
            Bundle selection = new Bundle();
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0);
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                    existing.length());
            input.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
        }

        boolean pasted = input.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        // 不立刻还原剪贴板：部分机型粘贴是异步的，马上 clear 会贴空。
        // 延迟还原。
        final ClipData toRestore = previous;
        handler.postDelayed(() -> restoreClipboard(clipboard, toRestore), 1500);
        if (!pasted) return false;
        String after = textOf(input);
        return after.equals(value) || after.contains(value) || after.isEmpty();
        // after 为空也暂当成功，交给 VERIFY 下一轮再读。
    }

    private static void restoreClipboard(ClipboardManager clipboard, ClipData previous) {
        try {
            if (previous != null) {
                clipboard.setPrimaryClip(previous);
            } else if (Build.VERSION.SDK_INT >= 28) {
                clipboard.clearPrimaryClip();
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
            }
        } catch (SecurityException ignored) {
            // 还原失败不影响主流程。
        }
    }

    private AccessibilityNodeInfo wechatRoot() {
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows != null) {
            AccessibilityNodeInfo best = null;
            int bestArea = -1;
            for (AccessibilityWindowInfo window : windows) {
                if (window == null) continue;
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                CharSequence pkg = root.getPackageName();
                if (pkg == null || !WECHAT_PACKAGE.contentEquals(pkg)) {
                    recycle(root);
                    continue;
                }
                Rect bounds = new Rect();
                root.getBoundsInScreen(bounds);
                int area = Math.max(0, bounds.width()) * Math.max(0, bounds.height());
                if (area > bestArea) {
                    recycle(best);
                    best = root;
                    bestArea = area;
                } else {
                    recycle(root);
                }
            }
            if (best != null) return best;
        }

        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null) {
            CharSequence pkg = active.getPackageName();
            if (pkg != null && WECHAT_PACKAGE.contentEquals(pkg)) return active;
            // 有时 active 是微信子窗口但 package 异常，仍尝试使用。
            if (pkg == null || WECHAT_PACKAGE.contentEquals(String.valueOf(pkg))) return active;
            recycle(active);
        }
        return null;
    }

    private String windowSummary() {
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows == null || windows.isEmpty()) return "0";
        StringBuilder sb = new StringBuilder();
        for (AccessibilityWindowInfo w : windows) {
            if (w == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append("t").append(w.getType());
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null) {
                sb.append(':').append(r.getPackageName());
                recycle(r);
            }
        }
        return sb.toString();
    }

    private static String describeRoot(AccessibilityNodeInfo root) {
        Rect b = new Rect();
        root.getBoundsInScreen(b);
        return root.getPackageName() + " " + b.width() + "x" + b.height()
                + " children=" + root.getChildCount();
    }

    private static final class ChatView {
        boolean titleMatched;
        AccessibilityNodeInfo input;
        String topTexts = "";
        String nodeDump = "";
    }

    private ChatView locate(AccessibilityNodeInfo root, String conversation) {
        Rect window = new Rect();
        root.getBoundsInScreen(window);
        int top = window.top;
        int height = window.height() > 0
                ? window.height() : getResources().getDisplayMetrics().heightPixels;
        int titleMaxTop = top + (int) (height * TITLE_MAX_TOP_RATIO);
        int inputMinTop = top + (int) (height * INPUT_MIN_TOP_RATIO);
        boolean collect = Diagnostics.isEnabled(this);
        List<String> samples = collect ? new ArrayList<>() : null;
        List<String> dump = collect ? new ArrayList<>() : null;

        ChatView result = new ChatView();
        AccessibilityNodeInfo fallbackInput = null;
        AccessibilityNodeInfo actionInput = null;
        Rect bounds = new Rect();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.removeFirst();
            boolean keep = false;
            node.getBoundsInScreen(bounds);
            boolean visible = node.isVisibleToUser() && !bounds.isEmpty();
            if (visible && bounds.top <= titleMaxTop) {
                if (!result.titleMatched && matchesLabel(node, conversation)) {
                    result.titleMatched = true;
                }
                if (samples != null && samples.size() < MAX_TOP_TEXT_SAMPLES) {
                    String text = trimmed(node.getText());
                    if (text.isEmpty()) text = trimmed(node.getContentDescription());
                    if (!text.isEmpty() && !samples.contains(text)) samples.add(text);
                }
            }
            if (visible && bounds.top >= inputMinTop && node.isEnabled()) {
                if (result.input == null && node.isEditable()) {
                    result.input = node;
                    keep = true;
                } else if (fallbackInput == null && looksLikeEditClass(node)) {
                    fallbackInput = node;
                    keep = true;
                } else if (actionInput == null && supportsAction(node,
                        AccessibilityNodeInfo.ACTION_SET_TEXT)) {
                    actionInput = node;
                    keep = true;
                }
            }
            if (dump != null && visible && dump.size() < MAX_NODE_DUMP
                    && bounds.top >= inputMinTop) {
                String line = shortNode(node, bounds);
                if (!line.isEmpty()) dump.add(line);
            }
            if (result.titleMatched && result.input != null && samples == null) {
                if (node != root && !keep) recycle(node);
                break;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.addLast(child);
            }
            if (node != root && !keep) recycle(node);
        }
        drain(queue, root);
        if (result.input == null) {
            if (fallbackInput != null) {
                result.input = fallbackInput;
                fallbackInput = null;
            } else if (actionInput != null) {
                result.input = actionInput;
                actionInput = null;
            }
        }
        recycle(fallbackInput);
        recycle(actionInput);
        if (samples != null) result.topTexts = String.join(" | ", samples);
        if (dump != null) result.nodeDump = String.join("\n", dump);
        return result;
    }

    /** 语音模式下没有 EditText，尝试点「切换到键盘」类控件。 */
    private void trySwitchToTextMode(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> matches = new ArrayList<>();
        collectByDesc(root, matches, 6, "键盘", "切换", "文本", "Keyboard");
        for (AccessibilityNodeInfo node : matches) {
            try {
                if (node.isClickable() || (node.getParent() != null)) {
                    clickNode(node);
                    break;
                }
            } finally {
                recycle(node);
            }
        }
    }

    private void collectByDesc(AccessibilityNodeInfo root, List<AccessibilityNodeInfo> out,
                               int limit, String... keys) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty() && out.size() < limit) {
            AccessibilityNodeInfo node = queue.removeFirst();
            boolean keep = false;
            if (node.isVisibleToUser() && node.isEnabled()) {
                String text = trimmed(node.getText()) + " " + trimmed(node.getContentDescription());
                for (String key : keys) {
                    if (text.contains(key)) {
                        out.add(copy(node));
                        keep = true;
                        break;
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.addLast(child);
            }
            if (node != root && !keep) recycle(node);
        }
        drain(queue, root);
    }

    private static String shortNode(AccessibilityNodeInfo node, Rect bounds) {
        String cls = classNameOf(node);
        String text = trimmed(node.getText());
        String desc = trimmed(node.getContentDescription());
        if (text.isEmpty() && desc.isEmpty() && !node.isEditable() && !node.isClickable()) {
            return "";
        }
        return cls + " [" + bounds.left + "," + bounds.top + "-" + bounds.right + ","
                + bounds.bottom + "]"
                + (node.isEditable() ? " edit" : "")
                + (node.isClickable() ? " click" : "")
                + (text.isEmpty() ? "" : " t=\"" + truncate(text, 16) + "\"")
                + (desc.isEmpty() ? "" : " d=\"" + truncate(desc, 16) + "\"");
    }

    private static boolean looksLikeEditClass(AccessibilityNodeInfo node) {
        String name = classNameOf(node);
        return name.contains("EditText") || name.contains("TextField")
                || name.contains("Edit") || name.endsWith("Edit");
    }

    private static boolean supportsAction(AccessibilityNodeInfo node, int action) {
        List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
        if (actions == null) return false;
        for (AccessibilityNodeInfo.AccessibilityAction a : actions) {
            if (a != null && a.getId() == action) return true;
        }
        return (node.getActions() & action) != 0;
    }

    private AccessibilityNodeInfo findSendButton(AccessibilityNodeInfo root,
                                                 AccessibilityNodeInfo input) {
        // 1) 全局按文案找「发送」，限制在窗口下半部分。
        AccessibilityNodeInfo byLabel = findSendByLabel(root);
        if (byLabel != null) return byLabel;

        Rect window = new Rect();
        root.getBoundsInScreen(window);
        int windowHeight = window.height() > 0
                ? window.height() : getResources().getDisplayMetrics().heightPixels;
        int maxContainerHeight = (int) (windowHeight * SEND_CONTAINER_MAX_HEIGHT_RATIO);

        Rect bounds = new Rect();
        AccessibilityNodeInfo container = input.getParent();
        for (int level = 0; container != null && level < SEND_ANCESTOR_LEVELS; level++) {
            container.getBoundsInScreen(bounds);
            if (level > 0 && bounds.height() > maxContainerHeight) break;
            AccessibilityNodeInfo found = findSendIn(container, input);
            AccessibilityNodeInfo parent = container.getParent();
            recycle(container);
            if (found != null) {
                recycle(parent);
                return found;
            }
            container = parent;
        }
        recycle(container);
        return findSendByPosition(root, input);
    }

    private AccessibilityNodeInfo findSendByLabel(AccessibilityNodeInfo root) {
        Rect window = new Rect();
        root.getBoundsInScreen(window);
        int minTop = window.top + (int) (Math.max(window.height(), 1) * 0.45f);
        for (String label : SEND_LABELS) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(label);
            if (nodes == null) continue;
            AccessibilityNodeInfo best = null;
            for (AccessibilityNodeInfo node : nodes) {
                if (node == null) continue;
                Rect b = new Rect();
                node.getBoundsInScreen(b);
                boolean ok = node.isVisibleToUser() && !b.isEmpty() && b.top >= minTop
                        && isSendLabel(node);
                if (ok && best == null) {
                    best = clickableTarget(node);
                }
                if (node != best) recycle(node);
            }
            if (best != null) return best;
        }
        return null;
    }

    private AccessibilityNodeInfo findSendIn(AccessibilityNodeInfo container,
                                             AccessibilityNodeInfo input) {
        AccessibilityNodeInfo result = null;
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(container);
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.removeFirst();
            if (result == null && !node.equals(input) && isSendLabel(node)) {
                result = clickableTarget(node);
            }
            if (result != null) {
                if (node != container) recycle(node);
                break;
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.addLast(child);
            }
            if (node != container) recycle(node);
        }
        drain(queue, container);
        return result;
    }

    private AccessibilityNodeInfo findSendByPosition(AccessibilityNodeInfo root,
                                                     AccessibilityNodeInfo input) {
        Rect inputBounds = new Rect();
        input.getBoundsInScreen(inputBounds);
        if (inputBounds.isEmpty()) return null;

        int inputCenterY = inputBounds.centerY();
        int maxVerticalGap = Math.max(inputBounds.height() * 3, 120);
        AccessibilityNodeInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        Rect bounds = new Rect();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.removeFirst();
            boolean keep = false;
            if (!node.equals(input) && node.isEnabled() && node.isVisibleToUser()) {
                node.getBoundsInScreen(bounds);
                if (!bounds.isEmpty()
                        && bounds.left >= inputBounds.right - 24
                        && Math.abs(bounds.centerY() - inputCenterY) <= maxVerticalGap
                        && bounds.width() > 0 && bounds.width() < inputBounds.width() * 3
                        && bounds.height() < inputBounds.height() * 5) {
                    AccessibilityNodeInfo target = clickableTarget(node);
                    if (target != null) {
                        int score = 0;
                        if (isSendLabel(node) || isSendLabel(target)) score += 1000;
                        score += bounds.left;
                        score -= Math.abs(bounds.centerY() - inputCenterY);
                        if (score > bestScore) {
                            recycle(best);
                            best = target;
                            bestScore = score;
                            keep = target == node;
                        } else {
                            recycle(target);
                        }
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.addLast(child);
            }
            if (node != root && !keep) recycle(node);
        }
        drain(queue, root);
        return best;
    }

    private boolean clickNode(AccessibilityNodeInfo node) {
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        AccessibilityNodeInfo parent = node.getParent();
        if (parent != null) {
            try {
                if (parent.isClickable()
                        && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true;
                }
            } finally {
                recycle(parent);
            }
        }
        return clickByGesture(node);
    }

    private boolean clickByGesture(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) return false;
        float x = bounds.exactCenterX();
        float y = bounds.exactCenterY();
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 60);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(stroke)
                .build();
        return dispatchGesture(gesture, null, null);
    }

    private boolean hasMessageBubble(AccessibilityNodeInfo root, String reply,
                                     AccessibilityNodeInfo input) {
        List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(reply);
        if (matches == null) return false;
        boolean found = false;
        for (AccessibilityNodeInfo node : matches) {
            if (node == null) continue;
            if (!found && !node.equals(input) && reply.equals(trimmed(node.getText()))
                    && node.isVisibleToUser()) {
                found = true;
            }
            recycle(node);
        }
        return found;
    }

    private static AccessibilityNodeInfo clickableTarget(AccessibilityNodeInfo label) {
        if (label.isClickable() && label.isEnabled() && label.isVisibleToUser()) return copy(label);
        AccessibilityNodeInfo parent = label.getParent();
        if (parent == null) return null;
        if (parent.isClickable() && parent.isEnabled() && parent.isVisibleToUser()) return parent;
        AccessibilityNodeInfo grand = parent.getParent();
        recycle(parent);
        if (grand == null) return null;
        if (grand.isClickable() && grand.isEnabled() && grand.isVisibleToUser()) return grand;
        recycle(grand);
        return null;
    }

    private static boolean isSendLabel(AccessibilityNodeInfo node) {
        if (!node.isVisibleToUser() || !node.isEnabled()) return false;
        String text = trimmed(node.getText());
        String description = trimmed(node.getContentDescription());
        if (text.length() > 12 && description.length() > 12) return false;
        for (String label : SEND_LABELS) {
            if (text.contains(label) || description.contains(label)) return true;
        }
        return false;
    }

    private static boolean matchesLabel(AccessibilityNodeInfo node, String conversation) {
        return labelMatches(trimmed(node.getText()), conversation)
                || labelMatches(trimmed(node.getContentDescription()), conversation);
    }

    private static boolean labelMatches(String value, String conversation) {
        if (value.isEmpty() || conversation.isEmpty()) return false;
        if (value.equals(conversation)) return true;
        return value.length() <= conversation.length() + 8 && value.contains(conversation);
    }

    private static String textOf(AccessibilityNodeInfo node) {
        String value = trimmed(node.getText());
        if (value.isEmpty()) return "";
        String hint = trimmed(node.getHintText());
        return value.equals(hint) ? "" : value;
    }

    private static String classNameOf(AccessibilityNodeInfo node) {
        CharSequence c = node.getClassName();
        if (c == null) return "?";
        String s = c.toString();
        int dot = s.lastIndexOf('.');
        return dot >= 0 ? s.substring(dot + 1) : s;
    }

    private static String trimmed(CharSequence value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static void drain(ArrayDeque<AccessibilityNodeInfo> queue, AccessibilityNodeInfo keep) {
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.removeFirst();
            if (node != keep) recycle(node);
        }
    }

    private static AccessibilityNodeInfo copy(AccessibilityNodeInfo node) {
        //noinspection deprecation
        return Build.VERSION.SDK_INT < 33 ? AccessibilityNodeInfo.obtain(node) : node;
    }

    private static void recycle(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < 33) {
            //noinspection deprecation
            node.recycle();
        }
    }
}
