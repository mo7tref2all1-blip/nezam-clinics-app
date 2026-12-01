package online.nezam.clinics;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-app updates for the APK distributed outside Google Play.
 * The clinic system answers {APP_URL}index.php?p=app_version with:
 * {"versionCode":3,"versionName":"1.2.0","url":"…","notes":"…","mandatory":false,"sha256":"…","size":123}
 * A newer versionCode shows a dialog → the APK is downloaded, its SHA-256 checked, then Android's installer opens.
 * Android always asks the user to confirm the install, and only accepts an APK signed with the same key.
 */
class Updater {
    private static final long CHECK_EVERY_MS = 6 * 60 * 60 * 1000L; // re-check when the app comes back after 6h
    private static final String PREFS = "updater";

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final SharedPreferences prefs;

    private boolean busy;            // a check/download/dialog is in progress
    private JSONObject pendingInfo;  // update waiting for the "unknown apps" permission or a mandatory re-prompt
    private File downloaded;
    private boolean waitingForPermission;
    private AlertDialog dialog;

    Updater(Activity activity) {
        this.activity = activity;
        this.prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Call from onCreate (force=true) and onResume (force=false). */
    void check(boolean force) {
        if (!BuildConfig.SELF_UPDATE || busy) return;
        long last = prefs.getLong("last_check", 0);
        if (!force && System.currentTimeMillis() - last < CHECK_EVERY_MS) return;
        busy = true;
        io.execute(() -> {
            JSONObject info = null;
            try {
                info = new JSONObject(httpGet(BuildConfig.APP_URL + "index.php?p=app_version"));
                prefs.edit().putLong("last_check", System.currentTimeMillis()).apply();
            } catch (Exception ignored) {
                // offline or server without the endpoint → try again next time
            }
            final JSONObject result = info;
            main.post(() -> {
                busy = false;
                if (result != null && result.optInt("versionCode", 0) > BuildConfig.VERSION_CODE
                        && !TextUtils.isEmpty(result.optString("url"))) {
                    offer(result);
                }
            });
        });
    }

    /** Call from onResume: finish an install that was waiting for permission, or re-prompt a mandatory update. */
    void onResume() {
        if (!BuildConfig.SELF_UPDATE) return;
        if (waitingForPermission && downloaded != null) {
            waitingForPermission = false;
            if (canInstall()) {
                install(downloaded);
            } else if (pendingInfo != null && pendingInfo.optBoolean("mandatory")) {
                offer(pendingInfo);
            }
            return;
        }
        if (pendingInfo != null && pendingInfo.optBoolean("mandatory") && !busy && (dialog == null || !dialog.isShowing())) {
            offer(pendingInfo); // the user backed out of the installer — a mandatory update keeps asking
            return;
        }
        check(false);
    }

    // ------------------------------------------------------------------ UI

    private void offer(JSONObject info) {
        if (activity.isFinishing()) return;
        pendingInfo = info;
        boolean mandatory = info.optBoolean("mandatory");
        String notes = info.optString("notes").trim();
        String size = info.optLong("size") > 0 ? String.format(Locale.US, " (%.1f ميجا)", info.optLong("size") / 1048576.0) : "";
        StringBuilder msg = new StringBuilder();
        msg.append("النسخة ").append(info.optString("versionName")).append(" متاحة").append(size).append(".");
        if (!notes.isEmpty()) msg.append("\n\nالجديد:\n").append(notes);
        if (mandatory) msg.append("\n\nالتحديث ده مطلوب عشان تكمل استخدام التطبيق.");

        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle("تحديث جديد متاح")
                .setView(rtlText(msg.toString()))
                .setCancelable(!mandatory)
                .setPositiveButton("تحديث الآن", (d, w) -> download(info));
        if (!mandatory) b.setNegativeButton("لاحقاً", (d, w) -> pendingInfo = null);
        dismiss();
        dialog = b.show();
    }

    private void download(JSONObject info) {
        busy = true;
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        TextView label = new TextView(activity);
        label.setText("جاري تنزيل التحديث…");
        label.setTextDirection(View.TEXT_DIRECTION_RTL);
        label.setGravity(Gravity.START);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = dp(22);
        box.setPadding(pad, dp(18), pad, dp(6));
        box.addView(label);
        box.addView(bar);
        dismiss();
        dialog = new AlertDialog.Builder(activity).setTitle("تحديث التطبيق").setView(box).setCancelable(false).show();

        io.execute(() -> {
            File out = new File(new File(activity.getCacheDir(), "updates"), "update.apk");
            String error = null;
            try {
                File dir = out.getParentFile();
                if (dir != null && !dir.exists()) dir.mkdirs();
                if (out.exists()) out.delete();
                HttpURLConnection c = open(info.getString("url"));
                long total = c.getContentLengthLong();
                if (total <= 0) total = info.optLong("size", -1);
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int n, lastPct = -1;
                    while ((n = in.read(buf)) != -1) {
                        fo.write(buf, 0, n);
                        sha.update(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            final int pct = (int) (done * 100 / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                main.post(() -> {
                                    bar.setIndeterminate(false);
                                    bar.setProgress(pct);
                                    label.setText("جاري تنزيل التحديث… " + pct + "%");
                                });
                            }
                        }
                    }
                } finally {
                    c.disconnect();
                }
                String expected = info.optString("sha256").trim().toLowerCase(Locale.US);
                if (!expected.isEmpty() && !expected.equals(hex(sha.digest()))) {
                    out.delete();
                    error = "الملف اللي نزل مش سليم. جرّب تاني.";
                }
            } catch (Exception e) {
                error = "تعذر تنزيل التحديث. اتأكد من الإنترنت وجرّب تاني.";
            }
            final String err = error;
            main.post(() -> {
                busy = false;
                dismiss();
                if (err != null) {
                    showError(err, info);
                } else {
                    downloaded = out;
                    install(out);
                }
            });
        });
    }

    private void install(File apk) {
        if (!canInstall()) {
            // Android 8+: the user allows "install unknown apps" for this app once
            dismiss();
            dialog = new AlertDialog.Builder(activity)
                    .setTitle("خطوة واحدة")
                    .setView(rtlText("عشان التحديث يتسطب، فعّل «السماح من هذا المصدر» للتطبيق في الصفحة اللي هتفتح، وبعدين ارجع."))
                    .setCancelable(false)
                    .setPositiveButton("فتح الإعدادات", (d, w) -> {
                        waitingForPermission = true;
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName())));
                        } catch (Exception e) {
                            waitingForPermission = false;
                        }
                    })
                    .show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
        } catch (Exception e) {
            showError("تعذر فتح شاشة التثبيت.", pendingInfo);
        }
    }

    private void showError(String message, JSONObject info) {
        if (activity.isFinishing()) return;
        boolean mandatory = info != null && info.optBoolean("mandatory");
        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle("التحديث")
                .setView(rtlText(message))
                .setCancelable(!mandatory);
        if (info != null) b.setPositiveButton("إعادة المحاولة", (d, w) -> download(info));
        if (!mandatory) b.setNegativeButton("إغلاق", null);
        dismiss();
        dialog = b.show();
    }

    // ------------------------------------------------------------------ helpers

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.getPackageManager().canRequestPackageInstalls();
    }

    private void dismiss() {
        if (dialog != null && dialog.isShowing()) {
            try { dialog.dismiss(); } catch (Exception ignored) { }
        }
        dialog = null;
    }

    private View rtlText(String text) {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextSize(15);
        t.setLineSpacing(0, 1.25f);
        t.setTextDirection(View.TEXT_DIRECTION_RTL);
        t.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        t.setGravity(Gravity.START);
        int pad = dp(22);
        t.setPadding(pad, dp(14), pad, dp(4));
        return t;
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    private static HttpURLConnection open(String url) throws Exception {
        // follow redirects manually (HttpURLConnection won't switch http→https on its own)
        for (int i = 0; i < 5; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", "NezamClinicsApp/" + BuildConfig.VERSION_NAME);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new Exception("HTTP " + code);
            }
            return c;
        }
        throw new Exception("Too many redirects");
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bo.write(buf, 0, n);
                if (bo.size() > 64 * 1024) break; // a version file is tiny
            }
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.US, "%02x", x));
        return s.toString();
    }
}
