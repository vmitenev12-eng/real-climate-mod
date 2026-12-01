package com.realclimate.client;

import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Снимки матриц неба из LevelRenderer.renderSky (их делает MixinSkyCapture): матрица вида, матрица в момент рисования солнца и
 * матрица в момент рисования луны. Так облака берут направления на солнце и луну ровно такими, какими небо рисует
 * сами диски, с наклоном по широте и реальной фазой, и ничего не дублируют.
 * Направление в мировых осях (x - восток, y - вверх, z - юг): dir = inverse(view) * diskMatrix * (0, +-1, 0).
 */
public final class SkyCapture {
    private static final Matrix4f VIEW = new Matrix4f();
    private static final Matrix4f SUN = new Matrix4f();
    private static final Matrix4f MOON = new Matrix4f();
    private static volatile boolean haveView;
    private static volatile boolean haveSun;
    private static volatile boolean haveMoon;

    private SkyCapture() {
    }

    public static synchronized void setView(Matrix4f m) {
        VIEW.set(m);
        haveView = true;
    }

    public static synchronized void setSun(Matrix4f m) {
        SUN.set(m);
        haveSun = true;
    }

    public static synchronized void setMoon(Matrix4f m) {
        MOON.set(m);
        haveMoon = true;
    }

    public static boolean ready() {
        return haveView && haveSun && haveMoon;
    }

    private static synchronized Vector3f dir(Matrix4f disk, float y) {
        Matrix4f inv = new Matrix4f(VIEW).invert();
        Matrix4f c = inv.mul(disk, new Matrix4f());
        Vector3f d = new Vector3f(0.0F, y, 0.0F);
        c.transformDirection(d);
        if (d.lengthSquared() > 1.0e-8F) {
            d.normalize();
        } else {
            d.set(0.0F, 1.0F, 0.0F);
        }
        return d;
    }

    /** Направление на центр солнечного диска. */
    public static Vector3f sunDir() {
        return dir(SUN, 1.0F);
    }

    /** Направление на центр лунного диска (диск луны рисуется на y = -100). */
    public static Vector3f moonDir() {
        return dir(MOON, -1.0F);
    }
}
