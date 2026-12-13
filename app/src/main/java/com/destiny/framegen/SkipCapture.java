package com.destiny.framegen;

import android.util.Log;
import android.view.SurfaceControl;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Method;

/**
 * Marca la capa del overlay para que NO salga en la captura de pantalla.
 * Sin esto la app se capturaria a si misma y la imagen se congelaria.
 * Usa SurfaceControl.Transaction.setSkipScreenshot (API oculta, Android 12+).
 */
final class SkipCapture {
    private SkipCapture() { }

    static boolean apply(SurfaceControl sc) {
        if (sc == null) return false;
        try {
            HiddenApiBypass.addHiddenApiExemptions("L");
        } catch (Throwable ignored) { }
        try {
            SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
            Method m = SurfaceControl.Transaction.class.getMethod("setSkipScreenshot", SurfaceControl.class, boolean.class);
            m.invoke(tx, sc, true);
            tx.apply();
            return true;
        } catch (Throwable t) {
            Log.e("FrameGen", "setSkipScreenshot", t);
        }
        try {
            Object tx = new SurfaceControl.Transaction();
            HiddenApiBypass.invoke(SurfaceControl.Transaction.class, tx, "setSkipScreenshot", sc, true);
            ((SurfaceControl.Transaction) tx).apply();
            return true;
        } catch (Throwable t) {
            Log.e("FrameGen", "setSkipScreenshot bypass", t);
        }
        return false;
    }
}
