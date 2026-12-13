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

    /** 导出产物（内存字节，便于用户自选保存位置）。 */
    public static final class Payload {
        public byte[] sessionBytes;
        public byte[] tdataZipBytes;
        public String baseName;
        public String message;
        public boolean ok;
        public int dcId;
        public long userId;
        public long keyId;
        public byte[] authKey;
    }

    /** 导出结果。 */
    public static final class Result {
        public File sessionFile;
        public File tdataZip;
        public String message;
        public boolean ok;
    }

    /** 直接把 .session 写入目标流（内部用 cache 临时库并强制 checkpoint，避免 WAL 导致 0 字节）。 */
    public static long writeSessionTo(android.content.Context context, java.io.OutputStream os,
                                      int dcId, byte[] authKey) throws Exception {
        File tmp = new File(context.getCacheDir(), "wnysess_" + System.currentTimeMillis() + ".session");
        SQLiteDatabase db = null;
        try {
            if (tmp.exists()) tmp.delete();
            db = SQLiteDatabase.openOrCreateDatabase(tmp, null);
            db.execSQL("PRAGMA journal_mode=DELETE"); // 关键：关闭 WAL，数据直接落主文件
            db.execSQL("CREATE TABLE IF NOT EXISTS sessions (dc_id INTEGER PRIMARY KEY, server_address TEXT, port INTEGER, auth_key BLOB, takeout_id INTEGER)");
            db.execSQL("CREATE TABLE IF NOT EXISTS entities (id INTEGER PRIMARY KEY, hash INTEGER NOT NULL, username TEXT, phone INTEGER, name TEXT, date INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS update_state (id INTEGER PRIMARY KEY, pts INTEGER, qts INTEGER, date INTEGER, seq INTEGER)");
            String ip = (dcId >= 1 && dcId < DC_IP.length) ? DC_IP[dcId] : DC_IP[2];
            int port = (dcId >= 1 && dcId < DC_PORT.length) ? DC_PORT[dcId] : 443;
            db.execSQL("INSERT OR REPLACE INTO sessions (dc_id, server_address, port, auth_key) VALUES (?,?,?,?)",
                    new Object[]{dcId, ip, port, authKey});
            db.execSQL("INSERT OR REPLACE INTO update_state (id, pts, qts, date, seq) VALUES (1,0,0,0,0)");
            db.close();
            db = null;

            long total = 0;
            byte[] buf = new byte[16384];
            java.io.FileInputStream in = new java.io.FileInputStream(tmp);
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    total += n;
                }
            } finally { in.close(); }
            os.flush();
            return total;
        } finally {
            if (db != null) try { db.close(); } catch (Throwable ignored) {}
            tmp.delete();
        }
    }

    /** 直接把 tdata.zip 写入目标流。 */
    public static long writeTdataTo(java.io.OutputStream os, long userId, int dcId,
                                    byte[] authKey, long keyId) throws Exception {
        File tmp = File.createTempFile("wnytdata", ".zip");
        try {
            if (!writeTdataZip(tmp, userId, dcId, authKey, keyId)) return 0;
            long total = 0;
            byte[] buf = new byte[16384];
            java.io.FileInputStream in = new java.io.FileInputStream(tmp);
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    total += n;
                }
            } finally { in.close(); }
            os.flush();
            return total;
        } finally {
            tmp.delete();
        }
    }

    /** 读取当前账号授权并生成两个包的字节内容（不落盘，供用户自选位置保存）。 */
    public static Payload buildPayload(Context context) {
        Payload out = new Payload();
        final int account = UserConfig.selectedAccount;
        long userId = UserConfig.getInstance(account).getClientUserId();
        if (userId == 0) {
            out.message = "当前未登录，无法导出";
            return out;
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(account);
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
                FileLog.e("WNYUN export key dc" + dc + ": " + t);
            }
        }
        if (foundKey == null) {
            out.message = "未能读取授权 key。请确认已登录且网络正常后重试。";
            return out;
        }
        out.baseName = "wny_" + userId + "_dc" + foundDc + "_" + System.currentTimeMillis();
        out.sessionBytes = buildSessionBytes(foundDc, foundKey);
        out.tdataZipBytes = buildTdataZipBytes(userId, foundDc, foundKey, foundKeyId);
        out.ok = out.sessionBytes != null || out.tdataZipBytes != null;
        int slen = out.sessionBytes == null ? -1 : out.sessionBytes.length;
        int tlen = out.tdataZipBytes == null ? -1 : out.tdataZipBytes.length;
        out.message = "账号 " + userId + " · DC" + foundDc
                + " · keyId 0x" + Long.toHexString(foundKeyId)
                + "\nsession=" + slen + "B, tdata=" + tlen + "B";
        out.dcId = foundDc;
        out.authKey = foundKey;
        out.keyId = foundKeyId;
        out.userId = userId;
        return out;
    }

    private static byte[] buildSessionBytes(int dcId, byte[] authKey) {
        File tmp = null;
        try {
            tmp = File.createTempFile("wnysess", ".session");
            if (!writeSessionFile(tmp, dcId, authKey)) return null;
            return readAll(tmp);
        } catch (Throwable t) {
            FileLog.e("WNYUN buildSessionBytes: " + t);
            return null;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    private static byte[] buildTdataZipBytes(long userId, int dcId, byte[] authKey, long keyId) {
        File tmp = null;
        try {
            tmp = File.createTempFile("wnytdata", ".zip");
            if (!writeTdataZip(tmp, userId, dcId, authKey, keyId)) return null;
            return readAll(tmp);
        } catch (Throwable t) {
            FileLog.e("WNYUN buildTdataZipBytes: " + t);
            return null;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] data = new byte[(int) f.length()];
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n <= 0) break;
                read += n;
            }
        } finally {
            in.close();
        }
        return data;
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
    /**
     * 按 Telegram Desktop 官方结构导出 tdata：
     *   tdata/key_datas            —— salt + AES-IGE 加密的 Local::Key{dcId, authKey[256]}
     *   tdata/<keyName>/maps       —— 空索引（TDF$ 容器）
     *   tdata/D877F783D5D3EF8C/... —— 目录名为本地 key 的哈希前 8 字节（大写 hex）
     */
    private static boolean writeTdataZip(File out, long userId, int dcId, byte[] authKey, long keyId) {
        ZipOutputStream zos = null;
        try {
            if (out.exists()) out.delete();
            zos = new ZipOutputStream(new FileOutputStream(out));
            final String accDir = "tdata_wny";

            // 1) 生成 32 字节 salt（无口令模式）
            byte[] salt = new byte[32];
            new java.security.SecureRandom().nextBytes(salt);

            // 2) 派生 AES-IGE key/iv（无口令：SHA512(salt + salt)，与 TDesktop 无密码分支一致）
            byte[] digest = sha512(concat(salt, salt));
            byte[] aesKey = new byte[32];
            byte[] aesIv = new byte[32];
            System.arraycopy(digest, 0, aesKey, 0, 32);
            System.arraycopy(digest, 32, aesIv, 0, 32);

            // 3) 明文 Local::Key = dcId(uint32 BE) + authKey(256)
            byte[] plain = new byte[4 + 256];
            plain[0] = (byte) (dcId >>> 24);
            plain[1] = (byte) (dcId >>> 16);
            plain[2] = (byte) (dcId >>> 8);
            plain[3] = (byte) dcId;
            System.arraycopy(authKey, 0, plain, 4, 256);

            // 4) AES-IGE 加密
            byte[] enc = AesIge.encrypt(plain, aesKey, aesIv);

            // 5) 组装 key_datas: TDF$ + ver(LE) + [BE saltlen|salt][BE keylen=0][BE infolen|enc]
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(intBigEndian(salt.length));
            body.write(salt);
            body.write(intBigEndian(0));          // 无口令 → key 长度 0
            body.write(intBigEndian(enc.length));
            body.write(enc);
            putEntry(zos, accDir + "/tdata/key_datas", buildTdf(body.toByteArray(), 0x2dd660));

            // 6) 目录名 = 本地 key 的 SHA1 前 8 字节大写 hex（TDesktop 的 keyName）
            byte[] keyHash = sha1(aesKey);
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02X", keyHash[i]));
            }
            String keyName = hex.toString();

            // 7) maps（空索引）
            putEntry(zos, accDir + "/tdata/" + keyName + "/maps", buildTdf(new byte[0], 0x2dd660));

            // 8) 辅助信息（本 App 展示用，桌面版会忽略）
            putEntry(zos, accDir + "/2fa.txt", new byte[0]);
            String info = "WNYUN2\n" + userId + "\n" + dcId + "\n" + keyId + "\n" + keyName + "\n";
            putEntry(zos, accDir + "/account.txt", info.getBytes("UTF-8"));
            return true;
        } catch (Throwable t) {
            FileLog.e("WNYUN export tdata: " + t);
            return false;
        } finally {
            if (zos != null) try { zos.close(); } catch (Throwable ignored) {}
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static byte[] sha512(byte[] data) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-512").digest(data);
    }

    private static byte[] sha1(byte[] data) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-1").digest(data);
    }

    /** AES-IGE 加解密（TDesktop 本地存储使用的模式）。 */
    static final class AesIge {
        static byte[] pad(byte[] in) {
            if (in.length % 16 == 0) return in;
            byte[] out = new byte[(in.length / 16 + 1) * 16];
            System.arraycopy(in, 0, out, 0, in.length);
            return out;
        }

        static byte[] encrypt(byte[] plain, byte[] key, byte[] iv) throws Exception {
            plain = pad(plain);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"));
            byte[] out = new byte[plain.length];
            byte[] prevC = new byte[16];
            byte[] prevP = new byte[16];
            System.arraycopy(iv, 0, prevC, 0, 16);
            System.arraycopy(iv, 16, prevP, 0, 16);
            for (int i = 0; i < plain.length; i += 16) {
                byte[] blk = new byte[16];
                for (int j = 0; j < 16; j++) blk[j] = (byte) (plain[i + j] ^ prevP[j]);
                byte[] enc = c.update(blk);
                for (int j = 0; j < 16; j++) out[i + j] = (byte) (enc[j] ^ prevC[j]);
                System.arraycopy(out, i, prevC, 0, 16);
                System.arraycopy(plain, i, prevP, 0, 16);
            }
            return out;
        }

        static byte[] decrypt(byte[] ct, byte[] key, byte[] iv) throws Exception {
            int len = ct.length - ct.length % 16;
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"));
            byte[] out = new byte[len];
            byte[] prevC = new byte[16];
            byte[] prevP = new byte[16];
            System.arraycopy(iv, 0, prevC, 0, 16);
            System.arraycopy(iv, 16, prevP, 0, 16);
            for (int i = 0; i < len; i += 16) {
                byte[] blk = new byte[16];
                for (int j = 0; j < 16; j++) blk[j] = (byte) (ct[i + j] ^ prevC[j]);
                byte[] dec = c.update(blk);
                for (int j = 0; j < 16; j++) out[i + j] = (byte) (dec[j] ^ prevP[j]);
                System.arraycopy(ct, i, prevC, 0, 16);
                System.arraycopy(out, i, prevP, 0, 16);
            }
            return out;
        }

        /** tdata 解析结果。 */
        public static final class TdataResult {
            public int dcId;
            public byte[] authKey;
            public String error;   // 非空表示失败原因
            public String diag;    // 结构诊断信息
        }

        /**
         * 解析 key_datas（支持标准 TDesktop 无口令格式 + 多种兼容尝试），失败时返回诊断信息。
         */
        public static TdataResult parseTdata(byte[] raw) {
            TdataResult r = new TdataResult();
            try {
                if (raw == null || raw.length < 16
                        || raw[0] != 'T' || raw[1] != 'D' || raw[2] != 'F' || raw[3] != '$') {
                    r.error = "不是 TDF$ 容器（可能是第三方工具的自有格式）";
                    return r;
                }
                int off = 8;
                int saltlen = readIntBE(raw, off); off += 4;
                if (saltlen <= 0 || saltlen > 256 || off + saltlen > raw.length) {
                    r.error = "saltlen 异常: " + saltlen;
                    return r;
                }
                byte[] salt = new byte[saltlen];
                System.arraycopy(raw, off, salt, 0, saltlen); off += saltlen;

                int keylen = readIntBE(raw, off); off += 4;
                byte[] keyBlob = new byte[0];
                if (keylen > 0 && off + keylen <= raw.length) {
                    keyBlob = new byte[keylen];
                    System.arraycopy(raw, off, keyBlob, 0, keylen);
                    off += keylen;
                }
                int infolen = 0;
                byte[] info = new byte[0];
                if (off + 4 <= raw.length) {
                    infolen = readIntBE(raw, off); off += 4;
                    if (infolen > 0 && off + infolen <= raw.length) {
                        info = new byte[infolen];
                        System.arraycopy(raw, off, info, 0, infolen);
                        off += infolen;
                    }
                }
                r.diag = "salt=" + saltlen + "B, key=" + keylen + "B, info=" + infolen
                        + "B, 尾=" + (raw.length - off) + "B";

                // 策略 1：标准无口令 —— info 是 260(+pad) 字节密文
                TdataResult ok = tryDecryptInfo(salt, info, r.diag);
                if (ok != null) return ok;

                // 策略 2：keyBlob = [32B IV][256B 密文]（第三方变体）
                ok = tryDecryptKeyBlob(salt, keyBlob, info, r.diag);
                if (ok != null) return ok;

                // 策略 3：info 只有 32B → 该包不标准，明确报错
                r.error = "该包不是标准 Telegram Desktop tdata："
                        + (keylen > 0 ? "含 " + keylen + " 字节加密 key（可能设了本地密码，或为第三方格式）；" : "")
                        + (infolen > 0 && infolen < 260
                            ? "加密数据仅 " + infolen + " 字节，物理上装不下 256 字节 auth_key" : "未找到 auth_key");
                return r;
            } catch (Throwable t) {
                r.error = "解析异常: " + t.getClass().getSimpleName();
                return r;
            }
        }

        private static TdataResult tryDecryptInfo(byte[] salt, byte[] info, String diag) {
            if (info.length < 260) return null;
            try {
                byte[] dg = java.security.MessageDigest.getInstance("SHA-512").digest(concat(salt, salt));
                byte[] k = new byte[32], iv = new byte[32];
                System.arraycopy(dg, 0, k, 0, 32);
                System.arraycopy(dg, 32, iv, 0, 32);
                byte[] plain = decrypt(info, k, iv);
                if (plain.length < 260) return null;
                int dcId = ((plain[0] & 0xFF) << 24) | ((plain[1] & 0xFF) << 16)
                        | ((plain[2] & 0xFF) << 8) | (plain[3] & 0xFF);
                if (dcId < 1 || dcId > 5) return null;
                TdataResult r = new TdataResult();
                r.dcId = dcId;
                r.authKey = new byte[256];
                System.arraycopy(plain, 4, r.authKey, 0, 256);
                r.diag = diag;
                return r;
            } catch (Throwable t) {
                return null;
            }
        }

        private static TdataResult tryDecryptKeyBlob(byte[] salt, byte[] keyBlob, byte[] info, String diag) {
            if (keyBlob.length < 288) return null;
            try {
                byte[] dg = java.security.MessageDigest.getInstance("SHA-512").digest(concat(salt, salt));
                byte[] k = new byte[32];
                System.arraycopy(dg, 0, k, 0, 32);
                byte[] iv = new byte[32];
                System.arraycopy(keyBlob, 0, iv, 0, 32);
                byte[] ct = new byte[keyBlob.length - 32];
                System.arraycopy(keyBlob, 32, ct, 0, ct.length);
                byte[] plain = decrypt(ct, k, iv);
                if (plain.length >= 260) {
                    int dcId = ((plain[0] & 0xFF) << 24) | ((plain[1] & 0xFF) << 16)
                            | ((plain[2] & 0xFF) << 8) | (plain[3] & 0xFF);
                    if (dcId >= 1 && dcId <= 5) {
                        TdataResult r = new TdataResult();
                        r.dcId = dcId;
                        r.authKey = new byte[256];
                        System.arraycopy(plain, 4, r.authKey, 0, 256);
                        r.diag = diag + "（keyBlob 变体）";
                        return r;
                    }
                }
                // 若解出 256 字节且 info 前 4 字节是 dcId
                if (plain.length >= 256 && info.length >= 4) {
                    int dcId = ((info[0] & 0xFF) << 24) | ((info[1] & 0xFF) << 16)
                            | ((info[2] & 0xFF) << 8) | (info[3] & 0xFF);
                    if (dcId >= 1 && dcId <= 5) {
                        TdataResult r = new TdataResult();
                        r.dcId = dcId;
                        r.authKey = new byte[256];
                        System.arraycopy(plain, 0, r.authKey, 0, 256);
                        r.diag = diag + "（keyBlob+info.dcId）";
                        return r;
                    }
                }
                return null;
            } catch (Throwable t) {
                return null;
            }
        }

        private static int readIntBE(byte[] b, int off) {
            return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                    | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
        }
    }

    /* ---------------- 工具方法 ---------------- */

    private static void putEntry(ZipOutputStream zos, String path, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(path);
        zos.putNextEntry(e);
        if (data != null && data.length > 0) zos.write(data);
        zos.closeEntry();
    }

    /** TDF$ 容器：magic(4) + version(4 小端) + len(4 大端) + body */
    private static byte[] buildTdf(byte[] body, int version) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bos.write("TDF$".getBytes("UTF-8"));
            bos.write(intLittleEndian(version));
            bos.write(intBigEndian(body.length));
            bos.write(body);
            return bos.toByteArray();
        } catch (Throwable t) {
            FileLog.e("WNYUN buildTdf: " + t);
            return new byte[0];
        }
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
