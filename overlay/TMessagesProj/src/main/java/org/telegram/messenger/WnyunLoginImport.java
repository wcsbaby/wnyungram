package org.telegram.messenger;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;

/**
 * WNYUN: 登录页「导入 tdata / session」的解析辅助类。
 *
 * 当前阶段只做「只读扫描 + 解析」，把识别结果返回给界面展示；
 * 真正的 MTProto 授权注入需要 native 侧配合（见 docs/WNYUN_IMPORT.md），
 * 因此这里不直接改动 tgnet，避免未经编译验证的原生改动。
 *
 * 放置位置（应用私有目录，用户通过 adb / 文件管理器放入）：
 *   /sdcard/Android/data/com.wnyun.tg/files/import/
 *       ├── *.session          (Telethon / Pyrogram 的 SQLite 会话文件)
 *       └── tdata/             (Telegram Desktop 导出的 tdata 文件夹)
 */
public final class WnyunLoginImport {

    private WnyunLoginImport() {
    }

    /** 扫描导入目录，返回可读的中文摘要（用于 Bulletin 展示）。 */
    public static String scan(Context context) {
        File dir = importDir(context);
        if (dir == null || !dir.exists()) {
            return "未找到导入目录：\n" + (dir == null ? "?" : dir.getAbsolutePath())
                    + "\n请把 .session 文件或 tdata 文件夹放入后再试。";
        }
        StringBuilder sb = new StringBuilder();
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            return "导入目录为空：\n" + dir.getAbsolutePath();
        }
        boolean any = false;
        for (File f : files) {
            if (f.isDirectory() && "tdata".equalsIgnoreCase(f.getName())) {
                any = true;
                sb.append(tdataSummary(f));
            } else if (f.isFile() && f.getName().toLowerCase().endsWith(".session")) {
                any = true;
                sb.append(sessionSummary(f));
            }
        }
        if (!any) {
            return "目录中没有 .session 文件或 tdata 文件夹：\n" + dir.getAbsolutePath();
        }
        sb.append("\n解析已完成（授权注入需原生层支持，详见文档）。");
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

    private static String sessionSummary(File file) {
        StringBuilder sb = new StringBuilder();
        sb.append("● session: ").append(file.getName()).append('\n');
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            c = db.rawQuery("SELECT dc_id, auth_key FROM sessions LIMIT 1", null);
            if (c.moveToFirst()) {
                int dcId = c.getInt(0);
                byte[] key = c.getBlob(1);
                sb.append("  dc_id=").append(dcId)
                        .append("  auth_key=").append(key == null ? "null" : (key.length + " bytes"))
                        .append('\n');
                if (key != null && key.length == 256) {
                    sb.append("  格式校验通过（256 字节永久授权）\n");
                }
            } else {
                sb.append("  未读到 sessions 表记录\n");
            }
        } catch (Throwable t) {
            sb.append("  解析失败: ").append(t.getClass().getSimpleName()).append('\n');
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

    private static String tdataSummary(File dir) {
        StringBuilder sb = new StringBuilder();
        sb.append("● tdata: ").append(dir.getName()).append('\n');
        boolean keyDatas = new File(dir, "key_datas").exists();
        sb.append("  key_datas: ").append(keyDatas ? "存在" : "缺失").append('\n');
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
        sb.append("  tdata 为桌面版加密格式，需解密后取 auth_key 才能注入\n");
        return sb.toString();
    }
}