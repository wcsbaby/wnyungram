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
        String name = displayName(uri).toLowerCase();
        File local = copyUriToTemp(context, uri);
        if (local == null) {
            activity.showWnyunImportResult("无法读取所选文件（权限或格式问题）", false);
            return;
        }
        // 压缩包：解压后扫描所有账号
        if (name.endsWith(".zip") || name.endsWith(".tar") || name.endsWith(".gz")) {
            handleArchive(context, local, activity);
            return;
        }
        if (name.endsWith(".session")) {
            SessionData data = parseSession(local);
            if (data == null) {
                activity.showWnyunImportResult("● " + displayName(uri)
                        + "\n  解析失败：不是有效的 Telethon/Pyrogram session（需含 sessions 表与 256 字节 auth_key）", false);
                return;
            }
            applySession(activity, displayName(uri), data);
            return;
        }
        // 用户直接选了 key_datas 文件：用它所在目录作为 tdata
        if (name.equals("key_datas") || name.endsWith("/key_datas")) {
            File parent = local.getParentFile();
            if (parent != null) {
                showTdataOnly(activity, parent);
                return;
            }
        }
        // 其余按 tdata 目录处理
        File parent = local.getParentFile();
        if (parent != null && hasTdataMarkers(parent)) {
            showTdataOnly(activity, parent);
        } else {
            activity.showWnyunImportResult("● " + displayName(uri)
                    + "\n  未识别格式：支持 .session 文件、tdata 文件夹、.zip 账号包", false);
        }
    }

    /* ---------------- 多账号包（zip） ---------------- */

    /** 一个可登录账号。 */
    public static final class Account {
        public static final int TYPE_SESSION = 1;
        public static final int TYPE_TDATA = 2;
        public final int type;
        public final String name;
        public final File file; // session 文件，或 tdata 目录
        Account(int type, String name, File file) { this.type = type; this.name = name; this.file = file; }
    }

    /** 解压账号包并扫描出所有账号。 */
    private static void handleArchive(Context context, File archive, LoginActivity activity) {
        File outDir = new File(context.getCacheDir(), "wnyimport_" + System.currentTimeMillis());
        int count = unzip(archive, outDir);
        if (count <= 0) {
            activity.showWnyunImportResult("压缩包解压失败或为空", false);
            return;
        }
        java.util.ArrayList<Account> accounts = scanAccounts(outDir);
        if (accounts.isEmpty()) {
            activity.showWnyunImportResult(
                    "未检测到可用的账号\n\n已解压 " + count + " 个文件，但没有找到：\n"
                    + "• *.session 文件\n• */tdata/key_datas\n\n"
                    + "请确认账号包内是否含完整 tdata（标准 tdata 除 key_datas 外还需 D877F783D5D3EF8C/ 下的数据文件）", false);
            return;
        }
        activity.showWnyunAccountChooser(accounts);
    }

    /** 简易 zip 解压（防目录穿越）。 */
    private static int unzip(File zipFile, File outDir) {
        int files = 0;
        java.util.zip.ZipInputStream zin = null;
        try {
            if (!outDir.exists() && !outDir.mkdirs()) return 0;
            zin = new java.util.zip.ZipInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(zipFile)));
            java.util.zip.ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zin.getNextEntry()) != null) {
                String entryName = e.getName();
                if (entryName.contains("..")) continue; // 防穿越
                File target = new File(outDir, entryName);
                if (e.isDirectory()) { target.mkdirs(); continue; }
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                java.io.FileOutputStream fos = new java.io.FileOutputStream(target);
                try {
                    int n;
                    while ((n = zin.read(buf)) > 0) fos.write(buf, 0, n);
                } finally { fos.close(); }
                files++;
            }
        } catch (Throwable t) {
            FileLog.e("WNYUN unzip: " + t);
        } finally {
            if (zin != null) try { zin.close(); } catch (Throwable ignored) {}
        }
        return files;
    }

    /** 递归扫描账号：.session 文件 + 含 key_datas 的 tdata 目录。 */
    private static java.util.ArrayList<Account> scanAccounts(File dir) {
        java.util.ArrayList<Account> list = new java.util.ArrayList<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        java.util.ArrayList<File> stack = new java.util.ArrayList<>();
        stack.add(dir);
        while (!stack.isEmpty()) {
            File cur = stack.remove(stack.size() - 1);
            File[] children = cur.listFiles();
            if (children == null) continue;
            for (File f : children) {
                if (f.isDirectory()) {
                    if (new File(f, "key_datas").exists()) {
                        String name = f.getParentFile() != null ? f.getParentFile().getName() : f.getName();
                        if (seen.add("tdata:" + name)) list.add(new Account(Account.TYPE_TDATA, name, f));
                    } else {
                        stack.add(f);
                    }
                } else if (f.getName().toLowerCase().endsWith(".session")) {
                    String name = f.getName().substring(0, f.getName().length() - 8);
                    if (seen.add("sess:" + name)) list.add(new Account(Account.TYPE_SESSION, name, f));
                }
            }
        }
        return list;
    }

    /** 登录选中的单个账号。 */
    public static void loginAccount(LoginActivity activity, Account acc) {
        if (acc == null) return;
        if (acc.type == Account.TYPE_SESSION) {
            SessionData data = parseSession(acc.file);
            if (data == null) {
                activity.showWnyunImportResult("● " + acc.name + "\n  session 解析失败", false);
                return;
            }
            applySession(activity, acc.name, data);
        } else {
            showTdataOnly(activity, acc.file);
        }
    }

    /** 依次尝试登录全部可登录账号（session 有效者）。 */
    public static void loginAll(LoginActivity activity, java.util.ArrayList<Account> accounts) {
        if (accounts == null || accounts.isEmpty()) return;
        StringBuilder sb = new StringBuilder("批量登录结果：\n");
        int ok = 0, tdata = 0, fail = 0;
        Account firstOk = null;
        SessionData firstData = null;
        for (Account acc : accounts) {
            if (acc.type == Account.TYPE_TDATA) { tdata++; continue; }
            SessionData d = parseSession(acc.file);
            if (d == null) { fail++; sb.append("  ✗ ").append(acc.name).append("（session 无效）\n"); continue; }
            ok++;
            if (firstData == null) { firstData = d; firstOk = acc; }
            sb.append("  ✓ ").append(acc.name).append("（可登录）\n");
        }
        if (tdata > 0) sb.append("  ⚠ ").append(tdata).append(" 个 tdata 账号需先解密\n");
        if (firstData == null) {
            activity.showWnyunImportResult(sb.append("\n没有可登录的 session 账号").toString(), false);
            return;
        }
        sb.append("\n实际登录第一个可用账号：").append(firstOk.name);
        applySession(activity, firstOk.name, firstData);
    }

    /** 解析 tdata 目录：读 key_datas → 解密出 dcId/authKey → 走 session 同一注入链路。 */
    private static void showTdataOnly(LoginActivity activity, File tdataDir) {
        File keyDatas = new File(tdataDir, "key_datas");
        if (!keyDatas.exists()) {
            activity.showWnyunImportResult(tdataSummary(tdataDir), false);
            return;
        }
        StringBuilder log = new StringBuilder();
        try {
            byte[] raw = readFile(keyDatas);
            WnyunExport.AesIge.TdataResult r = WnyunExport.AesIge.parseTdata(raw);
            if (r.authKey == null) {
                log.append("● tdata: ").append(tdataDir.getName()).append('\n');
                log.append("  ").append(r.diag == null ? "" : r.diag).append('\n');
                log.append("  ❌ ").append(r.error == null ? "解析失败" : r.error).append('\n');
                log.append("\n提示：请使用 Telegram Desktop 直接导出的完整 tdata（且未设本地密码），\n或使用本 App「导出账号包」生成的 tdata。");
                activity.showWnyunImportResult(log.toString(), false);
                return;
            }
            log.append("● tdata: ").append(tdataDir.getName()).append('\n');
            log.append("  ").append(r.diag == null ? "" : r.diag).append('\n');
            log.append("  dc_id=").append(r.dcId).append("，auth_key=256 字节 ✅\n");
            SessionData sd = new SessionData();
            sd.dcId = r.dcId;
            sd.key = r.authKey;
            sd.keyId = computeAuthKeyId(r.authKey);
            applySession(activity, tdataDir.getName(), sd);
        } catch (Throwable t) {
            FileLog.e("WNYUN tdata parse: " + t);
            activity.showWnyunImportResult("tdata 解析异常: " + t.getClass().getSimpleName(), false);
        }
    }

    private static byte[] readFile(File f) throws java.io.IOException {
        byte[] data = new byte[(int) f.length()];
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n <= 0) break;
                read += n;
            }
        } finally { in.close(); }
        return data;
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