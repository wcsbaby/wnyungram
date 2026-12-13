package org.telegram.messenger;

import android.net.Uri;
import android.text.TextUtils;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;
import org.telegram.ui.Components.Bulletin;

/**
 * WNYUN: 「点链接直连代理」。
 *
 * 支持在客户端内点击任意形如：
 *   tg://proxy?server=xx&port=443&secret=dd...
 *   https://t.me/proxy?server=xx&port=443&secret=dd...
 *   https://tg.wnyun.me/p?server=xx&port=443&secret=dd...
 * 的链接后**立即启用该代理**（不再需要二次确认、也不需要后台分发配置）。
 *
 * 处理顺序：解析 → 写入代理列表 → 设为当前 → 启用 → 提示。
 */
public final class WnyunProxyConnect {

    private WnyunProxyConnect() {
    }

    /**
     * 若 url 是代理链接则直接连接。
     *
     * @return true 表示已识别为代理链接并处理（调用方应中断后续链接处理）
     */
    public static boolean handleIfProxyLink(String url) {
        if (TextUtils.isEmpty(url)) {
            return false;
        }
        ProxySettings settings = parse(url);
        if (settings == null || !settings.isValid()) {
            return false;
        }
        return connect(settings);
    }

    /** 尝试解析（不连接），用于 UI 预判。 */
    public static ProxySettings parse(String url) {
        try {
            String lower = url.toLowerCase();
            if (!(lower.startsWith("tg://proxy") || lower.startsWith("tg:proxy")
                    || lower.startsWith("tg://socks") || lower.startsWith("tg:socks")
                    || lower.startsWith("tg://webproxy") || lower.startsWith("tg:webproxy")
                    || lower.contains("t.me/proxy") || lower.contains("t.me/socks")
                    || lower.contains("/p?server=") || lower.contains("/proxy?server="))) {
                return null;
            }
            return ProxySettings.fromUri(Uri.parse(url));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 直接启用代理（复用官方 ProxyListActivity / showProxyAlert 的启用逻辑）。 */
    public static boolean connect(ProxySettings settings) {
        if (settings == null || !settings.isValid()) {
            return false;
        }
        try {
            android.content.SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
            editor.putBoolean("proxy_enabled", true);
            settings.toSharedPreferences(editor);
            editor.commit();

            SharedConfig.ProxyInfo info = new SharedConfig.ProxyInfo(settings);
            SharedConfig.currentProxy = SharedConfig.addProxy(info);
            ConnectionsManager.setProxySettings(true, settings);

            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
            NotificationCenter.getGlobalInstance().postNotificationName(
                    NotificationCenter.showBulletin, Bulletin.TYPE_SUCCESS,
                    "代理已连接：" + settings.getAddress() + ":" + settings.getPort());
            FileLog.d("WNYUN proxy connected from link: " + settings.getAddress() + ":" + settings.getPort());
            return true;
        } catch (Throwable t) {
            FileLog.e("WNYUN proxy connect failed: " + t);
            return false;
        }
    }
}