package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.LoginActivity;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;

/**
 * WNYUN: 内部账号（小范围共用）。
 *
 * 流程：客户端生成设备指纹 → 用户点「申请使用」→ 后台审批 → 通过后客户端拉取
 * dcId + auth_key → 注入 tgnet 登录。
 *
 * 撤销：每次启动查询状态，若已撤销/停用则自动退出该账号回登录页。
 */
public final class WnyunInternal {

    private static final String BASE = "https://tg.wnyun.me";
    private static final String PREFS = "wnyun_internal";
    private static volatile String cachedDeviceId;

    private WnyunInternal() {
    }

    /** 稳定设备指纹：WNY-XXXXXXXX（基于 ANDROID_ID + 包名） */
    public static String deviceId(Context context) {
        if (cachedDeviceId != null) return cachedDeviceId;
        try {
            String androidId = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (androidId == null) androidId = "";
            String raw = androidId + "|" + context.getPackageName() + "|wnyun";
            byte[] sha = MessageDigest.getInstance("SHA-1").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("WNY-");
            for (int i = 0; i < 5; i++) {
                sb.append(String.format("%02X", sha[i]));
            }
            cachedDeviceId = sb.toString();
        } catch (Throwable t) {
            cachedDeviceId = "WNY-UNKNOWN";
        }
        return cachedDeviceId;
    }

    /* ---------------- 网络 ---------------- */

    private static String http(String url, String postBody) {
        HttpURLConnection conn = null;
        BufferedReader reader = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Accept", "application/json");
            if (postBody != null) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(postBody.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } finally {
                    os.close();
                }
            }
            if (conn.getResponseCode() != 200) return null;
            reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            return sb.toString();
        } catch (Throwable t) {
            FileLog.e("WNYUN internal http: " + t);
            return null;
        } finally {
            if (reader != null) try { reader.close(); } catch (Throwable ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    /** 查询本机状态。返回 JSON 对象，失败返回 null。 */
    public static JSONObject status(Context context) {
        try {
            String body = http(BASE + "/api/internal/status?deviceId=" + deviceId(context), null);
            if (body == null) return null;
            return new JSONObject(body);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 后台已开启的账号列表（供用户选择申请哪个）。 */
    public static JSONObject accountList(Context context) {
        try {
            String body = http(BASE + "/api/internal/apply", "{\"listOnly\":true,\"deviceId\":\""
                    + deviceId(context) + "\"}");
            return body == null ? null : new JSONObject(body);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 提交申请。返回结果字符串。 */
    public static String apply(Context context, String accountId) {
        try {
            JSONObject body = new JSONObject();
            body.put("deviceId", deviceId(context));
            body.put("accountId", accountId == null ? "" : accountId);
            body.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            String resp = http(BASE + "/api/internal/apply", body.toString());
            if (resp == null) return "申请失败：网络错误";
            JSONObject o = new JSONObject(resp);
            if (o.has("error")) return "申请失败：" + o.optString("error");
            String st = o.optString("status", "");
            return "approved".equals(st) ? "已授权，可直接登录" : "申请已提交，等待管理员审批";
        } catch (Throwable t) {
            return "申请异常：" + t.getClass().getSimpleName();
        }
    }

    /**
     * 退出登录。内部账号只在本地退出（performLogout(2)），不向服务器发 auth.logOut，
     * 否则共享的授权 key 会被服务器作废，导致之后再也登不上。
     */
    public static void logout(android.content.Context context, int account) {
        boolean internal = !TextUtils.isEmpty(getLoggedAccount(context));
        if (internal) {
            clearLoggedMark(context);
            MessagesController.getInstance(account).performLogout(2);
            FileLog.d("WNYUN internal logout (local only, key preserved)");
        } else {
            MessagesController.getInstance(account).performLogout(1);
        }
    }

    /** 当前登录账号是否为内部账号。 */
    public static boolean isInternal(android.content.Context context) {
        try {
            return context != null && !TextUtils.isEmpty(getLoggedAccount(context));
        } catch (Throwable t) {
            return false;
        }
    }

    /** 内部账号禁止修改时的统一弹框。 */
    public static void showBlockedDialog(android.content.Context context) {
        if (context == null) {
            return;
        }
        try {
            new org.telegram.ui.ActionBar.AlertDialog.Builder(context)
                    .setTitle("提示")
                    .setMessage("使用内部账号禁止更改")
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable t) {
            FileLog.e("WNYUN blocked dialog: " + t);
        }
    }

    /** 记录已登录的内部账号（用于检测撤销）。 */
    public static void markLoggedIn(Context context, String accountId, String accountName) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putString("logged_account", accountId)
                .putString("logged_name", accountName)
                .apply();
    }

    public static void clearLoggedMark(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("logged_account").remove("logged_name").apply();
    }

    public static String getLoggedAccount(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString("logged_account", "");
    }

    /**
     * 启动时调用：若本机曾登录内部账号、但现在已被撤销/停用 → 退出该账号。
     */
    public static void checkRevokedOnStartup(Context context) {
        final String logged = getLoggedAccount(context);
        if (TextUtils.isEmpty(logged)) return;
        Utilities.globalQueue.postRunnable(() -> {
            JSONObject st = status(context);
            if (st == null) return; // 网络问题，保持现状
            String s = st.optString("status", "");
            if ("approved".equals(s)) return;
            // 已撤销 / 被拒 / 不存在 → 强制退出
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    FileLog.d("WNYUN internal revoked, logging out");
                    final int account = UserConfig.selectedAccount;
                    if (MessagesController.getInstance(account).getUserConfig().isClientActivated()) {
                        MessagesController.getInstance(account).performLogout(2);
                    }
                    clearLoggedMark(context);
                } catch (Throwable t) {
                    FileLog.e("WNYUN revoke logout: " + t);
                }
            });
        });
    }

    /* ---------------- 登录 ---------------- */

    /**
     * 使用后台下发的 dcId + auth_key 注入并登录。
     */
    public static void login(LoginActivity activity) {
        final Context context = activity.getContext();
        Utilities.globalQueue.postRunnable(() -> {
            JSONObject st = status(context);
            if (st == null) {
                ui(activity, "获取状态失败，请检查网络", false);
                return;
            }
            final String status = st.optString("status", "");
            final String note = st.optString("note", "");
            if (!"approved".equals(status)) {
                ui(activity, statusHint(status, note), false);
                return;
            }
            final int dcId = st.optInt("dcId", 2);
            final String hex = st.optString("authKeyHex", "");
            final String accName = st.optString("accountName", "内部账号");
            final String accId = st.optString("accountId", "");
            if (hex.length() != 512) {
                ui(activity, "后台未配置有效的 auth_key", false);
                return;
            }
            final byte[] key = new byte[256];
            try {
                for (int i = 0; i < 256; i++) {
                    key[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
                }
            } catch (Throwable t) {
                ui(activity, "auth_key 格式错误", false);
                return;
            }

            final int account = UserConfig.selectedAccount;
            final ConnectionsManager cm = ConnectionsManager.getInstance(account);
            final long keyId = computeAuthKeyId(key);

            AndroidUtilities.runOnUIThread(() -> {
                try {
                    cm.setAuthKey(dcId, key, keyId);
                    cm.resumeNetworkMaybe();
                    markLoggedIn(context, accId, accName);
                } catch (Throwable t) {
                    FileLog.e("WNYUN internal inject: " + t);
                }
            });

            // 等注入任务落盘后再发请求（注入是异步 scheduleTask，立即发请求会拿不到 key）
            final org.json.JSONObject stFinal = st;
            final String accNameFinal = accName;
            AndroidUtilities.runOnUIThread(() -> fetchSelfWithRetry(activity, cm, 0, stFinal, accNameFinal), 1200);
        });
    }

    /** 取回自身账号信息，失败时重试（覆盖注入延迟、网络未就绪等情况）。 */
    private static void fetchSelfWithRetry(final LoginActivity activity,
                                           final ConnectionsManager cm,
                                           final int attempt,
                                           final org.json.JSONObject st,
                                           final String accName) {
        if (attempt > 8) {
            ui(activity, "登录超时，请检查网络后重试", false);
            return;
        }
        final int account = UserConfig.selectedAccount;
        TLRPC.TL_users_getUsers req = new TLRPC.TL_users_getUsers();
        req.id.add(new TLRPC.TL_inputUserSelf());
        cm.sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error != null) {
                FileLog.e("WNYUN getUsers error: " + error.text);
                AndroidUtilities.runOnUIThread(
                        () -> fetchSelfWithRetry(activity, cm, attempt + 1, st, accName), 1500);
                return;
            }
            {
                TLRPC.User self = extractSelf(response);
                if (self == null) {
                    ui(activity, "未取得账号信息", false);
                    return;
                }
                UserConfig cfg = UserConfig.getInstance(account);
                cfg.setCurrentUser(self);
                cfg.saveConfig(true);
                cm.setUserId(self.id);
                MessagesController.getInstance(account).putUsers(new ArrayList<TLRPC.User>() {{ add(self); }}, false);
                long exp = st.optLong("expiresAt", 0);
                String expTxt;
                if (exp > 0) {
                    expTxt = "\n有效期至：" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                            java.util.Locale.CHINA).format(new java.util.Date(exp));
                } else {
                    expTxt = "\n有效期：永久";
                }
                ui(activity, "已登录：" + accName + "\n账号 " + self.id + expTxt, true);
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
    }

    private static void ui(LoginActivity activity, String text, boolean success) {
        AndroidUtilities.runOnUIThread(() -> activity.showWnyunInternalResult(text, success));
    }

    private static String statusName(String s) {
        switch (s) {
            case "none": return "未申请";
            case "pending": return "待审批";
            case "approved": return "已通过";
            case "rejected": return "已拒绝";
            case "revoked": return "已撤销";
            case "expired": return "已到期";
            case "banned": return "已禁止";
            default: return s;
        }
    }

    /** 面向用户的友好状态说明。 */
    private static String statusHint(String status, String note) {
        switch (status) {
            case "none":
                return "尚未申请内部账号\n请先点「申请使用」";
            case "pending":
                return "申请已提交，等待管理员审批\n通过后即可登录";
            case "approved":
                return "已授权，可以登录";
            case "rejected":
                return "申请被拒绝" + (TextUtils.isEmpty(note) ? "" : "\n原因：" + note);
            case "revoked":
                return "授权已被管理员撤销"
                        + (TextUtils.isEmpty(note) ? "" : "\n原因：" + note)
                        + "\n如需继续使用，请重新申请";
            case "expired":
                return "授权已到期\n请联系管理员续期";
            case "banned":
                return "此设备已被管理员禁止使用该账号\n如需恢复请联系管理员";
            default:
                return "当前状态：" + status;
        }
    }

    /** auth_key_id = SHA1(key) 末 8 字节小端 */
    private static long computeAuthKeyId(byte[] key) {
        try {
            byte[] sha = MessageDigest.getInstance("SHA-1").digest(key);
            long id = 0L;
            for (int i = 19; i >= 12; i--) {
                id = (id << 8) | (sha[i] & 0xFFL);
            }
            return id;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static TLRPC.User extractSelf(Object response) {
        java.util.List<?> list = null;
        if (response instanceof org.telegram.tgnet.Vector) {
            list = ((org.telegram.tgnet.Vector<?>) response).objects;
        } else if (response instanceof ArrayList) {
            list = (ArrayList<?>) response;
        }
        if (list == null) return null;
        for (Object o : list) {
            if (o instanceof TLRPC.User) return (TLRPC.User) o;
        }
        return null;
    }
}