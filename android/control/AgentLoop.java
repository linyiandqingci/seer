package com.seer.agent;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.util.Base64;
import android.util.DisplayMetrics;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 视觉 Agent 的主循环：截图 → 模型给动作 → 执行 → 等界面稳定 → 再截图。
 *
 * 三个关键点，都在下面的代码里：
 *   1. 截图宽度要按 rowStride 修正，否则会斜切（copyPixelsFromBuffer 的经典坑）
 *   2. 模型输出归一化坐标 0-1000，不输出像素，避免不同分辨率下算错
 *   3. 手势坐标和截图坐标是两套，必须换算，见 exec()
 *
 * 这是从生产代码里抽出来的可读版本，去掉了宿主 UI 和业务判断。
 */
public final class AgentLoop {

    public interface Listener {
        void onStep(int index, String action, String reason);
        void onImage(String base64Jpeg);
        void onFinish(String summary);
        void onError(String message);
    }

    /** 单次任务最多走多少步，防止死循环烧额度 */
    private static final int MAX_STEPS = 40;
    /** 每步之间的固定等待：让动画、网络请求、页面跳转完成 */
    private static final long STEP_DELAY_MS = 700;

    private final Activity host;
    private final String apiKey;
    private final String endpoint;
    private final String model;
    private final Listener listener;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader reader;

    private int screenW, screenH, density;
    private int lastCaptureW, lastCaptureH;
    private volatile boolean stopRequested;

    public AgentLoop(Activity host, String endpoint, String apiKey, String model, Listener l) {
        this.host = host;
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.model = model;
        this.listener = l;
    }

    // ---------------- 屏幕捕获 ----------------

    /** 必须在 Activity.onActivityResult 里把 MediaProjection 交进来 */
    public void attachProjection(MediaProjection p) {
        this.projection = p;
        DisplayMetrics dm = new DisplayMetrics();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            host.getDisplay().getRealMetrics(dm);
        } else {
            host.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        }
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        density = dm.densityDpi;

        // 2 个缓冲够用：一个正在被读，一个在等下一帧
        reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2);
        virtualDisplay = projection.createVirtualDisplay(
                "seer-agent", screenW, screenH, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, null);
    }

    public void release() {
        stopRequested = true;
        if (virtualDisplay != null) { try { virtualDisplay.release(); } catch (Throwable ignored) {} }
        if (reader != null) { try { reader.close(); } catch (Throwable ignored) {} }
        if (projection != null) { try { projection.stop(); } catch (Throwable ignored) {} }
    }

    /**
     * 抓一帧并压成 JPEG。
     *
     * 缓冲区第一行的实际跨度是 rowStride，而不是 width * pixelStride，
     * 多出来的 rowPadding 如果被忽略，画面会每行错开一点，看起来像"斜切"或"重影"。
     * 这是 ImageReader 最常见的坑，而且只在某些 GPU 上出现，很难复现。
     */
    private String captureJpeg() throws Exception {
        if (reader == null) return null;
        Image image = null;
        for (int i = 0; i < 15 && image == null && !stopRequested; i++) {
            image = reader.acquireLatestImage();
            if (image == null) Thread.sleep(100);
        }
        if (image == null) return null;
        try {
            int imgW = image.getWidth();
            int imgH = image.getHeight();
            if (imgW <= 0 || imgH <= 0) return null;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            buffer.rewind();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * imgW;

            int bmpW = imgW + Math.max(0, rowPadding) / Math.max(1, pixelStride);
            Bitmap padded = Bitmap.createBitmap(bmpW, imgH, Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(buffer);

            // 裁掉右侧的 padding，只留真实画面
            Bitmap real = Bitmap.createBitmap(padded, 0, 0, imgW, imgH);
            lastCaptureW = imgW;
            lastCaptureH = imgH;

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            // 65 是画质和体积的平衡点：1080p 截图约 200KB，模型看不清文字时可以提到 80
            real.compress(Bitmap.CompressFormat.JPEG, 65, out);

            padded.recycle();
            real.recycle();
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } finally {
            // 不 close 会耗尽缓冲，第 3 次截图开始永久阻塞
            image.close();
        }
    }

    // ---------------- 主循环 ----------------

    public void run(final String task) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    loop(task);
                } catch (Throwable e) {
                    if (listener != null) listener.onError(String.valueOf(e.getMessage()));
                } finally {
                    release();
                }
            }
        }, "seer-agent").start();
    }

    private void loop(String task) throws Exception {
        // 启动缓冲：刚拉起投屏时画面还停在旧界面，立刻截图会让模型误判
        Thread.sleep(1200);

        String previous = "";
        for (int step = 0; step < MAX_STEPS && !stopRequested; step++) {
            String jpeg = captureJpeg();
            if (jpeg == null) {
                Thread.sleep(500);
                continue;
            }
            if (listener != null) listener.onImage(jpeg);

            JSONObject action = callModel(task, previous, jpeg);
            String name = action.optString("action", "");
            String reason = action.optString("reason", "");
            if (listener != null) listener.onStep(step, name, reason);

            if ("finish".equals(name)) {
                if (listener != null) listener.onFinish(reason);
                return;
            }
            if ("stop".equals(name)) {
                if (listener != null) listener.onFinish("已停止：" + reason);
                return;
            }

            exec(action);
            previous = "上一步：" + name + "（" + reason + "），请检查截图确认是否生效。";

            // swipe / long_press 需要更长恢复时间
            long delay = Math.max(STEP_DELAY_MS, action.optInt("wait_ms", 0));
            Thread.sleep(delay);
        }
        if (listener != null) listener.onFinish("达到步数上限，任务未完成");
    }

    // ---------------- 动作执行 ----------------

    /**
     * 坐标换算：模型给的是 0-1000 的归一化值，相对"这一张截图"。
     *
     * 截图尺寸（lastCaptureW/H）和手势尺寸（当前真实分辨率）不一定相同：
     * 转屏、分屏、折叠屏展开都会让两者错开。所以要做两次缩放：
     *   归一化 → 截图像素 → 手势像素
     * 少了任何一步，换台机器就会整体点偏。
     */
    private void exec(JSONObject d) {
        SeerAccessibilityService s = SeerAccessibilityService.instance;
        if (s == null) return;

        DisplayMetrics dm = new DisplayMetrics();
        try {
            host.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        } catch (Throwable ignored) {}
        int gestureW = dm.widthPixels > 0 ? dm.widthPixels : screenW;
        int gestureH = dm.heightPixels > 0 ? dm.heightPixels : screenH;

        int capW = lastCaptureW > 0 ? lastCaptureW : gestureW;
        int capH = lastCaptureH > 0 ? lastCaptureH : gestureH;

        int x  = toGesture(d.optInt("x", 500), capW, gestureW);
        int y  = toGesture(d.optInt("y", 500), capH, gestureH);
        int x2 = toGesture(d.optInt("x2", 500), capW, gestureW);
        int y2 = toGesture(d.optInt("y2", 500), capH, gestureH);

        switch (d.optString("action", "")) {
            case "tap":
                s.tap(x, y);
                break;
            case "long_press":
                s.longPress(x, y, clamp(d.optInt("duration_ms", 900), 500, 2000));
                break;
            case "swipe":
                s.swipe(x, y, x2, y2, clamp(d.optInt("duration_ms", 450), 250, 1000));
                break;
            case "type": {
                String text = d.optString("text", "");
                if (!text.isEmpty() && text.length() <= 2000) s.typeText(text, x, y);
                break;
            }
            case "paste":
                s.pasteAt(x, y);
                break;
            case "back":
                s.back();
                break;
            case "home":
                s.home();
                break;
            case "wait":
            default:
                break;
        }
    }

    /** 归一化 0-1000 → 手势坐标 */
    private static int toGesture(int normalized, int capSide, int gestureSide) {
        int px = clamp(Math.round(normalized * capSide / 1000f), 0, Math.max(0, capSide - 1));
        return clamp(Math.round(px * (gestureSide / (float) Math.max(1, capSide))), 0, Math.max(0, gestureSide - 1));
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ---------------- 模型调用 ----------------

    /**
     * 要求模型只输出一个 JSON，坐标用 0-1000 归一化。
     * 生产环境里用的是 stream=true，边生成边把 reasoning 显示给用户看，
     * 这里为了可读改成一次性返回，协议完全一样。
     */
    private JSONObject callModel(String task, String previous, String jpegBase64) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("temperature", 0.1);
        body.put("max_tokens", 900);

        JSONArray messages = new JSONArray();

        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content",
                "你是 Android 手机视觉操作规划器。每轮只看一张截图，只输出一个动作。\n"
              + "严格闭环：观察 → 一个动作 → 等界面稳定 → 重新截图验证。不要假设上一动作成功了。\n"
              + "只输出一个 JSON 对象，不要 Markdown，不要解释。格式：\n"
              + "{\"action\":\"tap|long_press|swipe|type|paste|back|home|wait|finish|stop\","
              + "\"x\":500,\"y\":500,\"x2\":500,\"y2\":500,\"text\":\"\",\"wait_ms\":400,\"reason\":\"简短理由\"}\n"
              + "坐标是当前截图的归一化值 0-1000，左上角 (0,0)，右下角 (1000,1000)。\n"
              + "手机可能横屏：以当前截图的宽高方向为准，不要假设永远竖屏。\n"
              + "先找到目标控件的实际边界再算中心点，不要凭文字描述猜坐标。\n"
              + "误入其他页面或弹出意外窗口时，先 back 恢复，不要直接 stop。\n"
              + "只有截图明确证明任务完成，才能 finish。");
        messages.put(sys);

        JSONObject user = new JSONObject();
        user.put("role", "user");
        JSONArray content = new JSONArray();

        JSONObject txt = new JSONObject();
        txt.put("type", "text");
        txt.put("text", "用户任务：" + task + "\n" + previous + "\n请看截图，给出下一步动作。");
        content.put(txt);

        JSONObject img = new JSONObject();
        img.put("type", "image_url");
        JSONObject url = new JSONObject();
        url.put("url", "data:image/jpeg;base64," + jpegBase64);
        img.put("image_url", url);
        content.put(img);

        user.put("content", content);
        messages.put(user);
        body.put("messages", messages);

        HttpURLConnection c = (HttpURLConnection) new URL(endpoint).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(20000);
            c.setReadTimeout(90000);
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer " + apiKey);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.close();

            int code = c.getResponseCode();
            InputStream in = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
            if (in == null) throw new Exception("HTTP " + code);

            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();

            if (code < 200 || code >= 300) {
                throw new Exception("模型返回 HTTP " + code + "：" + sb);
            }

            JSONObject packet = new JSONObject(sb.toString());
            String text = packet.getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .optString("content", "");

            // 模型偶尔会套一层 ```json，剥掉再解析
            String parsed = text.trim()
                    .replaceAll("^```(?:json)?\\s*", "")
                    .replaceAll("\\s*```$", "");
            int a = parsed.indexOf('{');
            int b = parsed.lastIndexOf('}');
            if (a < 0 || b < a) throw new Exception("模型没有返回 JSON：" + parsed);
            return new JSONObject(parsed.substring(a, b + 1));
        } finally {
            c.disconnect();
        }
    }
}
