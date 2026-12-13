package org.telegram.messenger;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.telegram.messenger.MessagesController;

import java.io.File;
import java.security.MessageDigest;

/**
 * WNYUN: 登录页「导入 tdata / session」。
 *
 * session（Telethon / Pyrogram 的 SQLite）可直接读到 dc_id + auth_key(256 字节)，
 * 通过新增的 native_setAuthKey 注入 tgnet 的对应 DC，落盘后恢复网络即可免验证码登录。
 *
 * tdata 为桌面版加密格式，需要解密后才能取出 auth_key（见 docs/WNYUN.md）。
 *
 * 放置目录（应用私有目录）：
 *   /sdcard/Android/data/com.wnyun.tg/files/import/
 *       ├── *.session
 *       └── tdata/
 */
public final class WnyunLoginImport {

    private WnyunLoginImport() {
    }

    /** 扫描并尽力导入，返回中文结果摘要。 */
    public static String scan(Context context) {
        File dir = importDir(context);
        if (dir == null || !dir.exists()) {
            return "未找到导入目录：\n" + (dir == null ? "?" : dir.getAbsolutePath())
                    + "\n请把 .session 文件或 tdata 文件夹放入后再试。";
        }
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return "导入目录为空：\n" + dir.getAbsolutePath();
        }
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        for (File f : files) {
            if (f.isFile() && f.getName().toLowerCase().endsWith(".session")) {
                any = true;
                sb.append(tryImportSession(f));
            } else if (f.isDirectory() && "tdata".equalsIgnoreCase(f.getName())) {
                any = true;
                sb.append(tdataSummary(f));
            }
        }
        if (!any) {
            return "目录中没有 .session 文件或 tdata 文件夹：\n" + dir.getAbsolutePath();
        }
        return sb.toString();
    }

    private static File importDir(Context context) {
        try {
            File ext = context.getExternalFilesDir(null);
            if (ext != null) {
                return new File(ext, "import");
            }
            return new File(context.getFilesDir(), "import");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 读取 session 的 dc_id / auth_key 并注入当前账号。
     * 注意：MTProto 授权 = 完整的账号访问权，请只使用自己的 session 文件。
     */
    private static String tryImportSession(File file) {
        StringBuilder sb = new StringBuilder();
        sb.append("● session: ").append(file.getName()).append('\n');
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            c = db.rawQuery("SELECT dc_id, auth_key FROM sessions LIMIT 1", null);
            if (!c.moveToFirst()) {
                return sb.append("  未读到 sessions 表记录\n").toString();
            }
            int dcId = c.getInt(0);
            byte[] key = c.getBlob(1);
            if (key == null || key.length != 256) {
                return sb.append("  auth_key 无效（长度 ")
                        .append(key == null ? "null" : key.length)
                        .append("，应为 256）\n").toString();
            }
            sb.append("  dc_id=").append(dcId).append("，auth_key=256 字节 ✅\n");

            final int account = UserConfig.selectedAccount;
            ConnectionsManager cm = ConnectionsManager.getInstance(account);
            long keyId = computeAuthKeyId(key);
            sb.append("  auth_key_id=0x").append(Long.toHexString(keyId)).append('\n');
            cm.setAuthKey(dcId, key, keyId);
            cm.resumeNetwork(false);
            sb.append("  授权已注入，正在恢复网络…\n");
            sb.append("  提示：若仍停在登录页，请手动返回后重试，或改用手机号验证码登录。\n");
        } catch (Throwable t) {
            sb.append("  导入失败: ").append(t.getClass().getSimpleName())
                    .append(' ').append(t.getMessage()).append('\n');
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return sb.toString();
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
        sb.append("  ⚠ tdata 为桌面版加密格式，需先解密出 auth_key 才能注入（见文档）\n");
        return sb.toString();
    }
}