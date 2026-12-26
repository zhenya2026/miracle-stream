package com.miracle.stream;

import android.app.Activity;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.InputStream;
import java.util.Locale;

/**
 * 公用文件传输 UI 辅助：进度弹窗、速度/体积格式化、URI 元信息查询。
 * 统一 MainActivity 与 StreamActivity 的传输弹窗逻辑，消除重复代码。
 */
final class TransferUiHelper {
    private final Activity activity;
    private AlertDialog dialog;
    private TextView infoText;
    private ProgressBar progressBar;
    private volatile String routeLabel = "";

    TransferUiHelper(Activity activity) {
        this.activity = activity;
    }

    void setRoute(String route) {
        this.routeLabel = route == null ? "" : route;
        activity.runOnUiThread(() -> update(-1, -1, -1, -1));
    }

    String route() {
        return routeLabel;
    }

    void show(String title) {
        dismiss();
        routeLabel = "";
        int pad = dp(activity, 20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(activity, 12), pad, dp(activity, 4));
        infoText = new TextView(activity);
        infoText.setText("正在连接计算机…");
        infoText.setTextSize(14);
        box.addView(infoText);

        progressBar = new ProgressBar(activity, null,
                android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 12);
        box.addView(progressBar, lp);

        dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("后台继续", (d, w) -> dismiss())
                .setCancelable(true)
                .show();
    }

    /** done < 0 表示仅刷新连接路线。 */
    void update(long done, long total, int percent, long bps) {
        if (dialog == null || !dialog.isShowing() || infoText == null) return;
        String route = routeLabel.isEmpty()
                ? "正在连接计算机…"
                : ("局域网直连".equals(routeLabel) ? "局域网直连（同一 WiFi）" : "远程连接");
        if (done < 0) {
            infoText.setText(route);
            return;
        }
        if (progressBar != null) progressBar.setProgress(Math.max(0, percent));
        String eta = "";
        if (bps > 0 && total > done) {
            long sec = (total - done) / bps;
            eta = " · 剩余约 " + (sec >= 60 ? (sec / 60) + " 分 " + (sec % 60) + " 秒" : sec + " 秒");
        }
        infoText.setText(route + "\n" + percent + "% · "
                + formatBytes(done) + " / " + formatBytes(total)
                + " · " + formatSpeed(bps) + eta);
    }

    void finish(boolean ok, String message) {
        activity.runOnUiThread(() -> {
            dismiss();
            Toast.makeText(activity, (ok ? "" : "失败：") + message, Toast.LENGTH_LONG).show();
        });
    }

    void dismiss() {
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {
            }
            dialog = null;
        }
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0);
    }

    static String formatSpeed(long bps) {
        if (bps <= 0) return "测速中…";
        if (bps < 1024 * 1024) return String.format(Locale.US, "%.0f KB/s", bps / 1024.0);
        return String.format(Locale.US, "%.1f MB/s", bps / 1048576.0);
    }

    static String queryDisplayName(Context ctx, Uri uri) {
        try (Cursor c = ctx.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) return c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return "miracle-file-" + System.currentTimeMillis();
    }

    static long querySize(Context ctx, Uri uri) {
        try (Cursor c = ctx.getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (Exception ignored) {
        }
    }

    static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }
}
