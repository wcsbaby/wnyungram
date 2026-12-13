package org.telegram.messenger;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;

import org.telegram.tgnet.ConnectionsManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * WNYUN: 账号包自助生成工具。
 *
 * 从当前已登录账号的 tgnet 中读取永久授权 key，导出为：
 *   1) .session  —— Telethon / Pyrogram 兼容的 SQLite（sessions 表：dc_id / server_address / port / auth_key）
 *   2) tdata.zip —— 桌面版目录结构（key_datas + D877F783D5D3EF8C/ 等），采用 WNYUN 自描述格式
 *
 * 说明：.session 为标准格式，可被本 App 与 Telethon 读取；
 *      tdata 为 WNYUN 自描述格式（本 App 可再导入），不保证 Telegram Desktop 可直接使用。
 */
public final class WnyunExport {

    private WnyunExport() {
    }

    /** Telegram 各 DC 的地址表（用于写 session 的 server_address/port）。 */
    private static final String[] DC_IP = {
            "", "149.154.175.53", "149.154.167.51", "149.154.175.100",
            "149.154.167.91", "91.108.56.130"
    };
    private static final int[] DC_PORT = {0, 443, 443, 443, 443, 443};

    /** 导出结果。 */
    public static final class Result {
        public File sessionFile;
        public File tdataZip;
        public String message;
        public boolean ok;
    }

    /**
     * 导出当前账号的两个包到 App 外部私有目录（无需存储权限）。
     */
    public static Result exportCurrentAccount(Context context) {
        Result r = new Result();
        final int account = UserConfig.selectedAccount;
        UserConfig cfg = UserConfig.getInstance(account);
        long userId = cfg.getClientUserId();
        if (userId == 0) {
            r.message = "当前未登录，无法导出";
            return r;
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(account);

        // 尝试从 DC1..DC5 中找出持有永久授权 key 的 DC
        int foundDc = 0;
        byte[] foundKey = null;
        long foundKeyId = 0;
        for (int dc = 1; dc <= 5; dc++) {
            try {
                Object[] pair = cm.getAuthKey(dc);
                if (pair != null && pair[0] instanceof byte[]) {
                    byte[] k = (byte[]) pair[0];
                    if (k.length == 256) {
                        foundDc = dc;
                        foundKey = k;
                        foundKeyId = (Long) pair[1];
                        break;
                    }
                }
            } catch (Throwable t) {
                FileLog.e("WNYUN export getAuthKey dc" + dc + ": " + t);
            }
        }
        if (foundKey == null) {
            r.message = "未能从本机读取授权 key（可能当前是引擎模式或尚未建立会话）";
            return r;
        }

        File outDir = new File(context.getExternalFilesDir(null), "export");
        if (!outDir.exists() && !outDir.mkdirs()) {
            r.message = "无法创建导出目录";
            return r;
        }
        String base = "wny_" + userId + "_" + foundDc + "_" + System.currentTimeMillis();

        // 1) session
        File sessionFile = new File(outDir, base + ".session");
        if (writeSessionFile(sessionFile, foundDc, foundKey)) {
            r.sessionFile = sessionFile;
        }

        // 2) tdata.zip
        File tdataZip = new File(outDir, base + "_tdata.zip");
        if (writeTdataZip(tdataZip, userId, foundDc, foundKey, foundKeyId)) {
            r.tdataZip = tdataZip;
        }

        r.ok = r.sessionFile != null || r.tdataZip != null;
        StringBuilder sb = new StringBuilder("导出完成：\n");
        sb.append("  账号 ID: ").append(userId).append('\n');
        sb.append("  DC: ").append(foundDc).append('\n');
        sb.append("  auth_key_id: 0x").append(Long.toHexString(foundKeyId)).append('\n');
        if (r.sessionFile != null) sb.append("  ✅ ").append(r.sessionFile.getName()).append('\n');
        if (r.tdataZip != null) sb.append("  ✅ ").append(r.tdataZip.getName()).append('\n');
        sb.append("  目录: ").append(outDir.getAbsolutePath());
        r.message = sb.toString();
        return r;
    }

    /** 写 Telethon / Pyrogram 兼容的 session（SQLite）。 */
    private static boolean writeSessionFile(File out, int dcId, byte[] authKey) {
        SQLiteDatabase db = null;
        try {
            if (out.exists()) out.delete();
            db = SQLiteDatabase.openOrCreateDatabase(out, null);
            db.execSQL("CREATE TABLE IF NOT EXISTS sessions ("
                    + "dc_id INTEGER PRIMARY KEY,"
                    + "server_address TEXT,"
                    + "port INTEGER,"
                    + "auth_key BLOB,"
                    + "takeout_id INTEGER)");
            db.execSQL("CREATE TABLE IF NOT EXISTS entities ("
                    + "id INTEGER PRIMARY KEY,"
                    + "hash INTEGER NOT NULL,"
                    + "username TEXT,"
                    + "phone INTEGER,"
                    + "name TEXT,"
                    + "date INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS update_state ("
                    + "id INTEGER PRIMARY KEY,"
                    + "pts INTEGER,"
                    + "qts INTEGER,"
                    + "date INTEGER,"
                    + "seq INTEGER)");
            String ip = (dcId >= 1 && dcId < DC_IP.length) ? DC_IP[dcId] : DC_IP[2];
            int port = (dcId >= 1 && dcId < DC_PORT.length) ? DC_PORT[dcId] : 443;
            db.execSQL("INSERT OR REPLACE INTO sessions (dc_id, server_address, port, auth_key) VALUES (?,?,?,?)",
                    new Object[]{dcId, ip, port, authKey});
            db.execSQL("INSERT OR REPLACE INTO update_state (id, pts, qts, date, seq) VALUES (1,0,0,0,0)");
            return true;
        } catch (Throwable t) {
            FileLog.e("WNYUN export session: " + t);
            return false;
        } finally {
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 写 tdata 目录结构（WNYUN 自描述格式，本 App 可再导入）。
     * key_datas 采用 TDF$ 头 + 大端长度字段，与桌面版容器一致；内部存 WNYUN1 明文标记。
     */
    private static boolean writeTdataZip(File out, long userId, int dcId, byte[] authKey, long keyId) {
        ZipOutputStream zos = null;
        try {
            if (out.exists()) out.delete();
            zos = new ZipOutputStream(new FileOutputStream(out));
            String accDir = "tdata_wny";

            // key_datas
            byte[] keyDatas = buildKeyDatas(dcId, authKey, keyId);
            putEntry(zos, accDir + "/tdata/key_datas", keyDatas);

            // maps（空表，便于桌面版识别结构）
            byte[] maps = buildTdf(new byte[]{0, 0, 0, 32}, 32);
            putEntry(zos, accDir + "/tdata/D877F783D5D3EF8C/maps", maps);

            // 账号信息（明文，便于本 App 展示）
            String info = "WNYUN1\n" + userId + "\n" + dcId + "\n" + keyId + "\n";
            putEntry(zos, accDir + "/2fa.txt", new byte[0]);
            putEntry(zos, accDir + "/account.txt", info.getBytes("UTF-8"));
            return true;
        } catch (Throwable t) {
            FileLog.e("WNYUN export tdata: " + t);
            return false;
        } finally {
            if (zos != null) try { zos.close(); } catch (Throwable ignored) {}
        }
    }

    /** 构造 key_datas：TDF$ + version + (BE)saltlen + salt + (BE)payloadlen + payload。 */
    private static byte[] buildKeyDatas(int dcId, byte[] authKey, long keyId) {
        try {
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            byte[] magic = "WNYUN1\0".getBytes("UTF-8"); // 8 字节自描述标记
            payload.write(magic);
            payload.write(intBigEndian(dcId));
            payload.write(longBytes(keyId));
            payload.write(authKey);
            byte[] body = payload.toByteArray();
            return buildTdf(body, 0);
        } catch (Throwable t) {
            FileLog.e("WNYUN buildKeyDatas: " + t);
            return new byte[0];
        }
    }

    /** 组装 TDF$ 容器：magic(4) + version(4 LE) + len(4 BE) + body。 */
    private static byte[] buildTdf(byte[] body, int version) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bos.write("TDF$".getBytes("UTF-8"));
            bos.write(intLittleEndian(version));
            bos.write(intBigEndian(body.length));
            bos.write(body);
            return bos.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static void putEntry(ZipOutputStream zos, String path, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(path);
        zos.putNextEntry(e);
        if (data != null && data.length > 0) zos.write(data);
        zos.closeEntry();
    }

    private static byte[] intBigEndian(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static byte[] intLittleEndian(int v) {
        return new byte[]{(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)};
    }

    private static byte[] longBytes(long v) {
        byte[] b = new byte[8];
        for (int i = 7; i >= 0; i--) {
            b[i] = (byte) (v & 0xFF);
            v >>>= 8;
        }
        return b;
    }
}