package com.seer.cloudbuild;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * 云构建客户端：提交 → 轮询 → 回传下载链接。
 *
 * 与宿主解耦，只依赖三个接口：
 *   TokenProvider  拿登录态
 *   DownloadHandler 拿到成品 APK 后交给宿主处理（安装页 / 通知 / 直接下载）
 *   Listener       进度回调（排队位次、百分比、错误）
 *
 * 服务器地址改成你自己的。协议说明见 README。
 */
public final class CloudBuildApi {

    /** 你的构建服务地址，例如 https://build.example.com/build_api.php */
    public static final String API = "https://build.example.com/build_api.php";

    /** 一次构建扣多少（小鱼干/积分，随便你怎么叫） */
    public static final int COST = 500;

    public interface TokenProvider {
        /** 未登录返回 null 或空串 */
        String getToken();
    }

    public interface DownloadHandler {
        /** 构建完成。url 是 APK 直链，宿主自己决定怎么下、怎么装 */
        void onApkReady(String job, String name, String pkg, String url);
        /** 构建失败或超时 */
        void onBuildFailed(String job, String reason);
    }

    public interface Listener {
        /** 排队中：position 从 1 开始，ahead 是前面还有几个 */
        void onQueued(int position, int ahead, int etaSeconds);
        /** 构建中：percent 是拟合值，不是真实进度 */
        void onBuilding(int percent, int elapsedSeconds);
        /** 余额不足，宿主可以弹「看广告补给」 */
        void onNotEnoughFish(int balance);
    }

    private static final int POLL_INTERVAL_MS = 4000;
    private static final int MAX_POLLS = 900;      // 约 1 小时
    private static final int MAX_NET_FAILS = 20;   // 连续失败 80 秒才放弃

    private static final ArrayDeque<Task> QUEUE = new ArrayDeque<>();
    private static volatile boolean workerRunning;

    private static final class Task {
        final String job, name, pkg;
        final DownloadHandler handler;
        Task(String job, String name, String pkg, DownloadHandler h) {
            this.job = job; this.name = name; this.pkg = pkg; this.handler = h;
        }
    }

    private CloudBuildApi() {}

    // ---------------- 提交 ----------------

    /**
     * 提交构建。同步请求，约 1–2 秒，**不要在 UI 线程调用**。
     *
     * @param sourceUrl 非空则按源码构建；给的是源码链接却拿不到时必须报错，
     *                  绝不静默降级成模板，否则用户以为在编译自己的项目
     */
    public static JSONObject submit(TokenProvider tokens, String deviceId, Listener listener,
                                    String name, String pkg, String text, String sourceUrl) {
        JSONObject out = new JSONObject();
        try {
            String token = tokens == null ? null : tokens.getToken();
            if (token == null || token.isEmpty()) {
                out.put("success", false);
                out.put("code", "LOGIN");
                out.put("error", "请先登录");
                return out;
            }

            String src = sourceUrl == null ? "" : sourceUrl.trim();
            boolean sourceMode = !src.isEmpty();
            if (sourceMode && !src.startsWith("https://")) {
                out.put("success", false);
                out.put("error", "源码链接必须是 https 直链");
                return out;
            }

            JSONObject body = new JSONObject();
            body.put("token", token);
            body.put("device", deviceId == null ? "" : deviceId);
            body.put("mode", sourceMode ? "source" : "config");
            if (sourceMode) body.put("url", src);

            JSONObject cfg = new JSONObject();
            cfg.put("name", name);
            cfg.put("text", text);
            cfg.put("package", pkg);
            body.put("config", cfg);

            JSONObject res = request(API + "?action=build", body.toString(), token);
            if (res.optBoolean("ok", false)) {
                int pos = res.optInt("position", 1);
                int ahead = res.optInt("ahead", 0);
                int eta = res.optInt("eta", 165);
                boolean queued = res.optBoolean("queued", false);

                out.put("success", true);
                out.put("job", res.optString("job", ""));
                out.put("queued", queued);
                out.put("position", pos);
                out.put("ahead", ahead);
                out.put("eta_seconds", eta);
                out.put("balance", res.optInt("balance", -1));

                if (listener != null) {
                    if (queued) listener.onQueued(pos, ahead, eta);
                    else listener.onBuilding(1, 0);
                }
            } else {
                String code = res.optString("code", "");
                out.put("success", false);
                out.put("code", code);
                out.put("error", res.optString("error", "提交失败"));
                if ("NO_FISH".equals(code) && listener != null) {
                    listener.onNotEnoughFish(res.optInt("balance", -1));
                }
            }
        } catch (Exception e) {
            try {
                out.put("success", false);
                out.put("error", "网络错误：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    // ---------------- 轮询 ----------------

    /**
     * 排队等待构建完成。同一时间只跑一个任务，后来的先入队。
     *
     * 为什么要客户端排队：GitHub 免费账户的并发构建有限，第三个任务会被
     * 直接取消而不是排队。与其让用户看到"构建消失"，不如先在本地等着。
     */
    public static void watch(String job, String name, String pkg,
                             DownloadHandler handler, Listener listener) {
        if (job == null || job.isEmpty()) return;
        synchronized (QUEUE) {
            QUEUE.addLast(new Task(job, name, pkg, handler));
            if (workerRunning) return;
            workerRunning = true;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    Task t;
                    synchronized (QUEUE) {
                        t = QUEUE.pollFirst();
                        if (t == null) { workerRunning = false; return; }
                    }
                    runOne(t, listener);
                }
            }
        }, "cloud-build-queue").start();
    }

    private static void runOne(Task t, Listener listener) {
        long start = System.currentTimeMillis();
        int netFails = 0;

        for (int i = 0; i < MAX_POLLS; i++) {
            try { Thread.sleep(POLL_INTERVAL_MS); }
            catch (InterruptedException e) { return; }

            JSONObject st = status(t.job);
            String s = st.optString("status", "");

            if ("failed".equals(s)) {
                if (t.handler != null) {
                    t.handler.onBuildFailed(t.job, st.optString("error", "构建失败"));
                }
                return;
            }

            if (!st.optBoolean("success", false)) {
                if (++netFails >= MAX_NET_FAILS) {
                    if (t.handler != null) t.handler.onBuildFailed(t.job, "查询超时，请稍后查看");
                    return;
                }
                continue;
            }
            netFails = 0;

            if ("done".equals(s)) {
                if (t.handler != null) {
                    t.handler.onApkReady(t.job, t.name, t.pkg, st.optString("download_url", ""));
                }
                return;
            }

            if ("queued".equals(s)) {
                if (listener != null) {
                    listener.onQueued(st.optInt("position", 0),
                            st.optInt("ahead", 0),
                            st.optInt("eta_seconds", 160));
                }
                continue;
            }

            // building：用经过时间拟合一个百分比（GitHub 不给真实进度）
            long elapsed = st.optLong("elapsed", (System.currentTimeMillis() - start) / 1000);
            int pct;
            if (elapsed < 15) pct = 20;
            else if (elapsed < 150) pct = 20 + (int) ((elapsed - 15) * 70 / 135);
            else pct = 92;
            if (listener != null) listener.onBuilding(pct, (int) elapsed);
        }

        if (t.handler != null) t.handler.onBuildFailed(t.job, "超过等待上限");
    }

    /** 单次状态查询，同步，需要自己放到后台线程 */
    public static JSONObject status(String job) {
        JSONObject out = new JSONObject();
        try {
            JSONObject res = request(API + "?action=status&job=" + URLEncoder.encode(job, "UTF-8"), null, null);
            String s = res.optString("status", "");
            out.put("success", true);
            out.put("status", s);

            JSONObject q = res.optJSONObject("queue");
            if (q != null) {
                out.put("position", q.optInt("position", 0));
                out.put("ahead", q.optInt("ahead", 0));
                out.put("eta_seconds", q.optInt("eta", 0));
            }
            if ("done".equals(s)) {
                out.put("download_url", res.optString("url", ""));
            } else if ("failed".equals(s)) {
                out.put("success", false);
                out.put("error", res.optString("error", "构建失败"));
            } else if ("building".equals(s)) {
                out.put("elapsed", res.optInt("elapsed", 0));
            }
        } catch (Exception e) {
            try {
                out.put("success", false);
                out.put("error", "查询失败：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    // ---------------- 源码上传 ----------------

    /**
     * 上传本地源码 ZIP。服务端只做内存中转到 GitHub Release，不落磁盘。
     *
     * 限制 10MB 是为了让虚拟主机扛得住——一个没清 build/ 目录的 Android 工程
     * 打出来可能 80MB，传上去必然超时。
     */
    public static JSONObject uploadSource(TokenProvider tokens, String filePath) {
        JSONObject out = new JSONObject();
        File f = new File(filePath == null ? "" : filePath.trim());
        HttpURLConnection conn = null;
        try {
            if (!f.isFile()) throw new Exception("找不到文件：" + filePath);
            if (f.length() > 10L * 1024 * 1024) {
                throw new Exception("源码包超过 10MB，先删掉 build/ 和 .gradle/ 目录再打包");
            }
            String token = tokens == null ? null : tokens.getToken();
            if (token == null || token.isEmpty()) throw new Exception("请先登录");

            String enc = URLEncoder.encode(f.getName(), "UTF-8");
            conn = (HttpURLConnection) new URL(API + "?action=upload_source&name=" + enc).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(180000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/zip");
            conn.setRequestProperty("X-Seer-Token", token);
            conn.setFixedLengthStreamingMode((int) f.length());

            OutputStream os = conn.getOutputStream();
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Throwable ignored) {}
                try { os.close(); } catch (Throwable ignored) {}
            }

            int code = conn.getResponseCode();
            InputStream ris = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (ris == null) throw new Exception("HTTP " + code);
            JSONObject res = new JSONObject(readAll(ris));
            if (!res.optBoolean("ok", false)) {
                throw new Exception(res.optString("error", "上传失败"));
            }
            out.put("success", true);
            out.put("url", res.optString("url", ""));
            out.put("size", res.optLong("size", f.length()));
        } catch (Exception e) {
            try {
                out.put("success", false);
                out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } catch (Exception ignored) {}
        } finally {
            if (conn != null) conn.disconnect();
        }
        return out;
    }

    // ---------------- 内部 ----------------

    private static String readAll(InputStream is) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString().trim();
    }

    private static JSONObject request(String url, String body, String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            // 所有请求头必须在 getOutputStream() 之前设置，否则部分实现会抛 IllegalStateException
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(40000);
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("X-Seer-Token", token);
            }
            if (body != null) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.close();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (is == null) throw new Exception("HTTP " + code);
            String raw = readAll(is);
            if (raw.isEmpty()) throw new Exception("服务器返回为空(HTTP " + code + ")");
            return new JSONObject(raw);
        } finally {
            conn.disconnect();
        }
    }
}
