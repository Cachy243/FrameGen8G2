package com.destiny.framegen;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Actualizaciones remotas desde GitHub:
 *  - config.json del repo: ajustes del motor y avisos (sin reinstalar).
 *  - Releases: nuevas versiones del APK, se instalan desde la app.
 */
final class Remote {
    static final String OWNER = "Cachy243";
    static final String REPO = "FrameGen8G2";
    static final String CONFIG_URL = "https://raw.githubusercontent.com/" + OWNER + "/" + REPO + "/main/config.json";
    static final String RELEASE_URL = "https://api.github.com/repos/" + OWNER + "/" + REPO + "/releases/latest";

    private Remote() { }

    interface UpdateCallback { void onResult(int version, String apkUrl, String notes, String error); }
    interface Progress { void onProgress(String msg); }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static int installedVersion(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return (int) pi.getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    static String get(String url) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(10000);
        con.setReadTimeout(15000);
        con.setRequestProperty("Accept", "application/vnd.github+json");
        con.setRequestProperty("Cache-Control", "no-cache");
        con.setUseCaches(false);
        int code = con.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        try (InputStream in = con.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }

    /** Descarga config.json y la guarda. Se aplica la proxima vez que se pulse INICIAR. */
    static void fetchConfig(Context c, Runnable done) {
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                String s = get(CONFIG_URL + "?t=" + System.currentTimeMillis());
                new JSONObject(s); // validar
                new Prefs(app).setRemoteConfig(s);
            } catch (Exception ignored) { }
            MAIN.post(done);
        }).start();
    }

    static void checkUpdate(UpdateCallback cb) {
        new Thread(() -> {
            int ver = 0;
            String apk = null, notes = "", err = null;
            try {
                JSONObject j = new JSONObject(get(RELEASE_URL));
                String tag = j.optString("tag_name", "v0").replaceAll("[^0-9]", "");
                ver = tag.isEmpty() ? 0 : Integer.parseInt(tag);
                notes = j.optString("body", "");
                JSONArray as = j.optJSONArray("assets");
                if (as != null) for (int i = 0; i < as.length(); i++) {
                    JSONObject a = as.getJSONObject(i);
                    if (a.optString("name").endsWith(".apk")) { apk = a.optString("browser_download_url"); break; }
                }
                if (apk == null) err = "La versión no tiene APK";
            } catch (Exception e) {
                err = e.getMessage();
            }
            final int v = ver; final String u = apk, n = notes, e2 = err;
            MAIN.post(() -> cb.onResult(v, u, n, e2));
        }).start();
    }

    /** Descarga el APK y lo instala con PackageInstaller (Android pide confirmacion). */
    static void downloadAndInstall(Context c, String apkUrl, Progress p) {
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                PackageInstaller pi = app.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(app.getPackageName());
                int sid = pi.createSession(params);
                try (PackageInstaller.Session s = pi.openSession(sid)) {
                    HttpURLConnection con = (HttpURLConnection) new URL(apkUrl).openConnection();
                    con.setInstanceFollowRedirects(true);
                    con.setConnectTimeout(15000);
                    con.setReadTimeout(30000);
                    int code = con.getResponseCode();
                    if (code != 200) throw new Exception("HTTP " + code);
                    long total = con.getContentLengthLong();
                    try (InputStream in = con.getInputStream(); OutputStream out = s.openWrite("app.apk", 0, total > 0 ? total : -1)) {
                        byte[] buf = new byte[65536];
                        long done = 0, lastShown = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done += n;
                            if (total > 0 && done - lastShown > total / 20) {
                                lastShown = done;
                                long pct = done * 100 / total;
                                MAIN.post(() -> p.onProgress("Descargando… " + pct + "%"));
                            }
                        }
                        s.fsync(out);
                    }
                    Intent i = new Intent(app, InstallReceiver.class);
                    PendingIntent pend = PendingIntent.getBroadcast(app, sid, i,
                            PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                    MAIN.post(() -> p.onProgress("Instalando…"));
                    s.commit(pend.getIntentSender());
                }
            } catch (Exception e) {
                MAIN.post(() -> p.onProgress("Error al actualizar: " + e.getMessage()));
            }
        }).start();
    }
}
