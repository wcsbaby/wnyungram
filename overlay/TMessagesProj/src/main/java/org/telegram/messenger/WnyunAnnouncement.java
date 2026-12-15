package org.telegram.messenger;

import android.app.Activity;
import org.telegram.ui.ActionBar.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * WNYUN: 客户端公告。
 *
 * 后台在 https://tg.wnyun.me/admin 编辑公告后，客户端下次启动会通过 /api/config 拿到，
 * 弹出对话框展示；用户可勾选「7 日内不再提示」，之后 7 天内不再弹出。
 *
 * 存储：announce_seen_id（已看过的公告 ID）、announce_snooze_until（静音截止时间戳）
 */
public final class WnyunAnnouncement {

    private static final String PREFS = "wnyun_announce";
    private static final long SNOOZE_MS = 7L * 24 * 60 * 60 * 1000;

    /** 从远端配置解析出的公告数据。 */
    public static volatile String annId = "";
    public static volatile String annTitle = "";
    public static volatile String annContent = "";

    private WnyunAnnouncement() {
    }

    /** 由 WnyunRemoteConfig 调用，保存解析结果。 */
    public static void set(String id, String title, String content) {
        annId = id == null ? "" : id;
        annTitle = title == null ? "" : title;
        annContent = content == null ? "" : content;
    }

    /** 主界面恢复时调用：满足条件则弹出公告。 */
    public static void tryShow(final Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        final String id = annId;
        final String content = annContent;
        if (TextUtils.isEmpty(id) || TextUtils.isEmpty(content)) {
            return;
        }
        try {
            SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String seenId = prefs.getString("announce_seen_id", "");
            long snoozeUntil = prefs.getLong("announce_snooze_until", 0L);
            long now = System.currentTimeMillis();

            boolean sameAsSeen = id.equals(seenId);
            boolean snoozed = now < snoozeUntil;
            if (snoozed) {
                return; // 静音期内，任何公告都不弹
            }
            if (sameAsSeen) {
                return; // 已确认过的同一条公告
            }

            final SharedPreferences.Editor editor = prefs.edit();
            final CheckBox checkBox = new CheckBox(activity);
            checkBox.setText("7 日内不再提示");
            checkBox.setTextSize(14);
            checkBox.setPadding(0, AndroidUtilities.dp(8), 0, 0);

            LinearLayout layout = new LinearLayout(activity);
            layout.setOrientation(LinearLayout.VERTICAL);
            int pad = AndroidUtilities.dp(20);
            layout.setPadding(pad, AndroidUtilities.dp(8), pad, 0);

            ScrollView scroll = new ScrollView(activity);
            TextView textView = new TextView(activity);
            textView.setText(content);
            textView.setTextSize(15);
            textView.setLineSpacing(AndroidUtilities.dp(3), 1.0f);
            scroll.addView(textView);
            layout.addView(scroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            layout.addView(checkBox);

            // 使用 Telegram 官方 AlertDialog（与 App 内其他弹窗同款样式）
            final AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle(TextUtils.isEmpty(annTitle) ? "公告" : annTitle);
            builder.setView(layout);
            builder.setPositiveButton("我知道了", (d, w) -> {
                editor.putString("announce_seen_id", id);
                if (checkBox.isChecked()) {
                    editor.putLong("announce_snooze_until", System.currentTimeMillis() + SNOOZE_MS);
                }
                editor.apply();
            });
            final AlertDialog dialog = builder.create();
            dialog.setCanceledOnTouchOutside(false);
            dialog.setCancelable(false);
            dialog.show();
            FileLog.d("WNYUN announcement shown: " + id);
        } catch (Throwable t) {
            FileLog.e("WNYUN announcement: " + t);
        }
    }
}