package org.telegram.messenger;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.ui.LoginActivity;

import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;

/**
 * WNYUN: 登录页「导入 tdata / session」。
 *
 * session（Telethon / Pyrogram 的 SQLite）可读到 dc_id + auth_key(256 字节)。
 * 流程：注入 tgnet 对应 DC → 恢复网络 → users.getUsers([InputUserSelf]) 取回自身
 *       → UserConfig.setCurrentUser() 写入 clientUserId → 跳主界面。
 *
 * tdata 为桌面版加密格式，需先解密出 auth_key 才能走同一条注入路径（见 docs/WNYUN.md）。
 *
 * 导入目录：/sdcard/Android/data/com.wnyun.tg/files/import/
 *   ├── *.session
 *   └── tdata/
 */
public final class WnyunLoginImport {

    private WnyunLoginImport() {
    }

    /** 入口：让用户从系统文件管理器选择 .session 或 tdata。 */
    public static void pickAndImport(LoginActivity activity) {
        activity.showWnyunImportPicker();
    }

    /** 用户从文件管理器选中文件后调用（fileUri 可能是 .session，也可能是 tdata 里的文件）。 */
    public static void importFromUri(Context context, android.net.Uri uri, LoginActivity activity) {
        if (uri == null) {
            activity.showWnyunImportResult("未选择文件", false);
            return;
        }
        File local = copyUriToTemp(context, uri);
        if (local == null) {
            activity.showWnyunImportResult("无法读取所选文件（权限或格式问题）", false);
            return;
        }
        if (local.getName().toLowerCase().endsWith(".session")) {
            SessionData data = parseSession(local);
            if (data == null) {
                activity.showWnyunImportResult("● " + displayName(uri)
                        + "\n  解析失败：不是有效的 Telethon/Pyrogram session（需含 sessions 表与 256 字节 auth_key）", false);
                return;
            }
            applySession(activity, displayName(uri), data);
        } else {
            // 选中的是 tdata 目录里的文件：尝试以其父目录当作 tdata
            File parent = local.getParentFile();
            if (parent != null && hasTdataMarkers(parent)) {
                activity.showWnyunImportResult(tdataSummary(parent), false);
            } else {
                activity.showWnyunImportResult("● " + displayName(uri)
                        + "\n  不是 .session 文件；tdata 需选择整个 tdata 文件夹（见下方说明）", false);
            }
        }
    }

    /** 把 SAF 返回的 Uri 复制到临时文件，便于 SQLite 只读打开。 */
    private static File copyUriToTemp(Context context, android.net.Uri uri) {
        java.io.InputStream in = null;
        java.io.FileOutputStream out = null;
        try {
            in = context.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            String name = displayName(uri);
            if (!name.toLowerCase().endsWith(".session")) name = name + ".session";
            File tmp = new File(context.getCacheDir(), "wnyimport_" + System.currentTimeMillis() + "_" + name);
            out = new java.io.FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            return tmp;
        } catch (Throwable t) {
            FileLog.e("WNYUN copyUri: " + t);
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
        }
    }

    /** 取 Uri 的显示名。 */
    private static String displayName(android.net.Uri uri) {
        try {
            android.database.Cursor c = ApplicationLoader.applicationContext.getContentResolver()
                    .query(uri, null, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                        if (idx >= 0) {
                            String n = c.getString(idx);
                            if (n != null && n.length() > 0) return n;
                        }
                    }
                } finally { c.close(); }
            }
            String seg = uri.getLastPathSegment();
            return seg != null ? seg : "所选文件";
        } catch (Throwable t) {
            return "所选文件";
        }
    }

    private static boolean hasTdataMarkers(File dir) {
        return new File(dir, "key_datas").exists();
    }

    /** tdata 目录摘要（需解密后才可登录）。 */
    private static String tdataSummary(File dir) {
        StringBuilder sb = new StringBuilder();
        sb.append("● tdata: ").append(dir.getName()).append('\n');
        sb.append("  key_datas: ").append(new File(dir, "key_datas").exists() ? "存在" : "缺失").append('\n');
        File[] subs = dir.listFiles();
        int dcs = 0;
        if (subs != null) {
            for (File f : subs) {
                if (f.isDirectory() && f.getName().matches("[0-9A-Fa-f]{16}")) {
                    dcs++;
                }
            }
        }
        sb.append("  数据目录: ").append(dcs).append(" 个\n");
        sb.append("  ⚠ tdata 为桌面版加密格式（AES-IGE），需先解密出 auth_key 才能登录\n");
        return sb.toString();
    }

    /** 扫描并尽力导入（保留：自动扫描旧目录，兼容已把文件放好的用户）。 */
    public static void importAndLogin(Context context, LoginActivity activity) {
        File dir = importDir(context);
        File sessionFile = findFirstSession(dir);
        if (sessionFile == null) {
            activity.showWnyunImportResult(importDirHint(dir), false);
            return;
        }
        SessionData data = parseSession(sessionFile);
        if (data == null) {
            activity.showWnyunImportResult(
                    "● " + sessionFile.getName() + "\n  解析失败：未找到有效的 dc_id/auth_key（需为 Telethon/Pyrogram 的 sessions 表）", false);
            return;
        }
        applySession(activity, sessionFile.getName(), data);
    }

    /* ---------------- 解析 ---------------- */

    private static File importDir(Context context) {
        try {
            File ext = context.getExternalFilesDir(null);
            return ext != null ? new File(ext, "import") : new File(context.getFilesDir(), "import");
        } catch (Throwable t) {
            return null;
        }
    }

    private static File findFirstSession(File dir) {
        if (dir == null || !dir.exists()) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isFile() && f.getName().toLowerCase().endsWith(".session")) return f;
        }
        return null;
    }

    private static String importDirHint(File dir) {
        return "未找到 session 文件。\n请把 .session 放入：\n"
                + (dir != null ? dir.getAbsolutePath() : "?")
                + "\n（tdata 需先解密，见文档）";
    }

    /** session 解析结果。 */
    private static final class SessionData {
        int dcId;
        byte[] key;
        long keyId;
    }

    private static SessionData parseSession(File file) {
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            c = db.rawQuery("SELECT dc_id, auth_key FROM sessions LIMIT 1", null);
            if (!c.moveToFirst()) return null;
            int dcId = c.getInt(0);
            byte[] key = c.getBlob(1);
            if (key == null || key.length != 256) return null;
            SessionData d = new SessionData();
            d.dcId = dcId;
            d.key = key;
            d.keyId = computeAuthKeyId(key);
            return d;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
    }

    /** MTProto 的 auth_key_id = SHA1(auth_key) 末 8 字节，按小端读成 64 位整数。 */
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

    /* ---------------- 注入 + 登录 ---------------- */

    private static void applySession(LoginActivity activity, String fileName, SessionData data) {
        final int account = UserConfig.selectedAccount;
        final ConnectionsManager cm = ConnectionsManager.getInstance(account);
        StringBuilder log = new StringBuilder();
        log.append("● ").append(fileName).append('\n');
        log.append("  dc_id=").append(data.dcId)
           .append("，auth_key=256B，auth_key_id=0x").append(Long.toHexString(data.keyId)).append('\n');

        try {
            // 1) 注入永久授权并恢复网络
            cm.setAuthKey(data.dcId, data.key, data.keyId);
            cm.resumeNetworkMaybe();
            log.append("  授权已注入，正在验证…\n");
        } catch (Throwable t) {
            activity.showWnyunImportResult(log.append("  注入失败: ").append(t).toString(), false);
            return;
        }

        // 2) 用 InputUserSelf 取回自身用户（无需知道 userId）
        TLRPC.TL_users_getUsers req = new TLRPC.TL_users_getUsers();
        req.id.add(new TLRPC.TL_inputUserSelf());
        final StringBuilder logFinal = log;
        cm.sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (error != null) {
                activity.showWnyunImportResult(
                        logFinal.append("  取回账号失败: ").append(error.text).toString(), false);
                return;
            }
            TLRPC.User self = extractSelf(response);
            if (self == null) {
                activity.showWnyunImportResult(
                        logFinal.append("  未取得自身用户信息").toString(), false);
                return;
            }
            // 3) 写入当前用户（内部会设置 clientUserId）
            UserConfig userConfig = UserConfig.getInstance(account);
            userConfig.setCurrentUser(self);
            userConfig.saveConfig(true);
            cm.setUserId(self.id);
            MessagesController.getInstance(account).putUsers(new ArrayList<TLRPC.User>() {{ add(self); }}, false);

            logFinal.append("  登录成功：").append(self.first_name)
                    .append(self.last_name != null ? " " + self.last_name : "")
                    .append(" (id=").append(self.id).append(")\n");
            activity.showWnyunImportResult(logFinal.toString(), true);
        }));
    }

    private static TLRPC.User extractSelf(Object response) {
        // users.getUsers 返回 Vector（不是 ArrayList），与官方 reloadUser 的写法一致
        java.util.List<?> list = null;
        if (response instanceof Vector) {
            list = ((Vector<?>) response).objects;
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