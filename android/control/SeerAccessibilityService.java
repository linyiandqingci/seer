package com.seer.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Path;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 手势执行器 + 可靠文本输入。
 *
 * 设计前提：调用方（视觉 Agent）已经拿到了截图坐标，这里只负责"照做"，
 * 不做任何界面理解和判断。所以整个类没有状态，只有动作。
 *
 * 日常不遍历整棵无障碍树；仅在输入文字时对"当前焦点可编辑节点"做
 * ACTION_SET_TEXT / ACTION_PASTE，找不到才做深度受限的浅搜。
 */
public class SeerAccessibilityService extends AccessibilityService {

    /** 双击音量下键停止 Agent。宿主可以换成别的实现。 */
    public interface StopListener {
        void onDoubleVolumeDown();
    }

    public static volatile SeerAccessibilityService instance;
    private static volatile StopListener stopListener;

    private long lastVolumeDownTime = 0L;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static void setStopListener(StopListener l) {
        stopListener = l;
    }

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    /** 不用事件流：本方案靠截图判断界面，事件只会增加噪音和功耗。 */
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { /* no-op */ }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // ---------------- 按键：双击音量下键急停 ----------------

    @Override
    public boolean onKeyEvent(android.view.KeyEvent event) {
        if (event == null
                || event.getKeyCode() != android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || event.getAction() != android.view.KeyEvent.ACTION_DOWN
                || event.getRepeatCount() != 0) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastVolumeDownTime > 0 && now - lastVolumeDownTime <= 1200L) {
            lastVolumeDownTime = 0L;
            StopListener l = stopListener;
            if (l != null) l.onDoubleVolumeDown();
            return true;
        }
        lastVolumeDownTime = now;
        return false;
    }

    // ---------------- 手势 ----------------

    public boolean tap(float x, float y) {
        Path p = new Path();
        p.moveTo(x, y);
        return dispatchGesture(
                new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(p, 0, 80))
                        .build(),
                null, null);
    }

    public boolean swipe(float x, float y, float x2, float y2, long duration) {
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x2, y2);
        return dispatchGesture(
                new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(p, 0, duration))
                        .build(),
                null, null);
    }

    public boolean longPress(float x, float y, long durationMs) {
        Path p = new Path();
        p.moveTo(x, y);
        return dispatchGesture(
                new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(p, 0, durationMs))
                        .build(),
                null, null);
    }

    public boolean back() { return performGlobalAction(GLOBAL_ACTION_BACK); }
    public boolean home() { return performGlobalAction(GLOBAL_ACTION_HOME); }

    // ---------------- 输入文字 ----------------

    /**
     * 可靠输入：剪贴板 + 点击聚焦 + SET_TEXT/PASTE + 必要时长按菜单。
     * 每一步之间同步等待，避免 Agent 下一轮截图时文字还没落进输入框。
     *
     * 这是三级降级链，顺序不能换：
     *   1. SET_TEXT 最干净，但一半的 WebView 输入框不认
     *   2. PASTE 兼容性好一点，但依赖剪贴板被允许读取
     *   3. 长按唤出系统菜单，给模型下一轮点"粘贴"的机会
     */
    public boolean typeText(String text, float x, float y) {
        if (text == null || text.isEmpty() || text.length() > 2000) return false;
        final String payload = text;

        // 1) 写入剪贴板（主线程更稳，部分 ROM 在子线程会静默失败）
        runOnMainSync(new Runnable() {
            @Override public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("seer-agent", payload));
                    }
                } catch (Throwable ignored) {}
            }
        });

        // 2) 短按聚焦输入框。350ms 是实测下限，再快焦点还没切过去
        tap(x, y);
        sleep(350);

        // 3) 首选 SET_TEXT
        if (trySetTextOnFocused(payload)) {
            sleep(200);
            return true;
        }

        // 4) 次选粘贴
        if (tryPasteOnFocused()) {
            sleep(200);
            return true;
        }

        // 5) 兜底：长按唤出菜单
        longPress(x, y, 1100);
        sleep(400);
        if (trySetTextOnFocused(payload) || tryPasteOnFocused()) {
            sleep(200);
            return true;
        }

        // 6) 偏移再长按一次：输入框左上角常压着图标，正好点上去会没反应
        longPress(x + 8, y + 4, 1100);
        sleep(300);
        if (trySetTextOnFocused(payload) || tryPasteOnFocused()) return true;

        // 7) 最后一搏：显式抢焦点后重试
        tap(x, y);
        sleep(280);
        try {
            AccessibilityNodeInfo f = findFocusedEditable();
            if (f != null) {
                try { f.performAction(AccessibilityNodeInfo.ACTION_FOCUS); } catch (Throwable ignored) {}
                f.recycle();
            }
        } catch (Throwable ignored) {}
        sleep(200);
        if (trySetTextOnFocused(payload)) return true;
        sleep(200);
        if (tryPasteOnFocused()) return true;

        longPress(x, y, 1300);
        sleep(400);
        return trySetTextOnFocused(payload) || tryPasteOnFocused();
    }

    /** 仅把剪贴板内容粘到 (x,y) 的焦点处 */
    public boolean pasteAt(float x, float y) {
        tap(x, y);
        sleep(300);
        if (tryPasteOnFocused()) return true;
        longPress(x, y, 1100);
        sleep(350);
        return tryPasteOnFocused();
    }

    // ---------------- 内部 ----------------

    private boolean trySetTextOnFocused(String text) {
        try {
            AccessibilityNodeInfo focused = findFocusedEditable();
            if (focused == null) return false;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            boolean ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            focused.recycle();
            return ok;
        } catch (Throwable e) {
            return false;
        }
    }

    private boolean tryPasteOnFocused() {
        try {
            AccessibilityNodeInfo focused = findFocusedEditable();
            if (focused == null) return false;
            boolean ok = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            focused.recycle();
            return ok;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 只找当前焦点可编辑节点，不扫全树业务内容 */
    private AccessibilityNodeInfo findFocusedEditable() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        try {
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused != null) {
                if (focused.isEditable() || focused.isFocusable()) {
                    return focused;
                }
                focused.recycle();
            }
            focused = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            if (focused != null) {
                if (focused.isEditable()) return focused;
                focused.recycle();
            }
            // 浅层搜索：限制 12 层，避免在大列表里扫上万节点
            return findEditableLimited(root, 0, 12);
        } finally {
            try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    private AccessibilityNodeInfo findEditableLimited(AccessibilityNodeInfo node, int depth, int maxDepth) {
        if (node == null || depth > maxDepth) return null;
        try {
            if (node.isEditable()) {
                // 返回副本，由调用方 recycle
                return AccessibilityNodeInfo.obtain(node);
            }
            int n = node.getChildCount();
            for (int i = 0; i < n; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) continue;
                AccessibilityNodeInfo found = findEditableLimited(child, depth + 1, maxDepth);
                child.recycle();
                if (found != null) return found;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 在主线程执行并等待完成，带 1.5s 超时，避免主线程卡住导致死等 */
    private void runOnMainSync(final Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
            return;
        }
        final Object lock = new Object();
        final boolean[] done = {false};
        mainHandler.post(new Runnable() {
            @Override public void run() {
                try { r.run(); }
                finally {
                    synchronized (lock) {
                        done[0] = true;
                        lock.notifyAll();
                    }
                }
            }
        });
        synchronized (lock) {
            long deadline = SystemClock.uptimeMillis() + 1500;
            while (!done[0]) {
                long wait = deadline - SystemClock.uptimeMillis();
                if (wait <= 0) break;
                try { lock.wait(wait); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
