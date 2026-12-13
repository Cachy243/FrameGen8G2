package com.destiny.framegen;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 10;
    private static final int ACCENT = Color.rgb(0, 229, 160);

    private Prefs prefs;
    private TextView status;
    private Button startBtn;
    private TextView updText, msgText, diagText;
    private Button updBtn;
    private String pendingApk;
    private int pendingVer;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(16, 24, 32));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(dp(24), 0, 0, 0);
        cols.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        cols.addView(right, new LinearLayout.LayoutParams(0, -2, 1));

        TextView title = text("FrameGen 8G2", 30, ACCENT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        root.addView(text("Generación de frames para Odin 2 y Retroid Pocket 6", 15, Color.LTGRAY));
        status = text("", 15, Color.WHITE);
        status.setPadding(0, dp(10), 0, dp(10));
        root.addView(status);
        root.addView(cols);

        // Columna izquierda: permisos y boton
        left.addView(section("1. Permisos"));
        Button overlayBtn = button("Permitir mostrar sobre otras apps", false);
        overlayBtn.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()))));
        left.addView(overlayBtn);
        Button accBtn = button("(Opcional) Activar modo toques", false);
        accBtn.setOnClickListener(v -> {
            Toast.makeText(this, "Busca \"FrameGen 8G2 (toques)\" y actívalo", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        });
        left.addView(accBtn);
        TextView accHelp = text("Si no aparece activable: Ajustes > Apps > FrameGen 8G2 > ⋮ > Permitir ajustes restringidos.", 13, Color.GRAY);
        left.addView(accHelp);

        left.addView(section("2. Usar"));
        startBtn = button("INICIAR", true);
        startBtn.setOnClickListener(v -> toggle());
        left.addView(startBtn);
        left.addView(text("Luego abre tu juego o emulador. Para apagarlo: baja las notificaciones y toca \"Detener\".", 13, Color.GRAY));

        // Columna derecha: ajustes
        right.addView(section("Multiplicador"));
        right.addView(radios(new String[]{"Adaptativo (recomendado)", "x2", "x3", "x4"}, new int[]{0, 2, 3, 4},
                prefs.mode(), prefs::setMode));
        right.addView(section("Resolución de captura"));
        right.addView(radios(new String[]{"100% (más nítido)", "75% (equilibrado)", "50% (menos calor)"}, new int[]{100, 75, 50},
                prefs.scale(), prefs::setScale));
        right.addView(section("Calidad del movimiento"));
        right.addView(radios(new String[]{"Normal", "Alta (movimientos rápidos)"}, new int[]{0, 1},
                prefs.quality(), prefs::setQuality));
        right.addView(section("Extras"));
        CheckBox fps = check("Mostrar contador de FPS", prefs.showFps());
        fps.setOnCheckedChangeListener((c, on) -> prefs.setShowFps(on));
        right.addView(fps);
        CheckBox touch = check("Permitir toques sin modo toques (capa al 80%)", prefs.touchMode());
        touch.setOnCheckedChangeListener((c, on) -> prefs.setTouchMode(on));
        right.addView(touch);

        // Actualizaciones remotas
        root.addView(section("Actualizaciones"));
        msgText = text("", 15, Color.rgb(255, 214, 102));
        root.addView(msgText);
        updText = text("Versión instalada: v" + Remote.installedVersion(this), 15, Color.WHITE);
        root.addView(updText);
        updBtn = button("Buscar actualizaciones", false);
        updBtn.setOnClickListener(v -> onUpdateButton());
        root.addView(updBtn);

        // Diagnostico
        root.addView(section("Diagnóstico"));
        diagText = text("", 13, Color.LTGRAY);
        diagText.setTypeface(Typeface.MONOSPACE);
        root.addView(diagText);
        Button copy = button("Copiar diagnóstico (para enviarlo a Claude)", false);
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("FrameGen", diagText.getText()));
            Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show();
        });
        root.addView(copy);

        root.addView(section("Consejos"));
        root.addView(text("• Limita el juego a 30 o 60 FPS estables y luego genera frames.\n" +
                "• En la RP6 pon la pantalla a 120 Hz: 60 FPS del juego → 120 en pantalla.\n" +
                "• Funciona mejor en emuladores y juegos 3D. En menús puede verse algún borde raro.\n" +
                "• Añade un poco de retraso de control (1 frame).", 14, Color.LTGRAY));

        setContentView(scroll);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        startBtn.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        Remote.fetchConfig(this, this::refresh);
        if (pendingApk == null) checkUpdate(false);
    }

    private void checkUpdate(boolean manual) {
        if (manual) updText.setText("Buscando…");
        Remote.checkUpdate((ver, apk, notes, err) -> {
            int cur = Remote.installedVersion(this);
            if (err != null) {
                if (manual) updText.setText("No se pudo comprobar: " + err);
                return;
            }
            if (ver > cur && apk != null) {
                pendingApk = apk;
                pendingVer = ver;
                updText.setText("¡Nueva versión v" + ver + " disponible! (tienes v" + cur + ")" +
                        (notes.isEmpty() ? "" : "\n" + notes));
                updBtn.setText("Actualizar a v" + ver);
            } else {
                updText.setText("Tienes la última versión (v" + cur + ")");
            }
        });
    }

    private void onUpdateButton() {
        if (pendingApk == null) { checkUpdate(true); return; }
        if (!getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "Activa \"Permitir de esta fuente\" y vuelve", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        if (FrameGenService.running) {
            startService(new Intent(this, FrameGenService.class).setAction(FrameGenService.ACTION_STOP));
        }
        updBtn.setEnabled(false);
        Remote.downloadAndInstall(this, pendingApk, msg -> {
            updText.setText(msg);
            if (msg.startsWith("Error")) updBtn.setEnabled(true);
        });
    }

    private void refresh() {
        boolean ov = Settings.canDrawOverlays(this);
        boolean acc = FgAccessibilityService.instance != null;
        status.setText((ov ? "✔ Superposición permitida" : "✘ Falta permitir superposición") + "    " +
                (acc ? "✔ Modo toques activo" : "• Modo toques apagado (el mando funciona igual)"));
        startBtn.setText(FrameGenService.running ? "DETENER" : "INICIAR");
        String m = prefs.remoteMessage();
        msgText.setText(m);
        msgText.setVisibility(m.isEmpty() ? View.GONE : View.VISIBLE);
        String d = prefs.diag();
        diagText.setText(d.isEmpty() ? "Aún no hay datos. Pulsa INICIAR y juega un rato." : d);
    }

    private void toggle() {
        if (FrameGenService.running) {
            startService(new Intent(this, FrameGenService.class).setAction(FrameGenService.ACTION_STOP));
            startBtn.postDelayed(this::refresh, 400);
            return;
        }
        if (!Settings.canDrawOverlays(this) && FgAccessibilityService.instance == null) {
            Toast.makeText(this, "Primero permite \"mostrar sobre otras apps\"", Toast.LENGTH_LONG).show();
            return;
        }
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) {
            Toast.makeText(this, "Necesito el permiso de captura para funcionar", Toast.LENGTH_LONG).show();
            return;
        }
        Intent i = new Intent(this, FrameGenService.class)
                .setAction(FrameGenService.ACTION_START)
                .putExtra(FrameGenService.EXTRA_CODE, res)
                .putExtra(FrameGenService.EXTRA_DATA, data);
        startForegroundService(i);
        Toast.makeText(this, "Activado. Abre tu juego.", Toast.LENGTH_SHORT).show();
        startBtn.postDelayed(this::refresh, 500);
    }

    // ---------------- UI helpers

    private interface IntSetter { void set(int v); }

    private RadioGroup radios(String[] labels, int[] values, int current, IntSetter setter) {
        RadioGroup g = new RadioGroup(this);
        for (int i = 0; i < labels.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setText(labels[i]);
            r.setTextColor(Color.WHITE);
            r.setTextSize(16);
            r.setId(View.generateViewId());
            r.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));
            final int v = values[i];
            g.addView(r);
            if (v == current) r.setChecked(true);
            r.setOnCheckedChangeListener((btn, on) -> { if (on) setter.set(v); });
        }
        return g;
    }

    private CheckBox check(String label, boolean on) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextColor(Color.WHITE);
        c.setTextSize(16);
        c.setChecked(on);
        c.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        return c;
    }

    private TextView section(String s) {
        TextView t = text(s, 18, ACCENT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    private TextView text(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private Button button(String s, boolean primary) {
        Button btn = new Button(this);
        btn.setText(s);
        btn.setAllCaps(false);
        btn.setTextSize(primary ? 22 : 15);
        btn.setTextColor(primary ? Color.rgb(16, 24, 32) : Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(primary ? ACCENT : Color.rgb(45, 60, 75));
        bg.setStroke(dp(2), Color.TRANSPARENT);
        btn.setBackground(bg);
        btn.setOnFocusChangeListener((v, f) -> bg.setStroke(dp(3), f ? Color.WHITE : Color.TRANSPARENT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, primary ? dp(64) : dp(48));
        lp.setMargins(0, dp(6), 0, dp(6));
        btn.setLayoutParams(lp);
        btn.setGravity(Gravity.CENTER);
        return btn;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
