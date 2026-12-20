package com.xuetong.localmusic;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * In-app updates from GitHub Releases.
 *
 * Flow: check https://api.github.com/repos/{owner}/{repo}/releases/latest
 * -> compare tag (v1.2.3) with the installed versionName
 * -> if newer, prompt, download the .apk asset, hand it to the system
 *    installer (Android always asks the user to confirm the install).
 *
 * This is the ONLY network use in the whole app.
 */
public class UpdateManager {

    public static String currentVersion(Activity a) {
        try {
            PackageInfo pi = a.getPackageManager().getPackageInfo(a.getPackageName(), 0);
            return pi.versionName == null ? "0.0.0" : pi.versionName;
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    /** Accepts "owner/repo" or a full github.com URL. Returns "" if invalid. */
    public static String normalizeRepo(String input) {
        if (input == null) return "";
        String s = input.trim();
        s = s.replace("https://github.com/", "").replace("http://github.com/", "");
        s = s.replace("git@github.com:", "");
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        String[] parts = s.split("/");
        if (parts.length != 2) return "";
        if (!parts[0].matches("[A-Za-z0-9_.-]+") || !parts[1].matches("[A-Za-z0-9_.-]+")) return "";
        return parts[0] + "/" + parts[1];
    }

    /** Compare dotted versions; a leading "v" is ignored. >0 means a is newer. */
    public static int compareVersions(String a, String b) {
        int[] va = parse(a), vb = parse(b);
        for (int i = 0; i < Math.max(va.length, vb.length); i++) {
            int x = i < va.length ? va[i] : 0;
            int y = i < vb.length ? vb[i] : 0;
            if (x != y) return x - y;
        }
        return 0;
    }

    private static int[] parse(String v) {
        if (v == null) return new int[]{0};
        String s = v.trim().toLowerCase();
        if (s.startsWith("v")) s = s.substring(1);
        int dash = s.indexOf('-');
        if (dash >= 0) s = s.substring(0, dash);
        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try { out[i] = Integer.parseInt(parts[i].replaceAll("[^0-9]", "")); }
            catch (Exception e) { out[i] = 0; }
        }
        return out;
    }

    /**
     * @param manual true when the user tapped "检查更新" (always report the
     *               result); false for the automatic on-launch check
     *               (silent unless a new version exists).
     */
    public static void check(Activity activity, boolean manual) {
        Prefs prefs = new Prefs(activity);
        String repo = normalizeRepo(prefs.githubRepo());
        if (repo.isEmpty()) {
            if (manual) {
                new AlertDialog.Builder(activity)
                    .setTitle("还没设置 GitHub 仓库")
                    .setMessage("在「我的」里填上仓库（格式：用户名/仓库名），"
                        + "之后发布新版本到 GitHub Releases，App 就会自动推送更新。")
                    .setPositiveButton("知道了", null)
                    .show();
            }
            return;
        }
        if (manual) Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            String error = null;
            JSONObject release = null;
            try {
                release = fetchLatestRelease(repo);
                prefs.setLastUpdateCheck(System.currentTimeMillis());
            } catch (Exception e) {
                error = friendlyError(e);
            }
            final JSONObject rel = release;
            final String err = error;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (err != null) {
                    if (manual) toast(activity, "检查更新失败：" + err);
                    return;
                }
                handleRelease(activity, prefs, rel, manual);
            });
        }).start();
    }

    private static JSONObject fetchLatestRelease(String repo) throws Exception {
        URL url = new URL("https://api.github.com/repos/" + repo + "/releases/latest");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "LocalMusic-Android-Updater");
        int code = conn.getResponseCode();
        if (code == 404) throw new Exception("仓库不存在，或还没有发布任何 Release");
        if (code == 403) throw new Exception("GitHub 接口限流，稍后再试");
        if (code != 200) throw new Exception("GitHub 返回 " + code);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        return new JSONObject(sb.toString());
    }

    private static void handleRelease(Activity activity, Prefs prefs, JSONObject rel, boolean manual) {
        String tag = rel.optString("tag_name", "");
        String current = currentVersion(activity);
        if (tag.isEmpty() || compareVersions(tag, current) <= 0) {
            if (manual) toast(activity, "已经是最新版本 v" + current);
            return;
        }
        if (!manual && tag.equals(prefs.ignoredVersion())) return;

        String notes = rel.optString("body", "").trim();
        if (notes.length() > 600) notes = notes.substring(0, 600) + "…";
        String apkUrl = null, apkName = null;
        long apkSize = 0;
        JSONArray assets = rel.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String name = a.optString("name", "");
                if (name.toLowerCase().endsWith(".apk")) {
                    apkUrl = a.optString("browser_download_url", "");
                    apkName = name;
                    apkSize = a.optLong("size", 0);
                    if (name.toLowerCase().startsWith("localmusic")) break;
                }
            }
        }
        final String url = apkUrl, name = apkName;
        final long size = apkSize;
        String msg = "当前 v" + current + " → 新版本 " + tag
            + (size > 0 ? "（" + (size / 1024 / 1024.0 < 1
                ? (size / 1024) + " KB"
                : String.format("%.1f MB", size / 1024.0 / 1024.0)) + "）" : "")
            + (notes.isEmpty() ? "" : "\n\n" + notes);

        AlertDialog.Builder b = new AlertDialog.Builder(activity)
            .setTitle("发现新版本 " + tag)
            .setMessage(msg)
            .setPositiveButton(url != null ? "立即更新" : "去 GitHub 下载", (d, w) -> {
                if (url != null) downloadAndInstall(activity, url, name, size);
                else openBrowser(activity, rel.optString("html_url", ""));
            })
            .setNegativeButton("稍后", null);
        if (!manual) {
            b.setNeutralButton("忽略此版本", (d, w) -> prefs.setIgnoredVersion(tag));
        }
        b.show();
    }

    private static void downloadAndInstall(Activity activity, String url, String name, long expectedSize) {
        // Android 8+: the app needs "install unknown apps" permission.
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity)
                .setTitle("需要允许安装")
                .setMessage("更新需要先允许「本地听」安装应用，点确定去系统设置打开开关，回来再点一次检查更新。")
                .setPositiveButton("去设置", (d, w) -> {
                    Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(i);
                })
                .setNegativeButton("取消", null)
                .show();
            return;
        }

        ProgressDialog progress = new ProgressDialog(activity);
        progress.setTitle("正在下载更新");
        progress.setMessage(name == null ? "update.apk" : name);
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(100);
        progress.setCancelable(false);
        progress.show();

        new Thread(() -> {
            String error = null;
            File outFile = null;
            try {
                File dir = new File(activity.getCacheDir(), "updates");
                if (!dir.exists()) dir.mkdirs();
                String safeName = name == null ? "update.apk" : new File(name).getName();
                outFile = new File(dir, safeName);

                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("User-Agent", "LocalMusic-Android-Updater");
                conn.setInstanceFollowRedirects(true);
                if (conn.getResponseCode() != 200) {
                    throw new Exception("下载失败，服务器返回 " + conn.getResponseCode());
                }
                long total = conn.getContentLengthLong();
                if (total <= 0) total = expectedSize;
                long done = 0;
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            activity.runOnUiThread(() -> progress.setProgress(pct));
                        }
                    }
                }
                if (expectedSize > 0 && outFile.length() != expectedSize) {
                    throw new Exception("文件大小对不上，下载可能不完整，请重试");
                }
            } catch (Exception e) {
                error = friendlyError(e);
            }
            final File apk = outFile;
            final String err = error;
            activity.runOnUiThread(() -> {
                progress.dismiss();
                if (err != null) { toast(activity, err); return; }
                install(activity, apk);
            });
        }).start();
    }

    private static void install(Activity activity, File apk) {
        Uri uri = Uri.parse("content://com.xuetong.localmusic.files/" + apk.getName());
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            activity.startActivity(i);
        } catch (Exception e) {
            toast(activity, "无法打开系统安装器：" + e.getMessage());
        }
    }

    private static void openBrowser(Activity activity, String url) {
        if (url == null || url.isEmpty()) return;
        try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (Exception ignored) {}
    }

    private static String friendlyError(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        if (m.contains("Unable to resolve host") || m.contains("No address")) {
            return "网络不通（检查更新是本 App 唯一用网的地方）";
        }
        return m;
    }

    private static void toast(Activity a, String s) {
        Toast.makeText(a, s, Toast.LENGTH_LONG).show();
    }
}
