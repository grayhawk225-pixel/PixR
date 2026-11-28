import com.pixr.app.NativeEngine;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * Mesure ce que l'amélioration automatique change réellement, par niveau d'intensité.
 * Usage : java EnhanceBench <libpixr_engine.so> <photo.png|jpg> [dossier_de_sortie]
 * Les réglages reproduisent AutoEnhance.plan() pour une photo « saine » (ni terne, ni compressée, ni texte).
 */
public class EnhanceBench {
    static float[] params(String level, float noise) {
        float guardK, floor, sharpMul, tm, wb;
        switch (level) {
            case "LIGHT": guardK = 3; floor = 2; sharpMul = 1.0f; tm = 0; wb = 0; break;
            case "STRONG": guardK = 8; floor = 8; sharpMul = 2.6f; tm = 1.6f; wb = 1; break;
            default: guardK = 5; floor = 5; sharpMul = 1.8f; tm = 1.0f; wb = 0.6f;
        }
        float denoise = Math.max(0, Math.min(0.8f, (noise - 0.8f) / 6f));
        float base = noise > 1.6f ? 0.25f : 0.35f;
        return new float[]{noise, 0, denoise, 0, 255, 0.05f + 0.07f * tm, 1.02f + 0.04f * tm, Math.min(1.6f, base * sharpMul),
                guardK, floor, 0.35f * tm, 0.30f * tm, 0.30f * tm, wb};
    }

    public static void main(String[] a) throws Exception {
        System.load(new File(a[0]).getAbsolutePath());
        BufferedImage im = ImageIO.read(new File(a[1]));
        int w = im.getWidth(), h = im.getHeight();
        int[] px = im.getRGB(0, 0, w, h, null, 0, w);
        for (int i = 0; i < px.length; i++) px[i] |= 0xFF000000;
        NativeEngine e = new NativeEngine();
        float[] an = e.analyzeImage(px, w, h);
        System.out.printf("%s %dx%d  bruit=%.2f blocs=%.2f noir=%.0f blanc=%.0f%n", new File(a[1]).getName(), w, h, an[0], an[1], an[2], an[3]);
        for (String lv : new String[]{"LIGHT", "NORMAL", "STRONG"}) {
            long t = System.nanoTime();
            int[] out = e.autoEnhance(px, w, h, params(lv, an[0]));
            float[] d = e.lastDiff();
            System.out.printf("  %-6s écart moyen %.2f/255 | pixels changés (>=3) %.0f %% | max %.0f | %.1f s%n", lv, d[0], d[1] * 100, d[2], (System.nanoTime() - t) / 1e9);
            if (a.length > 2) {
                BufferedImage o = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                o.setRGB(0, 0, w, h, out, 0, w);
                String n = new File(a[1]).getName().replaceFirst("\\.[^.]+$", "");
                ImageIO.write(o, "png", new File(a[2], n + "_" + lv + ".png"));
            }
        }
    }
}
