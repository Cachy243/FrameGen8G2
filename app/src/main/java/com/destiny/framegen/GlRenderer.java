package com.destiny.framegen;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Motor de frame generation en GPU (OpenGL ES 3).
 * 1) Copia cada captura a una textura con mipmaps.
 * 2) Descarta capturas repetidas (mismo frame del juego).
 * 3) Calcula el movimiento entre los 2 ultimos frames reales (piramide de 5 niveles + mediana).
 * 4) En cada refresco de pantalla dibuja un frame intermedio deformando los 2 frames reales.
 */
public class GlRenderer implements SurfaceTexture.OnFrameAvailableListener, Choreographer.FrameCallback {

    public interface Listener {
        void onCaptureSurfaceReady(Surface surface);
        void onError(String message);
    }

    /** Parametros ajustables (vienen de Prefs + configuracion remota). */
    public static final class Tuning {
        int mode;            // 0 adaptativo, 2/3/4 fijo
        int quality;         // 0 normal, 1 alta
        boolean showFps;
        int diffThreshold = 4;
        float staticBias = 0.7f;
        float blendLow = 0.15f, blendHigh = 0.40f;
        int coarseRadius = 6;
    }

    private static final String TAG = "FrameGen";
    private static final int TEXT_W = 520, TEXT_H = 56;

    private final int capW, capH;
    private final Tuning tun;
    private final Listener listener;

    private final HandlerThread thread = new HandlerThread("framegen-gl");
    private Handler h;
    private Choreographer choreographer;
    private volatile boolean running;

    private EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
    private EGLContext ctx = EGL14.EGL_NO_CONTEXT;
    private EGLConfig cfg;
    private EGLSurface pbuf = EGL14.EGL_NO_SURFACE;
    private EGLSurface win = EGL14.EGL_NO_SURFACE;
    private int winW, winH;

    private int oesTex;
    private SurfaceTexture st;
    private Surface capSurface;
    private boolean frameAvail;
    private final float[] texMatrix = new float[16];

    private final int[] frameTex = new int[3];
    private final int[] frameFbo = new int[3];
    private int diffTex, diffFbo, textTex;
    private int w32, h32;
    private ByteBuffer diffBuf;

    /** Pasos de la piramide de movimiento. */
    private static final int STEP_COARSE = 0, STEP_REFINE = 1, STEP_SMOOTH = 2;
    private int[] stepType, stepLod, stepTex, stepFbo, stepW, stepH, stepProg;
    private int motionTex;

    private int pCopy, pDiff, pWarp, pText;

    private int iA = -1, iB = -1, iSpare = 0;
    private long tB, tLastUnique;
    private double interval; // ns entre frames reales
    private boolean motionReady;

    // Estadisticas
    private int realCount, shownCount, capCount;
    private long fpsT0, procNs;
    private volatile int realFps, shownFps, capFps;
    private volatile float procMs;
    private boolean textValid;
    volatile String glInfo = "";
    volatile String lastError = "";

    public GlRenderer(int capW, int capH, Tuning t, Listener l) {
        this.capW = capW;
        this.capH = capH;
        this.tun = t;
        this.listener = l;
    }

    public String stats() {
        return "juego " + realFps + " fps, capturas " + capFps + "/s, pantalla " + shownFps + " fps, proceso " +
                String.format(java.util.Locale.US, "%.1f", procMs) + " ms";
    }

    public void start() {
        thread.start();
        h = new Handler(thread.getLooper());
        h.post(() -> {
            try {
                initGl();
                running = true;
                choreographer = Choreographer.getInstance();
                choreographer.postFrameCallback(this);
                listener.onCaptureSurfaceReady(capSurface);
            } catch (Throwable t) {
                Log.e(TAG, "init", t);
                lastError = "init: " + t;
                listener.onError("Error iniciando la GPU: " + t.getMessage());
            }
        });
    }

    /** Llamar desde el hilo principal cuando el SurfaceView del overlay cambia. Bloquea hasta aplicarlo. */
    public void setOutputSurface(Surface s, int w, int hgt) {
        if (h == null) return;
        CountDownLatch latch = new CountDownLatch(1);
        boolean posted = h.post(() -> {
            try {
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx);
                    if (win != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(dpy, win);
                        win = EGL14.EGL_NO_SURFACE;
                    }
                    if (s != null && s.isValid()) {
                        win = EGL14.eglCreateWindowSurface(dpy, cfg, s, new int[]{EGL14.EGL_NONE}, 0);
                        winW = w;
                        winH = hgt;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "surface", t);
                lastError = "surface: " + t;
            }
            latch.countDown();
        });
        if (!posted) return;
        try { latch.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    public void quit() {
        if (h == null) return;
        h.post(() -> {
            running = false;
            if (choreographer != null) choreographer.removeFrameCallback(this);
            try {
                if (st != null) st.release();
                if (capSurface != null) capSurface.release();
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (win != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, win);
                    if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, pbuf);
                    EGL14.eglDestroyContext(dpy, ctx);
                    EGL14.eglTerminate(dpy);
                }
            } catch (Throwable ignored) { }
            dpy = EGL14.EGL_NO_DISPLAY;
            thread.quitSafely();
        });
    }

    // ------------------------------------------------------------------ init

    private void initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize");
        int[] attr = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE};
        EGLConfig[] cfgs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, num, 0) || num[0] == 0) throw new RuntimeException("eglChooseConfig");
        cfg = cfgs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        if (ctx == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext");
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx);

        glInfo = GLES30.glGetString(GLES30.GL_RENDERER) + " | " + GLES30.glGetString(GLES30.GL_VERSION);
        String ext = GLES30.glGetString(GLES30.GL_EXTENSIONS);
        if (ext == null || !(ext.contains("GL_EXT_color_buffer_half_float") || ext.contains("GL_EXT_color_buffer_float")))
            throw new RuntimeException("La GPU no soporta texturas de movimiento (half float)");

        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        oesTex = t[0];
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        st = new SurfaceTexture(oesTex);
        st.setDefaultBufferSize(capW, capH);
        st.setOnFrameAvailableListener(this, h);
        capSurface = new Surface(st);

        int levels = 1 + (int) Math.floor(Math.log(Math.max(capW, capH)) / Math.log(2));
        for (int i = 0; i < 3; i++) {
            frameTex[i] = makeTex(capW, capH, GLES30.GL_RGBA8, levels, true);
            frameFbo[i] = makeFbo(frameTex[i]);
        }
        w32 = Math.max(1, capW >> 5);
        h32 = Math.max(1, capH >> 5);
        diffTex = makeTex(w32, h32, GLES30.GL_RGBA8, 1, false);
        diffFbo = makeFbo(diffTex);
        diffBuf = ByteBuffer.allocateDirect(w32 * h32 * 4).order(ByteOrder.nativeOrder());

        GLES30.glGenTextures(1, t, 0);
        textTex = t[0];
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textTex);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);

        pCopy = program(Shaders.COPY_OES);
        pDiff = program(Shaders.DIFF);
        pWarp = program(Shaders.WARP);
        pText = program(Shaders.TEXT);

        // Piramide: 1/32 grueso -> mediana -> 1/16 -> 1/8 -> mediana -> 1/4 -> mediana [-> 1/2 -> mediana en calidad alta]
        int pCoarse = program(Shaders.coarse(Math.max(3, Math.min(10, tun.coarseRadius))));
        int pRef2 = program(Shaders.refine(2));
        int pRef1 = program(Shaders.refine(1));
        int pSmooth = program(Shaders.SMOOTH);
        int[][] plan = tun.quality == 1
                ? new int[][]{{STEP_COARSE, 5}, {STEP_SMOOTH, 5}, {STEP_REFINE, 4}, {STEP_REFINE, 3}, {STEP_SMOOTH, 3},
                              {STEP_REFINE, 2}, {STEP_SMOOTH, 2}, {STEP_REFINE, 1}, {STEP_SMOOTH, 1}}
                : new int[][]{{STEP_COARSE, 5}, {STEP_SMOOTH, 5}, {STEP_REFINE, 4}, {STEP_REFINE, 3}, {STEP_SMOOTH, 3},
                              {STEP_REFINE, 2}, {STEP_SMOOTH, 2}};
        int n = plan.length;
        stepType = new int[n]; stepLod = new int[n]; stepTex = new int[n]; stepFbo = new int[n];
        stepW = new int[n]; stepH = new int[n]; stepProg = new int[n];
        for (int i = 0; i < n; i++) {
            stepType[i] = plan[i][0];
            stepLod[i] = plan[i][1];
            stepW[i] = Math.max(1, capW >> stepLod[i]);
            stepH[i] = Math.max(1, capH >> stepLod[i]);
            stepTex[i] = makeTex(stepW[i], stepH[i], GLES30.GL_RGBA16F, 1, false);
            stepFbo[i] = makeFbo(stepTex[i]);
            stepProg[i] = stepType[i] == STEP_COARSE ? pCoarse
                    : stepType[i] == STEP_SMOOTH ? pSmooth
                    : (stepLod[i] <= 2 ? pRef1 : pRef2);
        }
        motionTex = stepTex[n - 1];

        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        int err = GLES30.glGetError();
        if (err != GLES30.GL_NO_ERROR) throw new RuntimeException("GL error " + err);
    }

    private static int makeTex(int w, int hgt, int fmt, int lv, boolean mip) {
        int[] t = new int[1];
        GLES30.glGenTextures(1, t, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0]);
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, lv, fmt, w, hgt);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, mip ? GLES30.GL_LINEAR_MIPMAP_NEAREST : GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return t[0];
    }

    private static int makeFbo(int tex) {
        int[] f = new int[1];
        GLES30.glGenFramebuffers(1, f, 0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0]);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0);
        int status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) throw new RuntimeException("FBO incompleto " + status);
        return f[0];
    }

    private static int compile(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Shader: " + GLES30.glGetShaderInfoLog(s));
        return s;
    }

    private static int program(String frag) {
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, Shaders.VERT));
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, frag));
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Link: " + GLES30.glGetProgramInfoLog(p));
        return p;
    }

    // ------------------------------------------------------------------ helpers

    private static void bindTex(int prog, String name, int unit, int target, int tex) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit);
        GLES30.glBindTexture(target, tex);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, name), unit);
    }

    private static void u2(int prog, String n, float a, float b) { GLES30.glUniform2f(GLES30.glGetUniformLocation(prog, n), a, b); }
    private static void u1(int prog, String n, float a) { GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, n), a); }

    private static void target(int fbo, int w, int hgt) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
        GLES30.glViewport(0, 0, w, hgt);
    }

    private static void draw() { GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3); }

    // ------------------------------------------------------------------ frames

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        frameAvail = true;
    }

    private void processCapture() {
        long p0 = System.nanoTime();
        st.updateTexImage();
        st.getTransformMatrix(texMatrix);
        long ts = st.getTimestamp();
        capCount++;

        int dst = iSpare;
        GLES30.glUseProgram(pCopy);
        target(frameFbo[dst], capW, capH);
        bindTex(pCopy, "uTex", 0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pCopy, "uM"), 1, false, texMatrix, 0);
        draw();
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[dst]);
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D);

        if (iB >= 0 && !isDifferent(frameTex[iB], frameTex[dst])) return; // frame repetido

        realCount++;
        long dt = ts - tLastUnique;
        if (tLastUnique > 0 && dt > 2_000_000L && dt < 200_000_000L) {
            interval = interval == 0 ? dt : interval * 0.8 + dt * 0.2;
        }
        tLastUnique = ts;
        tB = ts;

        if (iB < 0) {
            iB = dst;
        } else {
            int old = iA;
            iA = iB;
            iB = dst;
            if (old >= 0) iSpare = old;
        }
        if (iSpare == iA || iSpare == iB) {
            for (int i = 0; i < 3; i++) if (i != iA && i != iB) { iSpare = i; break; }
        }
        if (iA >= 0) computeMotion();
        procNs += System.nanoTime() - p0;
    }

    private boolean isDifferent(int texA, int texB) {
        GLES30.glUseProgram(pDiff);
        target(diffFbo, w32, h32);
        bindTex(pDiff, "uA", 0, GLES30.GL_TEXTURE_2D, texA);
        bindTex(pDiff, "uB", 1, GLES30.GL_TEXTURE_2D, texB);
        u2(pDiff, "uTexel", 8f / capW, 8f / capH);
        draw();
        diffBuf.clear();
        GLES30.glReadPixels(0, 0, w32, h32, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, diffBuf);
        int n = w32 * h32;
        int thr = tun.diffThreshold;
        for (int i = 0; i < n; i++) {
            if ((diffBuf.get(i * 4) & 0xFF) > thr) return true;
        }
        return false;
    }

    private void computeMotion() {
        int a = frameTex[iA], b = frameTex[iB];
        int prev = 0;
        for (int i = 0; i < stepType.length; i++) {
            int p = stepProg[i];
            GLES30.glUseProgram(p);
            target(stepFbo[i], stepW[i], stepH[i]);
            if (stepType[i] == STEP_SMOOTH) {
                bindTex(p, "uM", 0, GLES30.GL_TEXTURE_2D, prev);
            } else {
                bindTex(p, "uA", 0, GLES30.GL_TEXTURE_2D, a);
                bindTex(p, "uB", 1, GLES30.GL_TEXTURE_2D, b);
                if (stepType[i] == STEP_REFINE) bindTex(p, "uM", 2, GLES30.GL_TEXTURE_2D, prev);
                u1(p, "uLod", stepLod[i]);
            }
            u2(p, "uTexel", 1f / stepW[i], 1f / stepH[i]);
            draw();
            prev = stepTex[i];
        }
        motionReady = true;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!running) return;
        choreographer.postFrameCallback(this);
        try {
            if (frameAvail) {
                frameAvail = false;
                processCapture();
            }
            if (win == EGL14.EGL_NO_SURFACE) return;
            if (!EGL14.eglMakeCurrent(dpy, win, win, ctx)) return;
            EGL14.eglSwapInterval(dpy, 1);
            renderOutput(frameTimeNanos);
            EGL14.eglSwapBuffers(dpy, win);
            shownCount++;
            updateFps(frameTimeNanos);
            EGL14.eglMakeCurrent(dpy, pbuf, pbuf, ctx);
        } catch (Throwable t) {
            Log.e(TAG, "frame", t);
            lastError = "frame: " + t;
        }
    }

    private void renderOutput(long now) {
        target(0, winW, winH);
        if (iB < 0) {
            GLES30.glClearColor(0f, 0f, 0f, 0f); // transparente hasta tener frames
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            return;
        }
        float t = 1f;
        if (iA >= 0 && motionReady && interval > 0) {
            t = (float) ((now - tB) / interval);
            t = Math.max(0f, Math.min(1f, t));
            if (tun.mode >= 2) t = Math.min(1f, (float) Math.floor(t * tun.mode + 1e-3f) / tun.mode);
        }
        int a = iA >= 0 ? frameTex[iA] : frameTex[iB];
        GLES30.glUseProgram(pWarp);
        bindTex(pWarp, "uA", 0, GLES30.GL_TEXTURE_2D, a);
        bindTex(pWarp, "uB", 1, GLES30.GL_TEXTURE_2D, frameTex[iB]);
        bindTex(pWarp, "uM", 2, GLES30.GL_TEXTURE_2D, motionTex);
        u1(pWarp, "uT", t);
        u1(pWarp, "uUseMotion", (iA >= 0 && motionReady) ? 1f : 0f);
        u1(pWarp, "uStaticBias", tun.staticBias);
        u2(pWarp, "uBlendRange", tun.blendLow, tun.blendHigh);
        draw();

        if (tun.showFps && textValid) {
            GLES30.glViewport(16, winH - TEXT_H - 16, TEXT_W, TEXT_H);
            GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
            GLES30.glUseProgram(pText);
            bindTex(pText, "uTex", 0, GLES30.GL_TEXTURE_2D, textTex);
            draw();
            GLES30.glDisable(GLES30.GL_BLEND);
        }
    }

    private void updateFps(long now) {
        if (fpsT0 == 0) fpsT0 = now;
        if (now - fpsT0 < 1_000_000_000L) return;
        double s = (now - fpsT0) / 1e9;
        realFps = (int) Math.round(realCount / s);
        shownFps = (int) Math.round(shownCount / s);
        capFps = (int) Math.round(capCount / s);
        procMs = realCount > 0 ? (float) (procNs / 1e6 / Math.max(1, capCount)) : 0f;
        realCount = 0;
        shownCount = 0;
        capCount = 0;
        procNs = 0;
        fpsT0 = now;
        if (tun.showFps) uploadText("Juego " + realFps + " -> Pantalla " + shownFps + " fps  " +
                String.format(java.util.Locale.US, "%.1fms", procMs));
    }

    private void uploadText(String s) {
        Bitmap bmp = Bitmap.createBitmap(TEXT_W, TEXT_H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint bg = new Paint();
        bg.setColor(0xAA000000);
        c.drawRoundRect(0, 0, TEXT_W, TEXT_H, 14, 14, bg);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.rgb(0, 229, 160));
        p.setTextSize(28);
        p.setFakeBoldText(true);
        c.drawText(s, 14, 38, p);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textTex);
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
        textValid = true;
    }
}
