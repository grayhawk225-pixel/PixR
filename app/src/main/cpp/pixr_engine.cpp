// PixR engine : upscaling analytique (bicubique Catmull-Rom) + netteté, par tuiles.
// Aucune IA générative : uniquement des opérations mathématiques déterministes.
#include <jni.h>
#include <vector>
#include <cmath>
#include <algorithm>
#include <cstdint>
#include <cstddef>
#include <cstdlib>
#include <cstdio>
#include <chrono>
#include <thread>
#include <atomic>

#ifdef PIXR_BENCH
// Réglages de test (banc sur PC uniquement) : variables d'environnement lues seulement si compilé avec -DPIXR_BENCH.
static const char* benchEnv(const char* name) { return std::getenv(name); }
#else
static const char* benchEnv(const char*) { return nullptr; }
#endif

// Progression du traitement natif en cours (un seul à la fois côté application), lue par progress().
static std::atomic<int> gAlignDone{0}, gAlignTotal{0}, gTileDone{0}, gTileTotal{0};

// Écart entre la photo d'origine et le résultat de la dernière amélioration (voir lastDiff()).
#include <mutex>
static std::mutex gDiffMutex;
static double gDiffSum = 0.0, gDiffChanged = 0.0, gDiffCount = 0.0;
static float gDiffMax = 0.0f;

namespace {

constexpr int kMargin = 2;

inline float catmullRom(float x) {
    x = std::fabs(x);
    if (x < 1.0f) return 1.5f * x * x * x - 2.5f * x * x + 1.0f;
    if (x < 2.0f) return -0.5f * x * x * x + 2.5f * x * x - 4.0f * x + 2.0f;
    return 0.0f;
}

inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

struct Params {
    const int32_t* src;
    int sw, sh, factor, mode;
    float grain;  // 0..1 : part du détail/grain d'origine conservée
};

// Remplit buf (3 floats par pixel) pour la région [rx0,rx1) x [ry0,ry1) de l'image de sortie.
void upscaleRegion(const Params& p, int rx0, int ry0, int rw, int rh, std::vector<float>& buf) {
    const float inv = 1.0f / static_cast<float>(p.factor);
    std::vector<int> xi(rw * 4);
    std::vector<float> xw(rw * 4);
    for (int x = 0; x < rw; ++x) {
        float sx = (rx0 + x + 0.5f) * inv - 0.5f;
        int ix = static_cast<int>(std::floor(sx));
        float fx = sx - ix;
        for (int k = 0; k < 4; ++k) {
            xi[x * 4 + k] = std::min(std::max(ix - 1 + k, 0), p.sw - 1);
            xw[x * 4 + k] = catmullRom(fx - (k - 1));
        }
    }
    for (int y = 0; y < rh; ++y) {
        float sy = (ry0 + y + 0.5f) * inv - 0.5f;
        int iy = static_cast<int>(std::floor(sy));
        float fy = sy - iy;
        int yi[4];
        float yw[4];
        for (int k = 0; k < 4; ++k) {
            yi[k] = std::min(std::max(iy - 1 + k, 0), p.sh - 1);
            yw[k] = catmullRom(fy - (k - 1));
        }
        for (int x = 0; x < rw; ++x) {
            float r = 0, g = 0, b = 0;
            for (int j = 0; j < 4; ++j) {
                const int32_t* row = p.src + static_cast<size_t>(yi[j]) * p.sw;
                for (int i = 0; i < 4; ++i) {
                    float w = yw[j] * xw[x * 4 + i];
                    uint32_t c = static_cast<uint32_t>(row[xi[x * 4 + i]]);
                    r += w * static_cast<float>((c >> 16) & 0xFF);
                    g += w * static_cast<float>((c >> 8) & 0xFF);
                    b += w * static_cast<float>(c & 0xFF);
                }
            }
            float* o = &buf[(static_cast<size_t>(y) * rw + x) * 3];
            o[0] = r; o[1] = g; o[2] = b;
        }
    }
}

// Flou 3x3 (bords répliqués) de buf vers lp.
void blur3x3(const std::vector<float>& buf, int w, int h, std::vector<float>& lp) {
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            float acc[3] = {0, 0, 0};
            for (int dy = -1; dy <= 1; ++dy) {
                int yy = std::min(std::max(y + dy, 0), h - 1);
                for (int dx = -1; dx <= 1; ++dx) {
                    int xx = std::min(std::max(x + dx, 0), w - 1);
                    const float* s = &buf[(static_cast<size_t>(yy) * w + xx) * 3];
                    acc[0] += s[0]; acc[1] += s[1]; acc[2] += s[2];
                }
            }
            float* o = &lp[(static_cast<size_t>(y) * w + x) * 3];
            o[0] = acc[0] / 9.0f; o[1] = acc[1] / 9.0f; o[2] = acc[2] / 9.0f;
        }
    }
}

// mode : 0 = Standard fidèle, 1 = Photo compressée (anti-blocs JPEG), 2 = Texte & documents
void enhance(const Params& p, std::vector<float>& buf, const std::vector<float>& lp) {
    float amount = 0.6f;
    float smooth = 0.0f;
    if (p.mode == 1) { amount = 0.5f; smooth = 0.0f; }  // déblocage bilatéral fait en amont
    if (p.mode == 2) { amount = 1.2f; }
    const size_t n = buf.size();
    for (size_t i = 0; i < n; ++i) {
        float base = buf[i] * (1.0f - smooth) + lp[i] * smooth;
        float sharp = base + amount * (base - lp[i]);
        float v = lp[i] + p.grain * (sharp - lp[i]);
        if (p.mode == 2) {
            float t = clampf(v / 255.0f, 0.0f, 1.0f);
            t = clampf((t - 0.5f) * 1.15f + 0.5f, 0.0f, 1.0f);
            v = t * 255.0f;
        }
        buf[i] = clampf(v, 0.0f, 255.0f);
    }
}


// Filtre bilatéral rapide 5x5 (spatial gaussien + noyau de gamme LUT) : supprime les artefacts
// de blocs JPEG sans flouter les contours réels. Appliqué sur la source avant l'agrandissement.
std::vector<int32_t> bilateralDeblock(const int32_t* src, int w, int h) {
    constexpr int R = 2;
    constexpr float sigS = 1.5f, sigR = 20.0f;
    float sw[2 * R + 1][2 * R + 1];
    for (int dy = -R; dy <= R; ++dy)
        for (int dx = -R; dx <= R; ++dx)
            sw[dy + R][dx + R] = std::exp(-(dx * dx + dy * dy) / (2.0f * sigS * sigS));
    float lut[256];
    for (int d = 0; d < 256; ++d) lut[d] = std::exp(-(static_cast<float>(d) * d) / (2.0f * sigR * sigR));

    std::vector<int32_t> out(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            uint32_t c = static_cast<uint32_t>(src[static_cast<size_t>(y) * w + x]);
            int cr = (c >> 16) & 0xFF, cg = (c >> 8) & 0xFF, cb = c & 0xFF;
            float ar = 0, ag = 0, ab = 0, ws = 0;
            for (int dy = -R; dy <= R; ++dy) {
                int yy = std::min(std::max(y + dy, 0), h - 1);
                const int32_t* row = src + static_cast<size_t>(yy) * w;
                for (int dx = -R; dx <= R; ++dx) {
                    int xx = std::min(std::max(x + dx, 0), w - 1);
                    uint32_t c2 = static_cast<uint32_t>(row[xx]);
                    int r = (c2 >> 16) & 0xFF, g = (c2 >> 8) & 0xFF, b = c2 & 0xFF;
                    int dist = (std::abs(r - cr) + std::abs(g - cg) + std::abs(b - cb)) / 3;
                    float wgt = sw[dy + R][dx + R] * lut[dist];
                    ar += wgt * r; ag += wgt * g; ab += wgt * b; ws += wgt;
                }
            }
            float inv = 1.0f / ws;
            uint32_t r = static_cast<uint32_t>(clampf(ar * inv, 0.0f, 255.0f) + 0.5f);
            uint32_t g = static_cast<uint32_t>(clampf(ag * inv, 0.0f, 255.0f) + 0.5f);
            uint32_t b = static_cast<uint32_t>(clampf(ab * inv, 0.0f, 255.0f) + 0.5f);
            out[static_cast<size_t>(y) * w + x] = static_cast<int32_t>(0xFF000000u | (r << 16) | (g << 8) | b);
        }
    }
    return out;
}

// ---------------------------------------------------------------------------------------------
// Fusion multi-photos : alignement par block matching (grossier 1/4 puis raffinement plein format
// avec sous-pixel parabolique), rejet des zones en mouvement, fusion pondérée sur grille x2.
// ---------------------------------------------------------------------------------------------

struct Motion {
    float dx = 0.0f, dy = 0.0f;
    bool ok = false;
    float q = 1.0f;  // confiance 0..1 de l'alignement du bloc (poids de la trame dans la fusion)
};

void refineMotionGlobal(const std::vector<float>& LR, const std::vector<float>& LF, int w, int h,
                        std::vector<Motion>& motion, int gbw, int gbh);

constexpr int kFineBlock = 16;
constexpr int kCoarseBlock = 8;
constexpr int kCoarseRange = 6;
constexpr int kFineRange = 3;
constexpr float kBlockSadMax = 20.0f;   // écart moyen max (niveaux de gris) pour accepter un bloc

void downsample4(const std::vector<float>& L, int w, int h, std::vector<float>& D, int& dw, int& dh) {
    dw = std::max(1, w / 4);
    dh = std::max(1, h / 4);
    D.assign(static_cast<size_t>(dw) * dh, 0.0f);
    for (int y = 0; y < dh; ++y)
        for (int x = 0; x < dw; ++x) {
            float acc = 0.0f;
            for (int j = 0; j < 4; ++j) {
                int yy = std::min(y * 4 + j, h - 1);
                for (int i = 0; i < 4; ++i) acc += L[static_cast<size_t>(yy) * w + std::min(x * 4 + i, w - 1)];
            }
            D[static_cast<size_t>(y) * dw + x] = acc / 16.0f;
        }
}

// Écart absolu moyen entre le bloc de A et le bloc de B décalé de (dx,dy) (bords répliqués).
float blockSad(const float* A, const float* B, int w, int h, int bx, int by, int bs, int dx, int dy, int stride) {
    float sum = 0.0f;
    int count = 0;
    int ye = std::min(by + bs, h), xe = std::min(bx + bs, w);
    for (int y = by; y < ye; y += stride) {
        int yb = std::min(std::max(y + dy, 0), h - 1);
        for (int x = bx; x < xe; x += stride) {
            int xb = std::min(std::max(x + dx, 0), w - 1);
            sum += std::fabs(A[static_cast<size_t>(y) * w + x] - B[static_cast<size_t>(yb) * w + xb]);
            ++count;
        }
    }
    return count > 0 ? sum / static_cast<float>(count) : 1e9f;
}

inline float parabolicOffset(float a, float b, float c) {
    float denom = a - 2.0f * b + c;
    if (denom < 1e-6f) return 0.0f;
    return clampf(0.5f * (a - c) / denom, -0.5f, 0.5f);
}

// Mouvement de chaque bloc 16x16 : la frame F à (x+dx, y+dy) correspond à la référence en (x, y).
void computeMotion(const std::vector<float>& LR, const std::vector<float>& LF, int w, int h,
                   std::vector<Motion>& motion, int& gbw, int& gbh) {
    std::vector<float> DR, DF;
    int dw, dh;
    downsample4(LR, w, h, DR, dw, dh);
    int dw2, dh2;
    downsample4(LF, w, h, DF, dw2, dh2);

    int cbw = (dw + kCoarseBlock - 1) / kCoarseBlock;
    int cbh = (dh + kCoarseBlock - 1) / kCoarseBlock;
    std::vector<int> cx(static_cast<size_t>(cbw) * cbh, 0), cy(static_cast<size_t>(cbw) * cbh, 0);
    for (int by = 0; by < cbh; ++by)
        for (int bx = 0; bx < cbw; ++bx) {
            float best = 1e30f;
            int bdx = 0, bdy = 0;
            for (int dy = -kCoarseRange; dy <= kCoarseRange; ++dy)
                for (int dx = -kCoarseRange; dx <= kCoarseRange; ++dx) {
                    float s = blockSad(DR.data(), DF.data(), dw, dh, bx * kCoarseBlock, by * kCoarseBlock,
                                       kCoarseBlock, dx, dy, 1);
                    // léger biais vers le mouvement nul pour éviter les faux appariements sur zones plates
                    s += 0.02f * static_cast<float>(std::abs(dx) + std::abs(dy));
                    if (s < best) { best = s; bdx = dx; bdy = dy; }
                }
            cx[static_cast<size_t>(by) * cbw + bx] = bdx;
            cy[static_cast<size_t>(by) * cbw + bx] = bdy;
        }

    gbw = (w + kFineBlock - 1) / kFineBlock;
    gbh = (h + kFineBlock - 1) / kFineBlock;
    motion.assign(static_cast<size_t>(gbw) * gbh, Motion());
    constexpr int N = 2 * kFineRange + 1;
    for (int by = 0; by < gbh; ++by)
        for (int bx = 0; bx < gbw; ++bx) {
            int sxc = std::min(((bx * kFineBlock + kFineBlock / 2) / 4) / kCoarseBlock, cbw - 1);
            int syc = std::min(((by * kFineBlock + kFineBlock / 2) / 4) / kCoarseBlock, cbh - 1);
            int gx = cx[static_cast<size_t>(syc) * cbw + sxc] * 4;
            int gy = cy[static_cast<size_t>(syc) * cbw + sxc] * 4;
            float grid[N][N];
            float best = 1e30f;
            int bi = 0, bj = 0;
            for (int j = 0; j < N; ++j)
                for (int i = 0; i < N; ++i) {
                    float s = blockSad(LR.data(), LF.data(), w, h, bx * kFineBlock, by * kFineBlock, kFineBlock,
                                       gx + i - kFineRange, gy + j - kFineRange, 2);
                    grid[j][i] = s;
                    if (s < best) { best = s; bi = i; bj = j; }
                }
            float ox = 0.0f, oy = 0.0f;
            if (bi > 0 && bi < N - 1) ox = parabolicOffset(grid[bj][bi - 1], grid[bj][bi], grid[bj][bi + 1]);
            if (bj > 0 && bj < N - 1) oy = parabolicOffset(grid[bj - 1][bi], grid[bj][bi], grid[bj + 1][bi]);
            Motion& m = motion[static_cast<size_t>(by) * gbw + bx];
            m.dx = static_cast<float>(gx + bi - kFineRange) + ox;
            m.dy = static_cast<float>(gy + bj - kFineRange) + oy;
            m.ok = best < kBlockSadMax;
        }
    refineMotionGlobal(LR, LF, w, h, motion, gbw, gbh);
    if (benchEnv("PIXR_DEBUG")) { const Motion& m = motion[static_cast<size_t>(std::min(3, gbh - 1)) * gbw + std::min(8, gbw - 1)]; std::fprintf(stderr, "  bloc contour(8,3): dx=%.3f dy=%.3f ok=%d\n", m.dx, m.dy, m.ok); }
}


// ---------------------------------------------------------------------------------------------
// Recalage global sous-pixel (Lucas-Kanade) : le tremblement de la main est surtout un mouvement GLOBAL
// (translation + légère rotation). L'estimer sur tous les pixels texturés, plutôt que bloc par bloc, donne une
// précision de l'ordre du centième de pixel, insensible au bruit, et sans le piège des zones plates (où la
// recherche par blocs ne peut rien dire) ni de l'ambiguïté le long d'un contour droit.
// Les blocs dont le contenu ne colle pas au modèle global (objet en mouvement) gardent leur propre mouvement
// s'il est plausible, sinon sont rejetés (aucun fantôme).
// ---------------------------------------------------------------------------------------------
void blur121(const std::vector<float>& src, int w, int h, std::vector<float>& dst) {
    std::vector<float> tmp(src.size());
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            const int xm = std::max(x - 1, 0), xp = std::min(x + 1, w - 1);
            tmp[static_cast<size_t>(y) * w + x] = 0.25f * src[static_cast<size_t>(y) * w + xm] +
                                                  0.5f * src[static_cast<size_t>(y) * w + x] +
                                                  0.25f * src[static_cast<size_t>(y) * w + xp];
        }
    dst.resize(src.size());
    for (int y = 0; y < h; ++y) {
        const int ym = std::max(y - 1, 0), yp = std::min(y + 1, h - 1);
        for (int x = 0; x < w; ++x)
            dst[static_cast<size_t>(y) * w + x] = 0.25f * tmp[static_cast<size_t>(ym) * w + x] +
                                                  0.5f * tmp[static_cast<size_t>(y) * w + x] +
                                                  0.25f * tmp[static_cast<size_t>(yp) * w + x];
    }
}

inline float bilin(const float* L, int w, int h, float x, float y) {
    x = clampf(x, 0.0f, static_cast<float>(w) - 1.001f);
    y = clampf(y, 0.0f, static_cast<float>(h) - 1.001f);
    const int x0 = static_cast<int>(x), y0 = static_cast<int>(y);
    const float tx = x - x0, ty = y - y0;
    const float* p = L + static_cast<size_t>(y0) * w + x0;
    return (p[0] * (1 - tx) + p[1] * tx) * (1 - ty) + (p[w] * (1 - tx) + p[w + 1] * tx) * ty;
}

// Résout M x = r (n <= 6) par élimination de Gauss avec pivot partiel. Retourne false si singulier.
bool solveSmall(double M[6][7], int n) {
    for (int c = 0; c < n; ++c) {
        int piv = c;
        for (int r = c + 1; r < n; ++r) if (std::fabs(M[r][c]) > std::fabs(M[piv][c])) piv = r;
        if (std::fabs(M[piv][c]) < 1e-9) return false;
        if (piv != c) for (int j = 0; j <= n; ++j) std::swap(M[c][j], M[piv][j]);
        for (int r = 0; r < n; ++r) {
            if (r == c) continue;
            const double f = M[r][c] / M[c][c];
            for (int j = c; j <= n; ++j) M[r][j] -= f * M[c][j];
        }
    }
    for (int c = 0; c < n; ++c) M[c][n] /= M[c][c];
    return true;
}

float blockSadFrac(const float* A, const float* B, int w, int h, int x0, int y0, int bs, float dx, float dy) {
    float acc = 0.0f;
    int cnt = 0;
    for (int y = y0; y < std::min(y0 + bs, h); y += 2)
        for (int x = x0; x < std::min(x0 + bs, w); x += 2) {
            acc += std::fabs(bilin(B, w, h, x + dx, y + dy) - A[static_cast<size_t>(y) * w + x]);
            ++cnt;
        }
    return cnt > 0 ? acc / cnt : 1e9f;
}

void refineMotionGlobal(const std::vector<float>& LR, const std::vector<float>& LF, int w, int h,
                        std::vector<Motion>& motion, int gbw, int gbh) {
    if (benchEnv("PIXR_NO_REG")) return;  // banc de test uniquement
    if (w < 32 || h < 32) return;
    std::vector<float> A, B;
    blur121(LR, w, h, A);
    blur121(LF, w, h, B);

    // Initialisation : translation médiane des blocs fiables ET texturés (les blocs plats donnent n'importe quoi).
    std::vector<float> ix, iy;
    for (int by = 0; by < gbh; ++by)
        for (int bx = 0; bx < gbw; ++bx) {
            const Motion& m = motion[static_cast<size_t>(by) * gbw + bx];
            if (!m.ok) continue;
            float g = 0.0f;
            int cnt = 0;
            for (int y = std::max(by * kFineBlock, 1); y < std::min((by + 1) * kFineBlock, h - 1); y += 2)
                for (int x = std::max(bx * kFineBlock, 1); x < std::min((bx + 1) * kFineBlock, w - 1); x += 2) {
                    const size_t i = static_cast<size_t>(y) * w + x;
                    g += std::fabs(A[i + 1] - A[i - 1]) + std::fabs(A[i + w] - A[i - w]);
                    ++cnt;
                }
            if (cnt > 0 && g / cnt > 3.0f) { ix.push_back(m.dx); iy.push_back(m.dy); }
        }
    double p[6] = {0, 0, 0, 0, 0, 0};
    if (ix.size() >= 4) {
        std::nth_element(ix.begin(), ix.begin() + ix.size() / 2, ix.end());
        std::nth_element(iy.begin(), iy.begin() + iy.size() / 2, iy.end());
        p[0] = ix[ix.size() / 2];
        p[3] = iy[iy.size() / 2];
    }
    const double init0 = p[0], init3 = p[3];

    bool good = false;
    std::vector<float> es;
    const int margin = 4;
    for (int iter = 0; iter < 8; ++iter) {
        es.clear();
        for (int y = margin; y < h - margin; y += 2)
            for (int x = margin; x < w - margin; x += 2) {
                const double u = static_cast<double>(x) / w - 0.5, v = static_cast<double>(y) / h - 0.5;
                const float sx = static_cast<float>(x + p[0] + p[1] * u + p[2] * v);
                const float sy = static_cast<float>(y + p[3] + p[4] * u + p[5] * v);
                if (sx < 1.0f || sy < 1.0f || sx > w - 2.0f || sy > h - 2.0f) { es.push_back(0.0f); continue; }
                es.push_back(bilin(B.data(), w, h, sx, sy) - A[static_cast<size_t>(y) * w + x]);
            }
        std::vector<float> ae(es.size());
        for (size_t i = 0; i < es.size(); ++i) ae[i] = std::fabs(es[i]);
        std::nth_element(ae.begin(), ae.begin() + ae.size() / 2, ae.end());
        const float cut = 4.685f * std::max(1.4826f * ae[ae.size() / 2], 1.0f);

        double M[6][7] = {};
        double wsum = 0.0;
        size_t k = 0;
        for (int y = margin; y < h - margin; y += 2)
            for (int x = margin; x < w - margin; x += 2, ++k) {
                const float e = es[k];
                const float r = std::fabs(e) / cut;
                if (r >= 1.0f) continue;
                const double wt = (1.0 - r * r) * (1.0 - r * r);
                const size_t i = static_cast<size_t>(y) * w + x;
                const double u = static_cast<double>(x) / w - 0.5, v = static_cast<double>(y) / h - 0.5;
                // Gradient moyen (référence + trame déplacée) : « ESM », sans biais dû à l'échantillonnage différent
                // des deux images, ce qui compte pour les contours francs sous-échantillonnés.
                const float sx2 = static_cast<float>(x + p[0] + p[1] * u + p[2] * v);
                const float sy2 = static_cast<float>(y + p[3] + p[4] * u + p[5] * v);
                const double bgx = 0.5 * (bilin(B.data(), w, h, sx2 + 1.0f, sy2) - bilin(B.data(), w, h, sx2 - 1.0f, sy2));
                const double bgy = 0.5 * (bilin(B.data(), w, h, sx2, sy2 + 1.0f) - bilin(B.data(), w, h, sx2, sy2 - 1.0f));
                const double gx = 0.5 * (0.5 * (A[i + 1] - A[i - 1]) + bgx), gy = 0.5 * (0.5 * (A[i + w] - A[i - w]) + bgy);
                if (gx == 0.0 && gy == 0.0) continue;
                const double J[6] = {gx, gx * u, gx * v, gy, gy * u, gy * v};
                for (int a = 0; a < 6; ++a) {
                    for (int b = 0; b < 6; ++b) M[a][b] += wt * J[a] * J[b];
                    M[a][6] -= wt * J[a] * e;
                }
                wsum += wt;
            }
        for (int a = 0; a < 6; ++a) M[a][a] += 1e-3 * (1.0 + M[a][a] * 1e-3);  // régularisation légère
        if (wsum < 200.0 || !solveSmall(M, 6)) break;
        double step = 0.0;
        for (int a = 0; a < 6; ++a) {
            p[a] += M[a][6];
            step = std::max(step, std::fabs(M[a][6]));
        }
        if (std::fabs(p[0] - init0) > 4.0 || std::fabs(p[3] - init3) > 4.0) break;   // a divergé
        good = true;
        if (step < 2e-3) break;
    }
    if (!good) {
        // Rien d'exploitable (scène plate ou recalage impossible) : on garde l'estimation par blocs, en excluant
        // seulement les blocs plats dont la valeur est arbitraire.
        return;
    }
    if (benchEnv("PIXR_DEBUG")) std::fprintf(stderr, "LK: tx=%.3f ty=%.3f (luma px) init=(%.2f,%.2f)\n", p[0], p[3], init0, init3);

    // Bloc par bloc : modèle global si le contenu colle, sinon mouvement propre s'il est meilleur, sinon rejet.
    std::vector<float> sadG(motion.size());
    std::vector<float> dxG(motion.size()), dyG(motion.size());
    for (int by = 0; by < gbh; ++by)
        for (int bx = 0; bx < gbw; ++bx) {
            const size_t i = static_cast<size_t>(by) * gbw + bx;
            const double u = (bx * kFineBlock + kFineBlock * 0.5) / w - 0.5, v = (by * kFineBlock + kFineBlock * 0.5) / h - 0.5;
            dxG[i] = static_cast<float>(p[0] + p[1] * u + p[2] * v);
            dyG[i] = static_cast<float>(p[3] + p[4] * u + p[5] * v);
            sadG[i] = blockSadFrac(A.data(), B.data(), w, h, bx * kFineBlock, by * kFineBlock, kFineBlock, dxG[i], dyG[i]);
        }
    std::vector<float> sorted(sadG);
    std::nth_element(sorted.begin(), sorted.begin() + sorted.size() / 2, sorted.end());
    const float thr = std::max(4.0f, 2.2f * sorted[sorted.size() / 2] + 2.0f);
    for (int by = 0; by < gbh; ++by)
        for (int bx = 0; bx < gbw; ++bx) {
            const size_t i = static_cast<size_t>(by) * gbw + bx;
            Motion& m = motion[i];
            if (sadG[i] < thr) {
                // Raffinement local (Lucas-Kanade par bloc) ancré sur le modèle global : une direction bien contrainte
                // par le contenu (contour franc) est affinée, une direction ambiguë (zone plate, contour droit
                // dans l'autre sens) reste sur le modèle global.
                float dx = dxG[i], dy = dyG[i];
                const int x0 = bx * kFineBlock, y0 = by * kFineBlock;
                const int x1 = std::min(x0 + kFineBlock, w - 1), y1 = std::min(y0 + kFineBlock, h - 1);
                constexpr double kPrior = 1500.0;
                for (int it = 0; it < 3; ++it) {
                    double hxx = 0, hxy = 0, hyy = 0, gx_ = 0, gy_ = 0;
                    for (int y = std::max(y0, 1); y < y1; ++y)
                        for (int x = std::max(x0, 1); x < x1; ++x) {
                            const size_t j = static_cast<size_t>(y) * w + x;
                            const double ix_ = 0.5 * (A[j + 1] - A[j - 1]), iy_ = 0.5 * (A[j + w] - A[j - w]);
                            const double e = bilin(B.data(), w, h, x + dx, y + dy) - A[j];
                            hxx += ix_ * ix_; hxy += ix_ * iy_; hyy += iy_ * iy_;
                            gx_ += ix_ * e; gy_ += iy_ * e;
                        }
                    const double rx = -gx_ - kPrior * (dx - dxG[i]), ry = -gy_ - kPrior * (dy - dyG[i]);
                    const double a = hxx + kPrior, b2 = hxy, c = hyy + kPrior;
                    const double det = a * c - b2 * b2;
                    if (det < 1e-9) break;
                    dx += static_cast<float>((c * rx - b2 * ry) / det);
                    dy += static_cast<float>((a * ry - b2 * rx) / det);
                    dx = clampf(dx, dxG[i] - 1.0f, dxG[i] + 1.0f);
                    dy = clampf(dy, dyG[i] - 1.0f, dyG[i] + 1.0f);
                }
                const float sref = blockSadFrac(A.data(), B.data(), w, h, x0, y0, kFineBlock, dx, dy);
                float used = sadG[i];
                if (sref <= sadG[i]) { m.dx = dx; m.dy = dy; used = sref; }
                else { m.dx = dxG[i]; m.dy = dyG[i]; }
                m.ok = true;
                m.q = clampf(1.15f - 0.75f * used / thr, 0.25f, 1.0f);
                continue;
            }
            // Contenu qui ne colle pas au mouvement global : objet en mouvement ou bloc trompeur.
            bool own = false;
            if (m.ok) {
                const float s2 = blockSadFrac(A.data(), B.data(), w, h, bx * kFineBlock, by * kFineBlock, kFineBlock, m.dx, m.dy);
                own = s2 < 0.7f * sadG[i] && s2 < thr;
            }
            m.ok = own;
        }
}

}  // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_com_pixr_app_NativeEngine_upscale(JNIEnv* env, jobject /*thiz*/, jintArray srcArr, jint w, jint h,
                                       jint factor, jint mode, jint grainPercent, jint tileSize) {
    if (w <= 0 || h <= 0 || factor < 1 || factor > 8 || tileSize < 16) return nullptr;
    const int64_t ow = static_cast<int64_t>(w) * factor;
    const int64_t oh = static_cast<int64_t>(h) * factor;
    if (ow * oh > 0x7FFFFFFFLL / 2) return nullptr;
    if (env->GetArrayLength(srcArr) < w * h) return nullptr;

    jint* src = env->GetIntArrayElements(srcArr, nullptr);
    if (!src) return nullptr;
    jintArray outArr = env->NewIntArray(static_cast<jsize>(ow * oh));
    if (!outArr) {
        env->ReleaseIntArrayElements(srcArr, src, JNI_ABORT);
        return nullptr;
    }
    jint* out = env->GetIntArrayElements(outArr, nullptr);
    if (!out) {
        env->ReleaseIntArrayElements(srcArr, src, JNI_ABORT);
        return nullptr;
    }

    std::vector<int32_t> deblocked;
    const int32_t* srcPtr = src;
    if (mode == 1) {
        deblocked = bilateralDeblock(src, w, h);
        srcPtr = deblocked.data();
    }
    Params p{srcPtr, w, h, factor, mode, clampf(grainPercent / 100.0f, 0.0f, 1.0f)};
    std::vector<float> buf, lp;
    for (int64_t ty = 0; ty < oh; ty += tileSize) {
        for (int64_t tx = 0; tx < ow; tx += tileSize) {
            int tw = static_cast<int>(std::min<int64_t>(tileSize, ow - tx));
            int th = static_cast<int>(std::min<int64_t>(tileSize, oh - ty));
            int rx0 = static_cast<int>(std::max<int64_t>(0, tx - kMargin));
            int ry0 = static_cast<int>(std::max<int64_t>(0, ty - kMargin));
            int rx1 = static_cast<int>(std::min<int64_t>(ow, tx + tw + kMargin));
            int ry1 = static_cast<int>(std::min<int64_t>(oh, ty + th + kMargin));
            int rw = rx1 - rx0, rh = ry1 - ry0;
            buf.assign(static_cast<size_t>(rw) * rh * 3, 0.0f);
            lp.assign(buf.size(), 0.0f);
            upscaleRegion(p, rx0, ry0, rw, rh, buf);
            blur3x3(buf, rw, rh, lp);
            enhance(p, buf, lp);
            for (int y = 0; y < th; ++y) {
                int by = static_cast<int>(ty) + y - ry0;
                for (int x = 0; x < tw; ++x) {
                    int bx = static_cast<int>(tx) + x - rx0;
                    const float* s = &buf[(static_cast<size_t>(by) * rw + bx) * 3];
                    uint32_t r = static_cast<uint32_t>(s[0] + 0.5f);
                    uint32_t g = static_cast<uint32_t>(s[1] + 0.5f);
                    uint32_t b = static_cast<uint32_t>(s[2] + 0.5f);
                    out[(ty + y) * ow + (tx + x)] = static_cast<jint>(0xFF000000u | (r << 16) | (g << 8) | b);
                }
            }
        }
    }
    env->ReleaseIntArrayElements(outArr, out, 0);
    env->ReleaseIntArrayElements(srcArr, src, JNI_ABORT);
    return outArr;
}




namespace {

// Débruitage déterministe préservant les contours (filtre bilatéral 5x5 sur luminance + chrominance).
// Il ne fait que moyenner des pixels réels voisins de valeur proche : aucun détail n'est créé.
// rgb : 3 flottants 0..255 par pixel (modifié en place) ; strength 0..1 ; tmp : tampon de travail.
void bilateralDenoiseRgb(std::vector<float>& rgb, int w, int h, float strength, std::vector<float>& tmp) {
    const size_t n = static_cast<size_t>(w) * h;
    tmp.resize(n * 3);
    for (size_t i = 0; i < n; ++i) {
        const float r = rgb[i * 3], g = rgb[i * 3 + 1], b = rgb[i * 3 + 2];
        const float y = 0.299f * r + 0.587f * g + 0.114f * b;
        tmp[i * 3] = y;
        tmp[i * 3 + 1] = (b - y) * 0.564f;
        tmp[i * 3 + 2] = (r - y) * 0.713f;
    }
    const float sy = 3.0f + 12.0f * strength;  // tolérance luminance : les contours plus forts sont préservés
    const float sc = 6.0f + 24.0f * strength;  // tolérance chrominance : le bruit couleur se lisse plus largement
    const float invY = 1.0f / (2.0f * sy * sy);
    const float invC = 1.0f / (2.0f * sc * sc);
    static const float kSp[3] = {1.0f, 0.6065f, 0.1353f};  // gaussienne spatiale pour des écarts de 0, 1 et 2 px
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t c = static_cast<size_t>(y) * w + x;
            const float cy = tmp[c * 3], cb = tmp[c * 3 + 1], cr = tmp[c * 3 + 2];
            float sumY = 0.0f, sumB = 0.0f, sumR = 0.0f, wY = 0.0f, wC = 0.0f;
            for (int dy = -2; dy <= 2; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= h) continue;
                for (int dx = -2; dx <= 2; ++dx) {
                    const int xx = x + dx;
                    if (xx < 0 || xx >= w) continue;
                    const size_t q = static_cast<size_t>(yy) * w + xx;
                    const float dY = tmp[q * 3] - cy, dB = tmp[q * 3 + 1] - cb, dR = tmp[q * 3 + 2] - cr;
                    const float sp = kSp[dx < 0 ? -dx : dx] * kSp[dy < 0 ? -dy : dy];
                    const float wy = sp * std::exp(-dY * dY * invY);
                    const float wc = sp * std::exp(-(dY * dY + dB * dB + dR * dR) * invC);
                    sumY += wy * tmp[q * 3];
                    wY += wy;
                    sumB += wc * tmp[q * 3 + 1];
                    sumR += wc * tmp[q * 3 + 2];
                    wC += wc;
                }
            }
            const float fy = wY > 1e-6f ? sumY / wY : cy;
            const float fb = wC > 1e-6f ? sumB / wC : cb;
            const float fr = wC > 1e-6f ? sumR / wC : cr;
            const float r = fy + fr / 0.713f;
            const float b = fy + fb / 0.564f;
            const float g = (fy - 0.299f * r - 0.114f * b) / 0.587f;
            rgb[c * 3] = clampf(r, 0.0f, 255.0f);
            rgb[c * 3 + 1] = clampf(g, 0.0f, 255.0f);
            rgb[c * 3 + 2] = clampf(b, 0.0f, 255.0f);
        }
    }
}

}  // namespace


// Progression 0..1 du traitement natif en cours (alignement puis tuiles), lue par l'application.
extern "C" JNIEXPORT jfloat JNICALL
Java_com_pixr_app_NativeEngine_progress(JNIEnv* /*env*/, jobject /*thiz*/) {
    const int at = gAlignTotal.load(), tt = gTileTotal.load();
    const float a = at > 0 ? static_cast<float>(gAlignDone.load()) / at : 0.0f;
    const float t = tt > 0 ? static_cast<float>(gTileDone.load()) / tt : 0.0f;
    if (at == 0) return clampf(t, 0.0f, 1.0f);   // traitement sans alignement (photo seule)
    return clampf(0.25f * a + 0.75f * t, 0.0f, 1.0f);
}

// =============================================================================================
// Amélioration des photos de la galerie (cœur de PixR) : fusion de rafale JPEG et amélioration
// automatique d'une photo seule. 100 % déterministe ; un garde-fou de fidélité borne chaque
// modification locale au niveau du bruit mesuré : rien d'autre que du bruit ou des artefacts
// ne peut être modifié, aucun détail ne peut être créé.
// =============================================================================================
namespace {

inline float lumaArgb(uint32_t c) {
    return 0.299f * ((c >> 16) & 0xFF) + 0.587f * ((c >> 8) & 0xFF) + 0.114f * (c & 0xFF);
}

// Estimation du bruit (Immerkær) sur la luminance, en ignorant les 25 % de pixels les plus texturés.
float estimateNoise(const std::vector<float>& L, int w, int h) {
    if (w < 8 || h < 8) return 0.0f;
    std::vector<float> resp, grad;
    resp.reserve(static_cast<size_t>(w) * h / 4);
    grad.reserve(resp.capacity());
    for (int y = 1; y < h - 1; y += 2)
        for (int x = 1; x < w - 1; x += 2) {
            const float* p = &L[static_cast<size_t>(y) * w + x];
            const float v = p[-w - 1] - 2 * p[-w] + p[-w + 1] - 2 * p[-1] + 4 * p[0] - 2 * p[1] + p[w - 1] - 2 * p[w] + p[w + 1];
            resp.push_back(std::fabs(v));
            grad.push_back(std::fabs(p[1] - p[-1]) + std::fabs(p[w] - p[-w]));
        }
    // On ne garde que le tiers le moins texturé : une texture fine (herbe) n'est pas du bruit, et une photo propre
    // doit être mesurée propre (banc : 0,13 sur une photo sans bruit), sinon on la débruiterait pour rien.
    std::vector<float> g(grad);
    const size_t q = g.size() / 3;
    std::nth_element(g.begin(), g.begin() + q, g.end());
    const float gcut = g[q];
    double acc = 0.0;
    size_t n = 0;
    for (size_t i = 0; i < resp.size(); ++i)
        if (grad[i] <= gcut) { acc += resp[i]; ++n; }
    if (n == 0) return 0.0f;
    return static_cast<float>(std::sqrt(3.14159265 / 2.0) * acc / (6.0 * n));
}

// Blocs JPEG : rapport des écarts aux frontières de 8 px sur les écarts internes (1 = aucun bloc visible).
float estimateBlockiness(const std::vector<float>& L, int w, int h) {
    double bnd = 0, in = 0;
    long nb = 0, ni = 0;
    for (int y = 0; y < h; y += 2)
        for (int x = 1; x < w - 1; ++x) {
            const float d = std::fabs(L[static_cast<size_t>(y) * w + x + 1] - L[static_cast<size_t>(y) * w + x]);
            if ((x & 7) == 7) { bnd += d; ++nb; } else if ((x & 7) == 3) { in += d; ++ni; }
        }
    for (int y = 1; y < h - 1; ++y)
        for (int x = 0; x < w; x += 2) {
            const float d = std::fabs(L[static_cast<size_t>(y + 1) * w + x] - L[static_cast<size_t>(y) * w + x]);
            if ((y & 7) == 7) { bnd += d; ++nb; } else if ((y & 7) == 3) { in += d; ++ni; }
        }
    if (nb == 0 || ni == 0 || in <= 1e-6) return 1.0f;
    return static_cast<float>((bnd / nb + 0.25) / (in / ni + 0.25));
}

void lumaPlaneArgb(const jint* px, int w, int h, std::vector<float>& L) {
    L.resize(static_cast<size_t>(w) * h);
    for (size_t i = 0; i < L.size(); ++i) L[i] = lumaArgb(static_cast<uint32_t>(px[i]));
}

// Courbe de tonalité GLOBALE et monotone (niveaux noir/blanc, contraste doux, saturation) : elle ne déplace
// ni ne crée aucun contenu, elle change seulement l'échelle des valeurs.
struct Tone {
    float black = 0, white = 255, contrast = 0, saturation = 1;
    void apply(float* rgb) const {
        const float inv = 1.0f / std::max(white - black, 1.0f);
        float g[3];
        for (int c = 0; c < 3; ++c) {
            const float x = clampf((rgb[c] - black) * inv, 0.0f, 1.0f);
            g[c] = x + contrast * (x * x * (3.0f - 2.0f * x) - x);
        }
        const float y = 0.299f * g[0] + 0.587f * g[1] + 0.114f * g[2];
        for (int c = 0; c < 3; ++c) rgb[c] = clampf(y + saturation * (g[c] - y), 0.0f, 1.0f) * 255.0f;
    }
};


// Carte de luminosité locale (basse résolution, floutée) : sert à éclaircir les ombres, tasser les hautes lumières
// et renforcer le contraste local sans toucher aux détails fins. C'est une simple échelle de valeurs : aucun contenu créé.
struct LumaMap {
    int bw = 1, mw = 1, mh = 1;
    std::vector<float> m;
    void build(const jint* px, int w, int h) {
        bw = std::max(8, (std::max(w, h) + 159) / 160);
        mw = (w + bw - 1) / bw; mh = (h + bw - 1) / bw;
        std::vector<double> acc(static_cast<size_t>(mw) * mh, 0.0);
        std::vector<int> cnt(acc.size(), 0);
        for (int y = 0; y < h; ++y)
            for (int x = 0; x < w; ++x) {
                const size_t k = static_cast<size_t>(y / bw) * mw + x / bw;
                acc[k] += lumaArgb(static_cast<uint32_t>(px[static_cast<size_t>(y) * w + x]));
                cnt[k]++;
            }
        m.assign(acc.size(), 0.0f);
        for (size_t i = 0; i < m.size(); ++i) m[i] = cnt[i] ? static_cast<float>(acc[i] / cnt[i]) : 0.0f;
        std::vector<float> tmp(m.size());
        for (int pass = 0; pass < 3; ++pass) {   // flou 3x3 répété : rayon effectif de plusieurs blocs
            for (int y = 0; y < mh; ++y)
                for (int x = 0; x < mw; ++x) {
                    float s = 0; int n = 0;
                    for (int yy = std::max(y - 1, 0); yy <= std::min(y + 1, mh - 1); ++yy)
                        for (int xx = std::max(x - 1, 0); xx <= std::min(x + 1, mw - 1); ++xx) { s += m[static_cast<size_t>(yy) * mw + xx]; ++n; }
                    tmp[static_cast<size_t>(y) * mw + x] = s / n;
                }
            m.swap(tmp);
        }
    }
    float at(int x, int y) const {
        const float fx = clampf((x + 0.5f) / bw - 0.5f, 0.0f, static_cast<float>(mw - 1));
        const float fy = clampf((y + 0.5f) / bw - 0.5f, 0.0f, static_cast<float>(mh - 1));
        const int x0 = static_cast<int>(fx), y0 = static_cast<int>(fy);
        const int x1 = std::min(x0 + 1, mw - 1), y1 = std::min(y0 + 1, mh - 1);
        const float tx = fx - x0, ty = fy - y0;
        const float* p = m.data();
        return (p[static_cast<size_t>(y0) * mw + x0] * (1 - tx) + p[static_cast<size_t>(y0) * mw + x1] * tx) * (1 - ty) +
               (p[static_cast<size_t>(y1) * mw + x0] * (1 - tx) + p[static_cast<size_t>(y1) * mw + x1] * tx) * ty;
    }
};

// Balance des blancs : gains R et B ramenant au gris les pixels déjà presque neutres (ni noirs, ni brûlés, ni très
// colorés). Une dominante forte et uniforme (herbe, coucher de soleil) n'est pas touchée : gains bornés à ±10 %.
void estimateWhiteBalance(const jint* px, int w, int h, float strength, float gains[3]) {
    gains[0] = gains[1] = gains[2] = 1.0f;
    if (strength <= 0.0f) return;
    double sr = 0, sg = 0, sb = 0;
    long n = 0, total = 0;
    const int step = std::max(1, static_cast<int>(std::sqrt(static_cast<double>(w) * h / 400000.0)));
    for (int y = 0; y < h; y += step)
        for (int x = 0; x < w; x += step) {
            const uint32_t c = static_cast<uint32_t>(px[static_cast<size_t>(y) * w + x]);
            const float r = static_cast<float>((c >> 16) & 0xFF), g = static_cast<float>((c >> 8) & 0xFF), b = static_cast<float>(c & 0xFF);
            ++total;
            const float mx = std::max(r, std::max(g, b)), mn = std::min(r, std::min(g, b));
            if (mx < 30.0f || mx > 235.0f || (mx - mn) > 0.30f * mx) continue;
            sr += r; sg += g; sb += b; ++n;
        }
    if (n < total / 50 || sg <= 0 || sr <= 0 || sb <= 0) return;
    const float gr = clampf(static_cast<float>(sg / sr), 0.90f, 1.10f), gb = clampf(static_cast<float>(sg / sb), 0.90f, 1.10f);
    gains[0] = 1.0f + (gr - 1.0f) * strength;
    gains[2] = 1.0f + (gb - 1.0f) * strength;
}

template <typename F>
void parallelTiles(int64_t ow, int64_t oh, int tileSize, F&& fn) {
    std::vector<std::pair<int64_t, int64_t>> tiles;
    for (int64_t ty = 0; ty < oh; ty += tileSize)
        for (int64_t tx = 0; tx < ow; tx += tileSize) tiles.emplace_back(tx, ty);
    gTileDone = 0;
    gTileTotal = static_cast<int>(tiles.size());
    unsigned nt = std::min(std::max(std::thread::hardware_concurrency(), 1u), 6u);
    if (const char* es = benchEnv("PIXR_THREADS")) nt = static_cast<unsigned>(std::max(1, std::atoi(es)));
    nt = std::min<unsigned>(nt, static_cast<unsigned>(tiles.size()));
    std::atomic<size_t> next{0};
    auto worker = [&]() {
        for (;;) {
            const size_t i = next.fetch_add(1);
            if (i >= tiles.size()) break;
            fn(tiles[i].first, tiles[i].second);
            gTileDone.fetch_add(1);
        }
    };
    if (nt <= 1) { worker(); return; }
    std::vector<std::thread> pool;
    for (unsigned t = 1; t < nt; ++t) pool.emplace_back(worker);
    worker();
    for (auto& th : pool) th.join();
}

}  // namespace

// Analyse d'une photo : [bruit (σ, 0..255), blocs JPEG (rapport), noir 0,5 %, blanc 99,5 %, saturation moyenne 0..1,
// part de fond clair, part d'encre sombre, part de pixels texturés].
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_pixr_app_NativeEngine_analyzeImage(JNIEnv* env, jobject /*thiz*/, jintArray srcArr, jint w, jint h) {
    if (!srcArr || w < 16 || h < 16 || env->GetArrayLength(srcArr) < w * h) return nullptr;
    jint* px = env->GetIntArrayElements(srcArr, nullptr);
    if (!px) return nullptr;
    std::vector<float> L;
    lumaPlaneArgb(px, w, h, L);
    double sat = 0;
    for (size_t i = 0; i < L.size(); i += 3) {
        const uint32_t c = static_cast<uint32_t>(px[i]);
        const int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
        const int mx = std::max(r, std::max(g, b)), mn = std::min(r, std::min(g, b));
        sat += mx > 0 ? static_cast<double>(mx - mn) / mx : 0.0;
    }
    env->ReleaseIntArrayElements(srcArr, px, JNI_ABORT);
    const float noise = estimateNoise(L, w, h);
    const float blocks = estimateBlockiness(L, w, h);
    std::vector<float> s;
    for (size_t i = 0; i < L.size(); i += 3) s.push_back(L[i]);
    std::vector<float> s2(s);
    const size_t lo = s.size() * 5 / 1000, hi = std::min(s.size() - 1, s.size() * 995 / 1000);
    std::nth_element(s.begin(), s.begin() + lo, s.end());
    const float p0 = s[lo];
    std::nth_element(s2.begin(), s2.begin() + hi, s2.end());
    const float p1 = s2[hi];
    long bright = 0, dark = 0, textured = 0, cnt = 0;
    const float mid = 0.5f * (p0 + p1);
    for (int y = 1; y < h - 1; y += 3)
        for (int x = 1; x < w - 1; x += 3) {
            const size_t i = static_cast<size_t>(y) * w + x;
            const float v = L[i];
            if (v > mid + 0.25f * (p1 - p0)) ++bright;
            if (v < mid - 0.25f * (p1 - p0)) ++dark;
            if (std::fabs(L[i + 1] - L[i - 1]) + std::fabs(L[i + w] - L[i - w]) > 6.0f * std::max(noise, 1.0f)) ++textured;
            ++cnt;
        }
    const float out[8] = {noise, blocks, p0, p1, static_cast<float>(sat / std::max<size_t>(1, L.size() / 3)),
                          static_cast<float>(bright) / std::max(1L, cnt), static_cast<float>(dark) / std::max(1L, cnt),
                          static_cast<float>(textured) / std::max(1L, cnt)};
    jfloatArray res = env->NewFloatArray(8);
    if (res) env->SetFloatArrayRegion(res, 0, 8, out);
    return res;
}

// Amélioration automatique d'une photo seule, à résolution d'origine.
// params : [σ bruit (0..255), déblocage 0..1, débruitage 0..1, noir, blanc, contraste 0..1, saturation, accentuation,
//           garde-fou k (multiple de σ ; 0 = désactivé)].
//           plancher du garde-fou (niveaux), ombres 0..1, hautes lumières 0..1, clarté 0..1, balance des blancs 0..1].
// Garde-fou : la modification locale (hors tonalité) est bornée à ±max(k·σ, plancher) niveaux en luminance,
// + 6 niveaux si déblocage ; au-delà, on revient à l'original. Aucun contenu nouveau n'est possible.
// La tonalité (courbe, ombres, hautes lumières, clarté, balance des blancs) ne fait que changer l'échelle des valeurs.
extern "C" JNIEXPORT jintArray JNICALL
Java_com_pixr_app_NativeEngine_autoEnhance(JNIEnv* env, jobject /*thiz*/, jintArray srcArr, jint w, jint h, jfloatArray parArr) {
    if (!srcArr || !parArr || w < 16 || h < 16 || env->GetArrayLength(srcArr) < w * h || env->GetArrayLength(parArr) < 14)
        return nullptr;
    if (static_cast<int64_t>(w) * h > 60000000LL) return nullptr;
    jfloat par[14];
    env->GetFloatArrayRegion(parArr, 0, 14, par);
    const float sigma = clampf(par[0], 0.0f, 40.0f), deblock = clampf(par[1], 0.0f, 1.0f), denoise = clampf(par[2], 0.0f, 1.0f);
    Tone tone;
    tone.black = par[3]; tone.white = par[4]; tone.contrast = clampf(par[5], 0.0f, 1.0f); tone.saturation = clampf(par[6], 0.0f, 2.0f);
    const float sharpen = clampf(par[7], 0.0f, 2.0f), guardK = clampf(par[8], 0.0f, 10.0f);
    const float guardFloor = clampf(par[9], 0.0f, 20.0f);
    const float shadows = clampf(par[10], 0.0f, 1.0f), highlights = clampf(par[11], 0.0f, 1.0f);
    const float clarity = clampf(par[12], 0.0f, 1.0f), wbStrength = clampf(par[13], 0.0f, 1.0f);
    jint* px = env->GetIntArrayElements(srcArr, nullptr);
    if (!px) return nullptr;
    jintArray outArr = env->NewIntArray(w * h);
    if (!outArr) { env->ReleaseIntArrayElements(srcArr, px, JNI_ABORT); return nullptr; }
    std::vector<jint> out(static_cast<size_t>(w) * h);
    const float guardT = std::max(guardK * sigma, guardFloor) + (deblock > 0.0f ? 6.0f * deblock : 0.0f);
    const float sharpTau = 1.5f + 2.0f * sigma;
    gAlignDone = 0; gAlignTotal = 0;
    LumaMap lmap;
    const bool localTone = shadows > 0.0f || highlights > 0.0f || clarity > 0.0f;
    if (localTone) lmap.build(px, w, h);
    float wb[3];
    estimateWhiteBalance(px, w, h, wbStrength, wb);
    { std::lock_guard<std::mutex> lk(gDiffMutex); gDiffSum = gDiffChanged = gDiffCount = 0.0; gDiffMax = 0.0f; }
    constexpr int kTile = 256, kHalo = 6;
    parallelTiles(w, h, kTile, [&](int64_t tx, int64_t ty) {
        const int tw = static_cast<int>(std::min<int64_t>(kTile, w - tx)), th = static_cast<int>(std::min<int64_t>(kTile, h - ty));
        const int rx0 = std::max<int>(0, static_cast<int>(tx) - kHalo), ry0 = std::max<int>(0, static_cast<int>(ty) - kHalo);
        const int rx1 = std::min<int>(w, static_cast<int>(tx) + tw + kHalo), ry1 = std::min<int>(h, static_cast<int>(ty) + th + kHalo);
        const int rw = rx1 - rx0, rh = ry1 - ry0;
        std::vector<float> orig(static_cast<size_t>(rw) * rh * 3), buf, tmp, lp;
        for (int y = 0; y < rh; ++y)
            for (int x = 0; x < rw; ++x) {
                const uint32_t c = static_cast<uint32_t>(px[static_cast<size_t>(ry0 + y) * w + rx0 + x]);
                float* o = &orig[(static_cast<size_t>(y) * rw + x) * 3];
                o[0] = static_cast<float>((c >> 16) & 0xFF); o[1] = static_cast<float>((c >> 8) & 0xFF); o[2] = static_cast<float>(c & 0xFF);
            }
        buf = orig;
        if (deblock > 0.0f) bilateralDenoiseRgb(buf, rw, rh, clampf(0.35f + 0.5f * deblock, 0.0f, 1.0f), tmp);
        if (denoise > 0.0f) bilateralDenoiseRgb(buf, rw, rh, denoise, tmp);
        if (sharpen > 0.0f) {
            lp.assign(buf.size(), 0.0f);
            blur3x3(buf, rw, rh, lp);
            std::vector<float> sharp(buf);
            for (int y = 0; y < rh; ++y)
                for (int x = 0; x < rw; ++x)
                    for (int ch = 0; ch < 3; ++ch) {
                        const size_t i = (static_cast<size_t>(y) * rw + x) * 3 + ch;
                        float mn = 255.0f, mx = 0.0f;
                        for (int yy = std::max(y - 1, 0); yy <= std::min(y + 1, rh - 1); ++yy)
                            for (int xx = std::max(x - 1, 0); xx <= std::min(x + 1, rw - 1); ++xx) {
                                const float q = buf[(static_cast<size_t>(yy) * rw + xx) * 3 + ch];
                                mn = std::min(mn, q); mx = std::max(mx, q);
                            }
                        const float dd = buf[i] - lp[i];
                        sharp[i] = clampf(buf[i] + sharpen * dd * (std::fabs(dd) / (std::fabs(dd) + sharpTau)), mn - 1.0f, mx + 1.0f);
                    }
            buf.swap(sharp);
        }
        double dSum = 0.0, dChanged = 0.0, dCount = 0.0;
        float dMax = 0.0f;
        for (int y = 0; y < th; ++y)
            for (int x = 0; x < tw; ++x) {
                const size_t bi = (static_cast<size_t>(ty - ry0 + y) * rw + (tx - rx0 + x)) * 3;
                float v[3] = {buf[bi], buf[bi + 1], buf[bi + 2]};
                if (guardK > 0.0f) {
                    // Garde-fou de fidélité, appliqué à la luminance ET à chaque canal.
                    const float* o = &orig[bi];
                    const float dl = (0.299f * (v[0] - o[0]) + 0.587f * (v[1] - o[1]) + 0.114f * (v[2] - o[2]));
                    const float scale = std::fabs(dl) > guardT ? guardT / std::fabs(dl) : 1.0f;
                    for (int c = 0; c < 3; ++c) v[c] = o[c] + clampf((v[c] - o[c]) * scale, -1.5f * guardT, 1.5f * guardT);
                }
                if (wbStrength > 0.0f) for (int c = 0; c < 3; ++c) v[c] = clampf(v[c] * wb[c], 0.0f, 255.0f);
                if (localTone) {
                    const float L = 0.299f * v[0] + 0.587f * v[1] + 0.114f * v[2];
                    const float Ll = lmap.at(static_cast<int>(tx) + x, static_cast<int>(ty) + y);
                    if (shadows > 0.0f) {   // éclaircit les zones localement sombres, sans brûler ce qui est déjà clair
                        const float s = clampf((120.0f - Ll) / 120.0f, 0.0f, 1.0f);
                        const float f = 1.0f + shadows * 0.9f * s * clampf(1.0f - L / 200.0f, 0.0f, 1.0f);
                        for (int c = 0; c < 3; ++c) v[c] *= f;
                    }
                    if (highlights > 0.0f) {   // tasse les zones localement très claires
                        const float hh = clampf((Ll - 150.0f) / 105.0f, 0.0f, 1.0f);
                        const float f = 1.0f - highlights * 0.35f * hh * clampf(L / 255.0f, 0.0f, 1.0f);
                        for (int c = 0; c < 3; ++c) v[c] *= f;
                    }
                    if (clarity > 0.0f) {   // contraste local sur les tons moyens (rayon large : pas de halo sur les détails fins)
                        const float L2 = 0.299f * v[0] + 0.587f * v[1] + 0.114f * v[2];
                        const float mid = 4.0f * clampf(L2 / 255.0f, 0.0f, 1.0f) * (1.0f - clampf(L2 / 255.0f, 0.0f, 1.0f));
                        const float d = clampf(clarity * 0.9f * (L2 - Ll) * mid, -35.0f, 35.0f);
                        for (int c = 0; c < 3; ++c) v[c] += d;
                    }
                    for (int c = 0; c < 3; ++c) v[c] = clampf(v[c], 0.0f, 255.0f);
                }
                tone.apply(v);
                uint32_t c[3];
                for (int k = 0; k < 3; ++k) c[k] = static_cast<uint32_t>(clampf(v[k], 0.0f, 255.0f) + 0.5f);
                out[static_cast<size_t>(ty + y) * w + tx + x] = static_cast<jint>(0xFF000000u | (c[0] << 16) | (c[1] << 8) | c[2]);
                // Écart avec la photo d'origine (moyenne des 3 canaux, niveaux 0..255).
                const uint32_t o = static_cast<uint32_t>(px[static_cast<size_t>(ty + y) * w + tx + x]);
                const int dr = std::abs(static_cast<int>(c[0]) - static_cast<int>((o >> 16) & 0xFF));
                const int dg = std::abs(static_cast<int>(c[1]) - static_cast<int>((o >> 8) & 0xFF));
                const int db = std::abs(static_cast<int>(c[2]) - static_cast<int>(o & 0xFF));
                const int dm = std::max(dr, std::max(dg, db));
                dSum += (dr + dg + db) / 3.0; dCount += 1.0;
                if (dm >= 3) dChanged += 1.0;
                dMax = std::max(dMax, static_cast<float>(dm));
            }
        std::lock_guard<std::mutex> lk(gDiffMutex);
        gDiffSum += dSum; gDiffChanged += dChanged; gDiffCount += dCount; gDiffMax = std::max(gDiffMax, dMax);
    });
    env->ReleaseIntArrayElements(srcArr, px, JNI_ABORT);
    env->SetIntArrayRegion(outArr, 0, w * h, out.data());
    return outArr;
}

// Écart de la dernière amélioration : [écart moyen (niveaux 0..255), part des pixels changés d'au moins 3 niveaux 0..1,
// écart maximal]. Sert à dire honnêtement si la photo a vraiment changé.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_pixr_app_NativeEngine_lastDiff(JNIEnv* env, jobject /*thiz*/) {
    float out[3] = {0, 0, 0};
    {
        std::lock_guard<std::mutex> lk(gDiffMutex);
        if (gDiffCount > 0.0) { out[0] = static_cast<float>(gDiffSum / gDiffCount); out[1] = static_cast<float>(gDiffChanged / gDiffCount); out[2] = gDiffMax; }
    }
    jfloatArray res = env->NewFloatArray(3);
    if (res) env->SetFloatArrayRegion(res, 0, 3, out);
    return res;
}

// Fusion d'une rafale de photos (galerie), 2 à 12 images ARGB de même taille,
// la première servant de référence. Alignement sous-pixel (global + local), rejet du
// mouvement adapté au bruit, régression à noyau adaptatif sur la grille de sortie (vraie super-résolution
// quand les photos sont légèrement décalées), débruitage résiduel et accentuation à seuil.
// params : [σ bruit (0 = estimé), accentuation, débruitage 0..1 (négatif = auto)]. factor : 1 ou 2.
extern "C" JNIEXPORT jintArray JNICALL
Java_com_pixr_app_NativeEngine_fuseBurst(JNIEnv* env, jobject /*thiz*/, jobjectArray framesArr, jint w, jint h, jint factor,
                                         jfloatArray parArr) {
    if (!framesArr || !parArr || w < 64 || h < 64 || factor < 1 || factor > 2 || env->GetArrayLength(parArr) < 3) return nullptr;
    const int n = env->GetArrayLength(framesArr);
    if (n < 2 || n > 12) return nullptr;
    const int64_t ow = static_cast<int64_t>(w) * factor, oh = static_cast<int64_t>(h) * factor;
    if (ow * oh > 50000000LL) return nullptr;
    jfloat par[3];
    env->GetFloatArrayRegion(parArr, 0, 3, par);

    std::vector<jintArray> arrs(n, nullptr);
    std::vector<jint*> px(n, nullptr);
    auto releaseAll = [&]() {
        for (int k = 0; k < n; ++k)
            if (px[k]) env->ReleaseIntArrayElements(arrs[k], px[k], JNI_ABORT);
    };
    for (int k = 0; k < n; ++k) {
        arrs[k] = static_cast<jintArray>(env->GetObjectArrayElement(framesArr, k));
        if (!arrs[k] || env->GetArrayLength(arrs[k]) < w * h) { releaseAll(); return nullptr; }
        px[k] = env->GetIntArrayElements(arrs[k], nullptr);
        if (!px[k]) { releaseAll(); return nullptr; }
    }
    gAlignDone = 0; gAlignTotal = n - 1; gTileDone = 0; gTileTotal = 0;

    std::vector<std::vector<float>> L(n);
    lumaPlaneArgb(px[0], w, h, L[0]);
    const float sigma = par[0] > 0.0f ? par[0] : std::max(estimateNoise(L[0], w, h), 0.5f);
    std::vector<std::vector<Motion>> motions(n);
    int gbw = 0, gbh = 0;
    {
        std::vector<int> gws(n, 0), ghs(n, 0);
        std::atomic<int> nextF{1};
        auto aw = [&]() {
            for (;;) {
                const int k = nextF.fetch_add(1);
                if (k >= n) break;
                lumaPlaneArgb(px[k], w, h, L[k]);
                computeMotion(L[0], L[k], w, h, motions[k], gws[k], ghs[k]);
                gAlignDone.fetch_add(1);
            }
        };
        unsigned na = std::min(std::max(std::thread::hardware_concurrency(), 1u), 4u);
        na = std::min<unsigned>(na, static_cast<unsigned>(n - 1));
        std::vector<std::thread> pool;
        for (unsigned t = 1; t < na; ++t) pool.emplace_back(aw);
        aw();
        for (auto& th : pool) th.join();
        gbw = gws[1]; gbh = ghs[1];
    }

    // Niveau de détail par pixel source (gradient de la référence comparé au bruit) -> largeur du noyau.
    constexpr int kLevels = 6, kLutN = 512;
    const float sigFlat = factor == 2 ? 0.70f : 0.75f, sigDetail = factor == 2 ? 0.40f : 0.36f;
    std::vector<float> wlk(static_cast<size_t>(kLevels) * kLutN);
    float cut2[kLevels];
    for (int l = 0; l < kLevels; ++l) {
        const float sg = sigFlat + (sigDetail - sigFlat) * static_cast<float>(l) / (kLevels - 1);
        for (int i = 0; i < kLutN; ++i) wlk[static_cast<size_t>(l) * kLutN + i] = std::exp(-(static_cast<float>(i) / 128.0f) / (2.0f * sg * sg));
        cut2[l] = std::min(4.0f, 11.0f * sg * sg);
    }
    std::vector<uint8_t> level(static_cast<size_t>(w) * h, 0);
    {
        // Détail mesuré sur la référence NON lissée (un lissage effacerait les textures fines comme l'herbe),
        // avec des seuils tirés du bruit estimé.
        const std::vector<float>& s = L[0];
        const float gLo = 0.9f * sigma + 0.3f, gHi = gLo + 2.0f * sigma + 2.5f;
        for (int y = 1; y < h - 1; ++y)
            for (int x = 1; x < w - 1; ++x) {
                const size_t i = static_cast<size_t>(y) * w + x;
                const float g = 0.5f * (std::fabs(s[i + 1] - s[i - 1]) + std::fabs(s[i + w] - s[i - w]));
                level[i] = static_cast<uint8_t>(clampf((g - gLo) / (gHi - gLo), 0.0f, 1.0f) * (kLevels - 1) + 0.5f);
            }
    }
    const float rejectT = clampf(4.0f * sigma + 5.0f, 6.0f, 32.0f);
    const float sharpen = clampf(par[1], 0.0f, 2.0f) * (factor == 2 ? 1.25f : 1.0f);
    const float residual = sigma / std::sqrt(static_cast<float>(n));
    const float denoise = par[2] >= 0.0f ? clampf(par[2], 0.0f, 1.0f) : clampf(0.08f * residual, 0.0f, 0.6f);
    const float sharpTau = 1.5f + 2.0f * residual + 6.0f * denoise;
    const float invF = 1.0f / static_cast<float>(factor);

    jintArray outArr = env->NewIntArray(static_cast<jsize>(ow * oh));
    if (!outArr) { releaseAll(); return nullptr; }
    std::vector<jint> out(static_cast<size_t>(ow * oh));
    constexpr int kTile = 192, kHalo = 3;
    parallelTiles(ow, oh, kTile, [&](int64_t tx, int64_t ty) {
        const int tw = static_cast<int>(std::min<int64_t>(kTile, ow - tx)), th = static_cast<int>(std::min<int64_t>(kTile, oh - ty));
        const int rx0 = static_cast<int>(std::max<int64_t>(0, tx - kHalo)), ry0 = static_cast<int>(std::max<int64_t>(0, ty - kHalo));
        const int rx1 = static_cast<int>(std::min<int64_t>(ow, tx + tw + kHalo)), ry1 = static_cast<int>(std::min<int64_t>(oh, ty + th + kHalo));
        const int rw = rx1 - rx0, rh = ry1 - ry0;
        std::vector<float> buf(static_cast<size_t>(rw) * rh * 3), tmp, lp;
        for (int y = 0; y < rh; ++y) {
            const float sy = (static_cast<float>(ry0 + y) + 0.5f) * invF - 0.5f;
            const int by = std::min(std::max(static_cast<int>(std::max(sy, 0.0f)) / kFineBlock, 0), gbh - 1);
            for (int x = 0; x < rw; ++x) {
                const float sx = (static_cast<float>(rx0 + x) + 0.5f) * invF - 0.5f;
                const int bx = std::min(std::max(static_cast<int>(std::max(sx, 0.0f)) / kFineBlock, 0), gbw - 1);
                const int cx = std::min(std::max(static_cast<int>(sx + 0.5f), 0), w - 1), cy = std::min(std::max(static_cast<int>(sy + 0.5f), 0), h - 1);
                const int lvl = level[static_cast<size_t>(cy) * w + cx];
                const float refL = bilin(L[0].data(), w, h, sx, sy);
                float acc[3] = {0, 0, 0}, ws = 0.0f;
                auto gather = [&](const float* lut, float cutL) {
                    acc[0] = acc[1] = acc[2] = 0.0f; ws = 0.0f;
                    for (int k = 0; k < n; ++k) {
                        float qx = sx, qy = sy, wk = 1.0f;
                        if (k > 0) {
                            const Motion& m = motions[k][static_cast<size_t>(by) * gbw + bx];
                            if (!m.ok) continue;
                            qx += m.dx; qy += m.dy;
                            if (qx < 0.0f || qy < 0.0f || qx > w - 1.0f || qy > h - 1.0f) continue;
                            const float d = std::fabs(bilin(L[k].data(), w, h, qx, qy) - refL);
                            if (d >= rejectT) continue;
                            const float q = d / rejectT;
                            wk = (1.0f - q * q) * m.q;
                        }
                        const int ix = static_cast<int>(std::floor(qx)), iy = static_cast<int>(std::floor(qy));
                        for (int yy = std::max(iy - 1, 0); yy <= std::min(iy + 2, h - 1); ++yy) {
                            const float dy = static_cast<float>(yy) - qy, dy2 = dy * dy;
                            if (dy2 >= cutL) continue;
                            const jint* row = px[k] + static_cast<size_t>(yy) * w;
                            for (int xx = std::max(ix - 1, 0); xx <= std::min(ix + 2, w - 1); ++xx) {
                                const float dx = static_cast<float>(xx) - qx, d2 = dx * dx + dy2;
                                if (d2 >= cutL) continue;
                                const float wg = wk * lut[static_cast<int>(d2 * 128.0f)];
                                const uint32_t c = static_cast<uint32_t>(row[xx]);
                                acc[0] += wg * ((c >> 16) & 0xFF); acc[1] += wg * ((c >> 8) & 0xFF); acc[2] += wg * (c & 0xFF);
                                ws += wg;
                            }
                        }
                    }
                };
                gather(&wlk[static_cast<size_t>(lvl) * kLutN], cut2[lvl]);
                if (ws < 0.05f) gather(&wlk[0], cut2[0]);
                float* o = &buf[(static_cast<size_t>(y) * rw + x) * 3];
                if (ws > 1e-6f) { o[0] = acc[0] / ws; o[1] = acc[1] / ws; o[2] = acc[2] / ws; }
                else {
                    const uint32_t c = static_cast<uint32_t>(px[0][static_cast<size_t>(cy) * w + cx]);
                    o[0] = (c >> 16) & 0xFF; o[1] = (c >> 8) & 0xFF; o[2] = c & 0xFF;
                }
            }
        }
        if (denoise > 0.0f) bilateralDenoiseRgb(buf, rw, rh, denoise, tmp);
        if (sharpen > 0.0f) { lp.assign(buf.size(), 0.0f); blur3x3(buf, rw, rh, lp); }
        for (int y = 0; y < th; ++y)
            for (int x = 0; x < tw; ++x) {
                const size_t bi = (static_cast<size_t>(ty - ry0 + y) * rw + (tx - rx0 + x)) * 3;
                float lmin[3] = {255.0f, 255.0f, 255.0f}, lmax[3] = {0.0f, 0.0f, 0.0f};
                if (sharpen > 0.0f) {
                    const int by0 = static_cast<int>(ty - ry0 + y), bx0 = static_cast<int>(tx - rx0 + x);
                    for (int yy = std::max(by0 - 1, 0); yy <= std::min(by0 + 1, rh - 1); ++yy)
                        for (int xx = std::max(bx0 - 1, 0); xx <= std::min(bx0 + 1, rw - 1); ++xx)
                            for (int ch = 0; ch < 3; ++ch) {
                                const float q = buf[(static_cast<size_t>(yy) * rw + xx) * 3 + ch];
                                lmin[ch] = std::min(lmin[ch], q);
                                lmax[ch] = std::max(lmax[ch], q);
                            }
                }
                uint32_t c[3];
                for (int ch = 0; ch < 3; ++ch) {
                    float v = buf[bi + ch];
                    if (sharpen > 0.0f) {
                        const float dd = v - lp[bi + ch];
                        v += sharpen * dd * (std::fabs(dd) / (std::fabs(dd) + sharpTau));
                        v = clampf(v, lmin[ch] - 1.0f, lmax[ch] + 1.0f);   // anti-halo : pas de dépassement local
                    }
                    c[ch] = static_cast<uint32_t>(clampf(v, 0.0f, 255.0f) + 0.5f);
                }
                out[static_cast<size_t>(ty + y) * ow + tx + x] = static_cast<jint>(0xFF000000u | (c[0] << 16) | (c[1] << 8) | c[2]);
            }
    });
    releaseAll();
    env->SetIntArrayRegion(outArr, 0, static_cast<jsize>(ow * oh), out.data());
    return outArr;
}
