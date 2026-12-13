package com.destiny.framegen;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

final class Prefs {
    private final SharedPreferences sp;

    Prefs(Context c) { sp = c.getSharedPreferences("framegen", Context.MODE_PRIVATE); }

    int mode() { return sp.getInt("mode", 0); }          // 0 adaptativo, 2,3,4
    int scale() { return sp.getInt("scale", 75); }       // % de resolucion de captura
    int quality() { return sp.getInt("quality", 0); }    // 0 normal, 1 alta
    boolean showFps() { return sp.getBoolean("fps", true); }
    boolean touchMode() { return sp.getBoolean("touch", false); }
    String remoteConfig() { return sp.getString("remote", "{}"); }
    String diag() { return sp.getString("diag", ""); }

    void setMode(int v) { sp.edit().putInt("mode", v).apply(); }
    void setScale(int v) { sp.edit().putInt("scale", v).apply(); }
    void setQuality(int v) { sp.edit().putInt("quality", v).apply(); }
    void setShowFps(boolean v) { sp.edit().putBoolean("fps", v).apply(); }
    void setTouchMode(boolean v) { sp.edit().putBoolean("touch", v).apply(); }
    void setRemoteConfig(String v) { sp.edit().putString("remote", v).apply(); }
    void setDiag(String v) { sp.edit().putString("diag", v).apply(); }

    /** Mensaje del desarrollador desde config.json (puede estar vacio). */
    String remoteMessage() {
        try { return new JSONObject(remoteConfig()).optString("message", ""); } catch (Exception e) { return ""; }
    }

    GlRenderer.Tuning tuning() {
        GlRenderer.Tuning t = new GlRenderer.Tuning();
        t.mode = mode();
        t.quality = quality();
        t.showFps = showFps();
        try {
            JSONObject j = new JSONObject(remoteConfig());
            t.diffThreshold = j.optInt("diffThreshold", t.diffThreshold);
            t.staticBias = (float) j.optDouble("staticBias", t.staticBias);
            t.blendLow = (float) j.optDouble("blendLow", t.blendLow);
            t.blendHigh = (float) j.optDouble("blendHigh", t.blendHigh);
            t.coarseRadius = j.optInt("coarseRadius", t.coarseRadius);
        } catch (Exception ignored) { }
        return t;
    }
}
