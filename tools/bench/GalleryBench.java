import com.pixr.app.NativeEngine;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;

/**
 * Banc des photos de galerie : rafale de JPEG (décalages de main, bruit, compression) fusionnée par l'ancien
 * moteur (fuse) et le nouveau (fuseBurst), et amélioration automatique d'une photo seule avec garde-fou.
 * Usage : java GalleryBench <libpixr_engine.so>
 */
public class GalleryBench {
    static final double[][] T = new double[28][5];
    static {
        Random r = new Random(99);
        for (double[] t : T) {
            double p = 2.6 + r.nextDouble() * 12, a = r.nextDouble() * Math.PI;
            t[0] = Math.cos(a) / p; t[1] = Math.sin(a) / p; t[2] = r.nextDouble() * 6.28; t[3] = 0.9 / Math.sqrt(p); t[4] = r.nextDouble();
        }
    }

    /** Scène en coordonnées « haute résolution » : herbe à gauche, damier + aplat + texte à droite. */
    static double[] scene(double x, double y) {
        if (x < 512) {
            double s = 0;
            for (double[] t : T) s += t[3] * Math.sin(6.2832 * (t[0] * x + t[1] * y) + t[2]);
            double v = 0.45 * (1 + 0.16 * s);
            return new double[]{v * 0.75, v, v * 0.45};
        }
        if (y > 520) return new double[]{0.55, 0.52, 0.48};
        if (y > 380) { int bar = (int) ((x - 512) / 5); boolean on = ((bar * 7 + (int) ((y - 380) / 28)) % 3) == 0; double v = on ? 0.08 : 0.85; return new double[]{v, v, v}; }
        double v = ((int) ((x - 512) / 37) + (int) (y / 41)) % 2 == 0 ? 0.18 : 0.72;
        return new double[]{v, v * 0.95, v * 0.9};
    }

    static int px(double[] c) {
        int p = 0xFF000000;
        for (int i = 0; i < 3; i++) p |= (int) Math.max(0, Math.min(255, Math.round(c[i] * 255))) << (16 - 8 * i);
        return p;
    }

    /** Rendu à l'échelle 1/scale de la scène, avec décalage (sx, sy) en pixels de sortie et suréchantillonnage. */
    static int[] render(int W, int H, double scale, double sx, double sy, double noise, Random rn) {
        int[] o = new int[W * H];
        int ss = 3;
        for (int y = 0; y < H; y++)
            for (int x = 0; x < W; x++) {
                double[] a = new double[3];
                for (int j = 0; j < ss; j++)
                    for (int i = 0; i < ss; i++) {
                        double[] c = scene((x + sx + (i + .5) / ss) * scale, (y + sy + (j + .5) / ss) * scale);
                        for (int k = 0; k < 3; k++) a[k] += c[k];
                    }
                for (int k = 0; k < 3; k++) { a[k] /= ss * ss; if (noise > 0) a[k] += rn.nextGaussian() * noise / 255.0; }
                o[y * W + x] = px(a);
            }
        return o;
    }

    static int[] jpeg(int[] p, int W, int H, float q) throws Exception {
        BufferedImage im = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        im.setRGB(0, 0, W, H, p, 0, W);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ImageWriter wr = ImageIO.getImageWritersByFormatName("jpg").next();
        ImageWriteParam wp = wr.getDefaultWriteParam();
        wp.setCompressionMode(ImageWriteParam.MODE_EXPLICIT); wp.setCompressionQuality(q);
        wr.setOutput(ImageIO.createImageOutputStream(bo)); wr.write(null, new IIOImage(im, null, null), wp); wr.dispose();
        BufferedImage r = ImageIO.read(new ByteArrayInputStream(bo.toByteArray()));
        return r.getRGB(0, 0, W, H, null, 0, W);
    }

    static double psnr(int[] a, int[] b, int w, int x0, int x1, int y0, int y1) {
        double se = 0; long n = 0;
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) for (int s = 0; s <= 16; s += 8) {
            double d = ((a[y * w + x] >> s) & 255) - ((b[y * w + x] >> s) & 255); se += d * d; n++;
        }
        return 10 * Math.log10(65025 / Math.max(se / n, 1e-9));
    }

    static int g(int[] a, int w, int x, int y) { return (a[y * w + x] >> 8) & 255; }

    static double sharp(int[] a, int[] b, int w, int x0, int x1, int y0, int y1) {
        double ea = 0, eb = 0;
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
            double la = 4 * g(a, w, x, y) - g(a, w, x - 1, y) - g(a, w, x + 1, y) - g(a, w, x, y - 1) - g(a, w, x, y + 1);
            double lb = 4 * g(b, w, x, y) - g(b, w, x - 1, y) - g(b, w, x + 1, y) - g(b, w, x, y - 1) - g(b, w, x, y + 1);
            ea += la * la; eb += lb * lb;
        }
        return ea / eb;
    }

    static void report(String name, int[] o, int[] t, int w, int f) {
        System.out.printf("  %-34s herbe %5.2f dB (netteté %4.2f) | damier %5.2f | texte %5.2f | aplat %5.2f%n", name,
            psnr(o, t, w, 16 * f, 240 * f, 16 * f, 360 * f), sharp(o, t, w, 16 * f, 240 * f, 16 * f, 360 * f),
            psnr(o, t, w, 270 * f, 500 * f, 16 * f, 180 * f), psnr(o, t, w, 270 * f, 500 * f, 195 * f, 255 * f),
            psnr(o, t, w, 270 * f, 500 * f, 268 * f, 365 * f));
    }

    public static void main(String[] a) throws Exception {
        System.load(a[0]);
        NativeEngine e = new NativeEngine();
        final int W = 512, H = 384;   // photos de la rafale (échelle 1/2 de la scène)
        double noise = a.length > 1 ? Double.parseDouble(a[1]) : 4.0;
        float q = a.length > 2 ? Float.parseFloat(a[2]) : 0.85f;
        System.out.printf("Rafale de JPEG : bruit %.1f niveaux, qualité JPEG %.0f %%%n", noise, q * 100);
        Random sh = new Random(3), rn = new Random(4);
        int n = 8;
        int[][] fr = new int[n][];
        for (int k = 0; k < n; k++) {
            double sx = k == 0 ? 0 : sh.nextGaussian() * 0.8, sy = k == 0 ? 0 : sh.nextGaussian() * 0.8;
            fr[k] = jpeg(render(W, H, 2.0, sx, sy, noise, rn), W, H, q);
        }
        int[] t1 = render(W, H, 2.0, 0, 0, 0, null);
        int[] t2 = render(W * 2, H * 2, 1.0, 0, 0, 0, null);
        System.out.println("== Sortie x2 (vérité = scène à double résolution) ==");
        report("1 photo, agrandissement simple", e.upscale(fr[0], W, H, 2, 0, 0, 256), t2, W * 2, 2);
        report("ancienne fusion (8 photos)", e.fuse(fr, W, H, 70), t2, W * 2, 2);
        report("nouvelle fusion (8 photos)", e.fuseBurst(fr, W, H, 2, new float[]{0, 0.5f, -1}), t2, W * 2, 2);
        System.out.println("== Sortie x1 ==");
        report("1 photo (telle quelle)", fr[0], t1, W, 1);
        report("nouvelle fusion (8 photos)", e.fuseBurst(fr, W, H, 1, new float[]{0, 0.3f, -1}), t1, W, 1);
        int[][] four = new int[4][]; System.arraycopy(fr, 0, four, 0, 4);
        report("nouvelle fusion (4 photos)", e.fuseBurst(four, W, H, 1, new float[]{0, 0.3f, -1}), t1, W, 1);

        System.out.println("== Photo seule très compressée et bruitée (type WhatsApp) : amélioration automatique ==");
        int[] bad = jpeg(render(W, H, 2.0, 0, 0, 9.0, new Random(9)), W, H, 0.35f);
        float[] an = e.analyzeImage(bad, W, H);
        float[] anClean = e.analyzeImage(t1, W, H);
        System.out.printf("  analyse photo abîmée : bruit %.2f, blocs %.2f | photo propre : bruit %.2f, blocs %.2f%n", an[0], an[1], anClean[0], anClean[1]);
        float sigma = an[0], deb = Math.min(1f, Math.max(0f, (an[1] - 1.05f) * 4f)), den = Math.min(0.9f, Math.max(0f, (sigma - 1f) / 8f));
        int[] auto = e.autoEnhance(bad, W, H, new float[]{sigma, deb, den, 0, 255, 0, 1, 0.5f, 3f});
        report("photo abîmée", bad, t1, W, 1);
        report("amélioration auto (garde-fou 3σ)", auto, t1, W, 1);
        int maxDev = 0;
        for (int i = 0; i < W * H; i++) for (int s = 0; s <= 16; s += 8) maxDev = Math.max(maxDev, Math.abs(((auto[i] >> s) & 255) - ((bad[i] >> s) & 255)));
        System.out.printf("  garde-fou : écart maximal par rapport à la photo d'origine = %d niveaux (borne théorique %.0f)%n", maxDev,
            1.5 * (Math.max(3f * sigma, 2f) + 6f * deb) + 1);
    }
}
