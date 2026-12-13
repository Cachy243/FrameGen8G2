package com.destiny.framegen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

public class FrameGenService extends Service implements GlRenderer.Listener {

    static final String ACTION_START = "start";
    static final String ACTION_STOP = "stop";
    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    private static final String CHANNEL = "framegen";

    static volatile boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay vd;
    private GlRenderer renderer;
    private WindowManager wm;
    private FrameLayout overlay;
    private Surface captureSurface;
    private boolean skipOk;
    private int scrW, scrH, capW, capH, dpi;
    private Prefs prefs;
    private boolean accMode;
    private String lastFail;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopAll();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;

        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        running = true;

        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) { fail("No se pudo iniciar la captura."); return START_NOT_STICKY; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(FrameGenService.this::stopAll); }
        }, main);

        Prefs p = new Prefs(this);
        boolean useAcc = FgAccessibilityService.instance != null;
        Context wmCtx = useAcc ? FgAccessibilityService.instance : this;
        wm = wmCtx.getSystemService(WindowManager.class);

        Rect b = wm.getMaximumWindowMetrics().getBounds();
        scrW = b.width();
        scrH = b.height();
        dpi = getResources().getDisplayMetrics().densityDpi;
        float sc = p.scale() / 100f;
        capW = Math.max(64, Math.round(scrW * sc / 32f) * 32);
        capH = Math.max(64, Math.round(scrH * sc / 32f) * 32);

        prefs = p;
        accMode = useAcc;
        renderer = new GlRenderer(capW, capH, p.tuning(), this);
        renderer.start();
        addOverlay(wmCtx, useAcc, p.touchMode());
        main.postDelayed(diagTick, 2000);
        return START_NOT_STICKY;
    }

    private void addOverlay(Context ctx, boolean useAcc, boolean touchMode) {
        overlay = new FrameLayout(ctx);
        SurfaceView sv = new SurfaceView(ctx);
        sv.setZOrderOnTop(true);
        sv.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        overlay.addView(sv, new FrameLayout.LayoutParams(scrW, scrH));
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                skipOk = SkipCapture.apply(sv.getSurfaceControl());
                saveDiag();
                if (!skipOk) {
                    main.post(() -> fail("Tu sistema no deja ocultar la capa de la captura. No se puede usar en este dispositivo."));
                    return;
                }
                renderer.setOutputSurface(holder.getSurface(), sv.getWidth() > 0 ? sv.getWidth() : scrW, sv.getHeight() > 0 ? sv.getHeight() : scrH);
                maybeStartCapture();
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                if (skipOk) renderer.setOutputSurface(holder.getSurface(), w, h);
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if (renderer != null) renderer.setOutputSurface(null, 0, 0);
            }
        });

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                scrW, scrH,
                useAcc ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY : WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        // Sin accesibilidad, Android bloquea los toques si la capa es mas opaca que 0.8
        if (!useAcc && touchMode) lp.alpha = 0.8f;
        // Pedir la frecuencia de refresco mas alta (ej. 120 Hz en la RP6)
        try {
            Display d = ctx.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            Display.Mode cur = d.getMode();
            Display.Mode best = cur;
            for (Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth() && m.getPhysicalHeight() == cur.getPhysicalHeight()
                        && m.getRefreshRate() > best.getRefreshRate()) best = m;
            }
            lp.preferredDisplayModeId = best.getModeId();
        } catch (Throwable ignored) { }
        lp.setTitle("FrameGen8G2");
        wm.addView(overlay, lp);
    }

    @Override
    public void onCaptureSurfaceReady(Surface surface) {
        main.post(() -> {
            captureSurface = surface;
            maybeStartCapture();
        });
    }

    private void maybeStartCapture() {
        if (vd != null || captureSurface == null || !skipOk || projection == null) return;
        try {
            vd = projection.createVirtualDisplay("FrameGen8G2", capW, capH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, captureSurface, null, null);
        } catch (Throwable t) {
            fail("Error de captura: " + t.getMessage());
        }
    }

    @Override
    public void onError(String message) {
        main.post(() -> fail(message));
    }

    private void fail(String msg) {
        lastFail = msg;
        saveDiag();
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        stopAll();
    }

    private final Runnable diagTick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            saveDiag();
            main.postDelayed(this, 2000);
        }
    };

    /** Guarda un resumen para la pantalla "Diagnostico" de la app. */
    private void saveDiag() {
        if (prefs == null) return;
        StringBuilder b = new StringBuilder();
        b.append("Equipo: ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                .append(" | Android ").append(android.os.Build.VERSION.RELEASE).append('\n');
        b.append("App v").append(Remote.installedVersion(this)).append('\n');
        b.append("Pantalla ").append(scrW).append('x').append(scrH).append(" | captura ").append(capW).append('x').append(capH).append('\n');
        b.append("Modo toques (accesibilidad): ").append(accMode ? "si" : "no").append('\n');
        b.append("Ocultar capa de la captura: ").append(skipOk ? "OK" : "FALLO").append('\n');
        if (renderer != null) {
            b.append("GPU: ").append(renderer.glInfo).append('\n');
            b.append("Rendimiento: ").append(renderer.stats()).append('\n');
            if (!renderer.lastError.isEmpty()) b.append("Error GPU: ").append(renderer.lastError).append('\n');
        }
        if (lastFail != null) b.append("Fallo: ").append(lastFail).append('\n');
        b.append("Ajustes: modo ").append(prefs.mode()).append(", escala ").append(prefs.scale())
                .append("%, calidad ").append(prefs.quality()).append('\n');
        prefs.setDiag(b.toString());
    }

    private void stopAll() {
        main.removeCallbacks(diagTick);
        if (running) saveDiag();
        if (vd != null) { vd.release(); vd = null; }
        if (overlay != null && wm != null) {
            try { wm.removeViewImmediate(overlay); } catch (Throwable ignored) { }
            overlay = null;
        }
        if (renderer != null) { renderer.quit(); renderer = null; }
        if (projection != null) {
            MediaProjection pr = projection;
            projection = null;
            try { pr.stop(); } catch (Throwable ignored) { }
        }
        running = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (running) stopAll();
        super.onDestroy();
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "FrameGen activo", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, FrameGenService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle("FrameGen 8G2 activo")
                .setContentText("Toca \"Detener\" para apagarlo")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Detener", stop).build())
                .build();
    }
}
