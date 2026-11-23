package com.pixr.app;

/** Façade Java du moteur natif, utilisée uniquement par le banc de test sur PC (même signature JNI que l'app). */
public class NativeEngine {
    public native int[] fuse(int[][] frames, int w, int h, int grain);
    public native int[] fuseBurst(int[][] frames, int w, int h, int factor, float[] params);
    public native int[] autoEnhance(int[] src, int w, int h, float[] params);
    public native float[] analyzeImage(int[] src, int w, int h);
    public native int[] upscale(int[] src, int w, int h, int factor, int mode, int grain, int tile);
    public native int[] fuseRawBurst(short[][] frames, int w, int h, int cfa, int[] blackLevels, int whiteLevel,
                                     float[] gains, float[] ccm, int factor, int[] cropRect, boolean textMode,
                                     float[] tone);
}
