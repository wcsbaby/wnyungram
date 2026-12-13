package org.telegram.messenger;

import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * WNYUN: 远程配置（MTProto 代理 + 官方频道）。
 *
 * App 启动时从 https://tg.wnyun.me/api/config 拉取，后台改配置后所有客户端下次启动自动生效，
 * 无需重新打包 APK。
 *
 * 返回结构：
 * {
 *   "proxy": {"host":"1.2.3.4","port":443,"secret":"dd...","username":"","password":""} | null,
 *   "channel": {"username":"xxx","title":"...","url":"..."} | null
 * }
 */
public final class WnyunRemoteConfig {

    public static final String CONFIG_URL = "https://tg.wnyun.me/api/config";

    /** 频道用户名（不带 @），空表示未配置。 */
    public static volatile String channelUsername = "";
    public static volatile String channelTitle = "";
    /** 是否已从远端成功拉取过。 */
    private static volatile boolean fetched = false;
    private static volatile boolean fetching = false;

    private WnyunRemoteConfig() {
    }

    /** 启动时调用：先立即启用内置代理，再后台拉取远端配置覆盖。 */
    public static void init() {
        // WNYUN: 内置代理优先，保证「装上就有代理」，不依赖网络与后台配置
        applyBuiltinProxyIfNeeded();
        if (fetching) return;
        fetching = true;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                String body = httpGet(CONFIG_URL);
                if (body != null) {
                    apply(body);
                }
            } catch (Throwable t) {
                FileLog.e("WNYUN remote config: " + t);
            } finally {
                fetching = false;
                fetched = true;
            }
        });
    }

    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = null;
        BufferedReader reader = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            if (code != 200) return null;
            reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            return sb.toString();
        } finally {
            if (reader != null) try { reader.close(); } catch (Throwable ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private static void apply(String json) {
        try {
            JSONObject root = new JSONObject(json);

            // ---- 代理 ----
            JSONObject proxy = root.optJSONObject("proxy");
            if (proxy != null) {
                String host = proxy.optString("host", "").trim();
                int port = proxy.optInt("port", 443);
                String secret = proxy.optString("secret", "").trim();
                if (!TextUtils.isEmpty(host) && port > 0) {
                    applyProxy(host, port, secret);
                }
            } else {
                // 远端未配置代理：保持内置代理（不关闭）
                applyBuiltinProxyIfNeeded();
            }

            // ---- 公告 ----
            JSONObject ann = root.optJSONObject("announcement");
            if (ann != null) {
                WnyunAnnouncement.set(
                        ann.optString("id", ""),
                        ann.optString("title", "公告"),
                        ann.optString("content", ""));
            } else {
                WnyunAnnouncement.set("", "", "");
            }

            // ---- 频道 ----
            JSONObject channel = root.optJSONObject("channel");
            if (channel != null) {
                channelUsername = channel.optString("username", "").replace("@", "").trim();
                channelTitle = channel.optString("title", "").trim();
                SharedPreferences prefs = MessagesController.getGlobalMainSettings();
                prefs.edit()
                        .putString("wnyun_channel_username", channelUsername)
                        .putString("wnyun_channel_title", channelTitle)
                        .apply();
            }
        } catch (Throwable t) {
            FileLog.e("WNYUN remote apply: " + t);
        }
    }

    /** 应用内置代理（BuildVars 中的固定配置），保证装完就有代理。 */
    private static void applyBuiltinProxyIfNeeded() {
        if (!BuildVars.WNYUN_PROXY_ENABLED) {
            return;
        }
        if (TextUtils.isEmpty(BuildVars.WNYUN_PROXY_HOST) || BuildVars.WNYUN_PROXY_PORT <= 0) {
            return;
        }
        try {
            android.content.SharedPreferences prefs = MessagesController.getGlobalMainSettings();
            // 已有用户手动设置的代理则尊重用户选择
            if (prefs.getBoolean("proxy_enabled", false) && !prefs.getBoolean("wnyun_proxy_auto", false)) {
                return;
            }
            String current = prefs.getString("proxy_ip", "");
            int curPort = prefs.getInt("proxy_port", 0);
            if (prefs.getBoolean("proxy_enabled", false)
                    && BuildVars.WNYUN_PROXY_HOST.equals(current)
                    && curPort == BuildVars.WNYUN_PROXY_PORT) {
                return; // 已应用，无需重复
            }
            applyProxy(BuildVars.WNYUN_PROXY_HOST, BuildVars.WNYUN_PROXY_PORT, BuildVars.WNYUN_PROXY_SECRET);
            FileLog.d("WNYUN builtin proxy applied");
        } catch (Throwable t) {
            FileLog.e("WNYUN builtin proxy: " + t);
        }
    }

    private static boolean autoProxyApplied() {
        return MessagesController.getGlobalMainSettings().getBoolean("wnyun_proxy_auto", false);
    }

    /** 构造 MTProto 代理并启用（与 ProxyListActivity 中的官方写法一致）。 */
    private static void applyProxy(String host, int port, String secret) {
        try {
            ProxySettings settings = ProxySettings.builder()
                    .setType(ProxySettings.Type.MTPROTO)
                    .setAddress(host)
                    .setPort(port)
                    .setSecret(secret)
                    .setUser("")
                    .setPassword("")
                    .build();
            SharedConfig.ProxyInfo info = new SharedConfig.ProxyInfo(settings);

            SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
            settings.toSharedPreferences(editor);
            editor.putBoolean("proxy_enabled", true);
            editor.putBoolean("wnyun_proxy_auto", true);
            editor.commit();

            SharedConfig.currentProxy = info;
            ConnectionsManager.setProxySettings(true, settings);
            FileLog.d("WNYUN proxy applied: " + host + ":" + port);
        } catch (Throwable t) {
            FileLog.e("WNYUN applyProxy: " + t);
        }
    }

    private static void disableProxy() {
        try {
            SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
            editor.putBoolean("proxy_enabled", false);
            editor.putBoolean("wnyun_proxy_auto", false);
            editor.commit();
            SharedConfig.currentProxy = null;
            ConnectionsManager.setProxySettings(false, null);
            FileLog.d("WNYUN proxy disabled (remote config off)");
        } catch (Throwable t) {
            FileLog.e("WNYUN disableProxy: " + t);
        }
    }
}