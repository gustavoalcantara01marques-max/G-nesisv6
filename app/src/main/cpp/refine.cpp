#include "refine.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <limits>

#include "segment.h"
#include "volume.h"
#include "volume_detail.h"

namespace p3d {
namespace {

struct V3 {
    float x = 0, y = 0, z = 0;
};
inline V3 operator+(V3 a, V3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
inline V3 operator-(V3 a, V3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
inline V3 operator*(V3 a, float s) { return {a.x * s, a.y * s, a.z * s}; }
inline float dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline V3 cross(V3 a, V3 b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
inline float len(V3 a) { return std::sqrt(dot(a, a)); }
inline V3 norm(V3 a) {
    float l = len(a);
    return l > 1e-8f ? a * (1.f / l) : V3{0, 1, 0};
}
inline float clamp01(float x) { return std::min(1.f, std::max(0.f, x)); }

inline size_t at(int R, int i, int j, int k) { return (static_cast<size_t>(i) * R + j) * R + k; }

struct Field {
    float* f;
    int R;
    float get(int i, int j, int k) const {
        i = std::min(R - 1, std::max(0, i));
        j = std::min(R - 1, std::max(0, j));
        k = std::min(R - 1, std::max(0, k));
        return f[at(R, i, j, k)];
    }
    // trilinear (coordenadas em voxels)
    float sample(V3 p) const {
        float x = std::min(R - 1.001f, std::max(0.f, p.x));
        float y = std::min(R - 1.001f, std::max(0.f, p.y));
        float z = std::min(R - 1.001f, std::max(0.f, p.z));
        int i = static_cast<int>(x), j = static_cast<int>(y), k = static_cast<int>(z);
        float a = x - i, b = y - j, c = z - k;
        float r = 0;
        for (int di = 0; di < 2; ++di)
            for (int dj = 0; dj < 2; ++dj)
                for (int dk = 0; dk < 2; ++dk)
                    r += (di ? a : 1 - a) * (dj ? b : 1 - b) * (dk ? c : 1 - c) * get(i + di, j + dj, k + dk);
        return r;
    }
    // normal para fora (f > 0 dentro, entao -gradiente)
    V3 normal(V3 p) const {
        const float e = 1.f;
        V3 g{sample({p.x + e, p.y, p.z}) - sample({p.x - e, p.y, p.z}),
             sample({p.x, p.y + e, p.z}) - sample({p.x, p.y - e, p.z}),
             sample({p.x, p.y, p.z + e}) - sample({p.x, p.y, p.z - e})};
        return norm(g * -1.f);
    }
    // leva o ponto ate a superficie (f ~ distancia em voxels perto dela)
    V3 project(V3 p) const {
        for (int it = 0; it < 4; ++it) {
            float v = sample(p);
            if (std::fabs(v) < 0.05f) break;
            p = p + normal(p) * std::max(-6.f, std::min(6.f, v));
        }
        return p;
    }
};

uint32_t hash32(uint32_t x) {
    x ^= x >> 16;
    x *= 0x7feb352dU;
    x ^= x >> 15;
    x *= 0x846ca68bU;
    x ^= x >> 16;
    return x;
}

struct Rng {
    uint32_t s;
    float next() {
        s = hash32(s + 0x9e3779b9U);
        return (s & 0xFFFFFF) / 16777216.f;
    }
};

void frame(V3 n, V3& t1, V3& t2) {
    V3 up = std::fabs(n.y) > 0.9f ? V3{1, 0, 0} : V3{0, 1, 0};
    t1 = norm(cross(up, n));
    t2 = norm(cross(n, t1));
}

inline float soft(float half, float x) { return clamp01(half - std::fabs(x) + 0.5f); }
inline float box(float u, float v, float hu, float hv) { return soft(hu, u) * soft(hv, v); }
inline float dome(float u, float v, float r) {
    float rho = std::sqrt(u * u + v * v);
    if (rho >= r + 0.5f) return 0.f;
    float q = std::min(1.f, rho / std::max(r, 0.5f));
    return std::sqrt(std::max(0.f, 1.f - q * q)) * clamp01(r - rho + 0.5f);
}

// Desloca a superficie ao longo da normal: delta(u, v) em voxels (+ levanta, - rebaixa).
template <class M>
void stamp(Field& F, V3 p, V3 n, V3 t1, V3 t2, float ext, float depth, M mask) {
    const int R = F.R;
    const int rad = static_cast<int>(std::ceil(ext + depth + 3.f));
    const int ci = static_cast<int>(std::lround(p.x)), cj = static_cast<int>(std::lround(p.y)),
              ck = static_cast<int>(std::lround(p.z));
    for (int i = std::max(1, ci - rad); i <= std::min(R - 2, ci + rad); ++i)
        for (int j = std::max(1, cj - rad); j <= std::min(R - 2, cj + rad); ++j)
            for (int k = std::max(1, ck - rad); k <= std::min(R - 2, ck + rad); ++k) {
                V3 d{i - p.x, j - p.y, k - p.z};
                float w = dot(d, n);
                if (w < -(depth + 3.f) || w > depth + 3.f) continue;
                float delta = mask(dot(d, t1), dot(d, t2));
                if (delta != 0.f) F.f[at(R, i, j, k)] += delta;
            }
}

// Une uma capsula (segmento a-b, raio r, em voxels) ao volume.
void capsule(Field& F, V3 a, V3 b, float r) {
    const int R = F.R;
    V3 lo{std::min(a.x, b.x) - r - 2, std::min(a.y, b.y) - r - 2, std::min(a.z, b.z) - r - 2};
    V3 hi{std::max(a.x, b.x) + r + 2, std::max(a.y, b.y) + r + 2, std::max(a.z, b.z) + r + 2};
    V3 ab = b - a;
    float l2 = std::max(1e-6f, dot(ab, ab));
    for (int i = std::max(1, static_cast<int>(lo.x)); i <= std::min(R - 2, static_cast<int>(hi.x) + 1); ++i)
        for (int j = std::max(1, static_cast<int>(lo.y)); j <= std::min(R - 2, static_cast<int>(hi.y) + 1); ++j)
            for (int k = std::max(1, static_cast<int>(lo.z)); k <= std::min(R - 2, static_cast<int>(hi.z) + 1); ++k) {
                V3 p{static_cast<float>(i), static_cast<float>(j), static_cast<float>(k)};
                float t = std::min(1.f, std::max(0.f, dot(p - a, ab) / l2));
                float g = r - len(p - (a + ab * t));
                float& v = F.f[at(R, i, j, k)];
                // união suave (k = 1,2 voxel): cria um filete nas junções e evita "beliscões" na malha
                const float kk = 1.2f, d = std::fabs(g - v);
                v = std::max(v, g) + (d < kk ? (kk - d) * (kk - d) / (4.f * kk) : 0.f);
            }
}

// Paredes finas: o que uma abertura (erosão + dilatação) com raio rT removeria, mas só onde forma
// uma "folha" (3+ vizinhos finos). Assim os cantos vivos de uma caixa não contam como parede fina.
size_t thinMask(const float* f, int R, float rT, std::vector<uint8_t>& thin) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<float> sdf;
    detail::sdfFromField(f, R, 0.f, sdf);
    std::vector<uint8_t> eroded(N), raw(N);
    for (size_t q = 0; q < N; ++q) eroded[q] = sdf[q] > rT;
    std::vector<float> d2;
    detail::sqEdt(eroded, R, d2);
    const float lim = (rT + 0.6f) * (rT + 0.6f);
    for (size_t q = 0; q < N; ++q) raw[q] = f[q] > 0.f && d2[q] > lim;
    thin.assign(N, 0);
    size_t n = 0;
    for (int i = 1; i < R - 1; ++i)
        for (int j = 1; j < R - 1; ++j)
            for (int k = 1; k < R - 1; ++k) {
                size_t q = at(R, i, j, k);
                if (!raw[q]) continue;
                int nb = raw[at(R, i + 1, j, k)] + raw[at(R, i - 1, j, k)] + raw[at(R, i, j + 1, k)] +
                         raw[at(R, i, j - 1, k)] + raw[at(R, i, j, k + 1)] + raw[at(R, i, j, k - 1)];
                if (nb >= 3) {
                    thin[q] = 1;
                    ++n;
                }
            }
    return n;
}

const char* TYPE_NAMES[] = {"parafusos", "painéis", "ranhuras", "pistões", "cabos", "relevo", "encaixes"};
const char* REGION_NAMES[] = {"todo", "topo", "base", "frente", "trás", "direita", "esquerda"};

bool inRegion(int region, V3 n) {
    switch (region) {
        case RG_TOP: return n.y > 0.55f;
        case RG_BOTTOM: return n.y < -0.55f;
        case RG_FRONT: return n.z < -0.55f;
        case RG_BACK: return n.z > 0.55f;
        case RG_RIGHT: return n.x < -0.55f;
        case RG_LEFT: return n.x > 0.55f;
        default: return true;
    }
}

}  // namespace

// ───────────────────────── engrossar paredes finas ─────────────────────────

std::string opThicken(float* f, int R, float minThickScene) {
    const size_t N = static_cast<size_t>(R) * R * R;
    const float rT = std::max(0.6f, 0.5f * minThickScene * (R - 1) / 2.f);
    size_t inside = 0;
    for (size_t q = 0; q < N; ++q) inside += f[q] > 0.f;
    std::vector<uint8_t> thin;
    const size_t nThin = thinMask(f, R, rT, thin);
    if (nThin == 0 || inside == 0) return "nenhuma parede fina";
    std::vector<float> dt;
    detail::sqEdt(thin, R, dt);
    const float a = 1.3f * rT + 0.6f;
    const float reach = a + rT + 2.f;
    for (size_t q = 0; q < N; ++q) {
        if (dt[q] >= reach * reach) continue;
        float w = clamp01(1.f - std::sqrt(dt[q]) / reach);
        w = w * w * (3.f - 2.f * w);
        f[q] += a * w;
    }
    char buf[120];
    std::snprintf(buf, sizeof buf, "engrossou %.1f%% do volume (paredes < %.3f)", 100.f * nThin / inside, minThickScene);
    return buf;
}

// ───────────────────────── relatório de geometria ─────────────────────────

std::vector<float> geometryReport(const float* f, const uint8_t* labels, int R, float minThickScene) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<float> out(GR_COUNT, 0.f);
    std::vector<float> st = volumeStats(f, R);
    std::vector<uint8_t> occ(N);
    size_t inside = 0;
    for (size_t q = 0; q < N; ++q) inside += (occ[q] = f[q] > 0.f);
    out[GR_INSIDE] = static_cast<float>(inside) / N;
    out[GR_MIN_THICK] = minThickScene;
    if (inside == 0) return out;
    if (st.size() > 12) {
        out[GR_PIECES] = st[10];
        out[GR_LARGEST] = st[11];
        out[GR_VOIDS] = st[12];
        for (int d = 0; d < 3; ++d) out[GR_SIZE + d] = st[4 + d] - st[1 + d];
    }
    std::vector<int> sizes;
    detail::components(occ, R, sizes);
    int small = 0;
    for (int s : sizes)
        if (s < 0.01 * inside) ++small;
    out[GR_SMALL_PIECES] = static_cast<float>(small);

    // paredes finas
    const float rT = std::max(0.6f, 0.5f * minThickScene * (R - 1) / 2.f);
    std::vector<uint8_t> thinM;
    out[GR_THIN] = static_cast<float>(thinMask(f, R, rT, thinM)) / inside;

    // rachaduras e furinhos: o que um fechamento de 1,5 voxel preencheria
    const float rc = 1.5f;
    std::vector<float> dOcc;
    detail::sqEdt(occ, R, dOcc);
    std::vector<uint8_t> notDil(N);
    for (size_t q = 0; q < N; ++q) notDil[q] = dOcc[q] > rc * rc;
    std::vector<float> dOut;
    detail::sqEdt(notDil, R, dOut);
    size_t cracks = 0;
    for (size_t q = 0; q < N; ++q) cracks += !occ[q] && dOut[q] > rc * rc;
    out[GR_CRACKS] = static_cast<float>(cracks) / inside;

    // peças da cena com caixas muito sobrepostas
    if (labels) {
        float lo[256][3], hi[256][3];
        int count[256] = {0};
        for (int l = 0; l < 256; ++l)
            for (int d = 0; d < 3; ++d) {
                lo[l][d] = 1e9f;
                hi[l][d] = -1e9f;
            }
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    size_t q = at(R, i, j, k);
                    if (!occ[q] || labels[q] == 0) continue;
                    int l = labels[q];
                    ++count[l];
                    int c[3] = {i, j, k};
                    for (int d = 0; d < 3; ++d) {
                        lo[l][d] = std::min(lo[l][d], static_cast<float>(c[d]));
                        hi[l][d] = std::max(hi[l][d], static_cast<float>(c[d]));
                    }
                }
        int pairs = 0;
        float worst = 0.f;
        for (int a = 1; a < 256; ++a) {
            if (count[a] < 0.005 * inside) continue;
            for (int b = a + 1; b < 256; ++b) {
                if (count[b] < 0.005 * inside) continue;
                float inter = 1.f, va = 1.f, vb = 1.f;
                for (int d = 0; d < 3; ++d) {
                    inter *= std::max(0.f, std::min(hi[a][d], hi[b][d]) - std::max(lo[a][d], lo[b][d]) + 1);
                    va *= hi[a][d] - lo[a][d] + 1;
                    vb *= hi[b][d] - lo[b][d] + 1;
                }
                float frac = inter / std::max(1.f, std::min(va, vb));
                worst = std::max(worst, frac);
                if (frac > 0.6f) ++pairs;
            }
        }
        out[GR_OVERLAP_PAIRS] = static_cast<float>(pairs);
        out[GR_MAX_OVERLAP] = worst;
    }
    return out;
}

// ───────────────────────── detalhes ─────────────────────────

std::string opDetail(float* f, const uint8_t* labels, int R, const float* p, int np) {
    auto P = [&](int i, float def) { return i < np ? p[i] : def; };
    const int type = std::min(6, std::max(0, static_cast<int>(P(0, 0))));
    const int region = std::min(6, std::max(0, static_cast<int>(P(1, 0))));
    const int want = std::min(64, std::max(1, static_cast<int>(P(2, 6))));
    const float h = 2.f / (R - 1);
    const float S = std::max(1.8f, P(3, 0.02f) / h);  // tamanho base em voxels (menor que isso não aparece)
    Rng rng{static_cast<uint32_t>(P(4, 1)) * 2654435761U + static_cast<uint32_t>(type) * 97U};
    const size_t N = static_cast<size_t>(R) * R * R;
    Field F{f, R};

    // peça alvo (a mais próxima do centro pedido)
    std::vector<uint8_t> partMap;
    int target = 0;
    const float cx = P(5, std::numeric_limits<float>::quiet_NaN());
    if (!std::isnan(cx)) {
        std::vector<float> info = segmentParts(f, labels, R, partMap);
        int K = info.empty() ? 0 : static_cast<int>(info[0]);
        float best = 1e9f;
        for (int l = 0; l < K; ++l) {
            const float* c = &info[1 + l * PART_INFO + PI_CENTER];
            float dx = c[0] - cx, dy = c[1] - P(6, 0), dz = c[2] - P(7, 0);
            float d = dx * dx + dy * dy + dz * dz;
            if (d < best) {
                best = d;
                target = l + 1;
            }
        }
        if (partMap.size() != N) target = 0;
    }

    // pontos candidatos: voxels da superfície da peça, na região pedida
    std::vector<int> cand;
    const int m = 3;
    for (int i = m; i < R - m; ++i)
        for (int j = m; j < R - m; ++j)
            for (int k = m; k < R - m; ++k) {
                size_t q = at(R, i, j, k);
                if (f[q] <= 0.f) continue;
                if (target && partMap[q] != target) continue;
                if (f[at(R, i + 1, j, k)] > 0.f && f[at(R, i - 1, j, k)] > 0.f && f[at(R, i, j + 1, k)] > 0.f &&
                    f[at(R, i, j - 1, k)] > 0.f && f[at(R, i, j, k + 1)] > 0.f && f[at(R, i, j, k - 1)] > 0.f)
                    continue;
                V3 pt{static_cast<float>(i), static_cast<float>(j), static_cast<float>(k)};
                if (region != RG_ALL && !inRegion(region, F.normal(pt))) continue;
                cand.push_back(static_cast<int>(q));
            }
    char buf[200];
    if (cand.empty()) {
        std::snprintf(buf, sizeof buf, "%s: sem superfície livre em %s", TYPE_NAMES[type], REGION_NAMES[region]);
        return buf;
    }
    auto pos = [&](int q) {
        int k = q % R, j = (q / R) % R, i = q / (R * R);
        return V3{static_cast<float>(i), static_cast<float>(j), static_cast<float>(k)};
    };

    float spacing;
    float flatExt;
    switch (type) {
        case DT_SCREWS: spacing = 3.2f * S; flatExt = 1.2f * S; break;
        case DT_PANELS: spacing = 7.5f * S; flatExt = 2.4f * S; break;
        case DT_GROOVES: spacing = 8.f * S; flatExt = 2.6f * S; break;
        case DT_PISTONS: spacing = 8.f * S; flatExt = 0.f; break;
        case DT_CABLES: spacing = 8.f * S; flatExt = 0.f; break;
        case DT_RELIEF: spacing = 7.f * S; flatExt = 2.6f * S; break;
        default: spacing = 4.f * S; flatExt = 1.3f * S; break;
    }

    // amostragem pelo ponto mais distante (espalha os detalhes) + teste de superfície plana
    std::vector<float> minD(cand.size(), std::numeric_limits<float>::max());
    size_t cur = hash32(static_cast<uint32_t>(P(4, 1)) + 7U) % cand.size();
    int placed = 0, attempts = 0;
    const float sp2 = spacing * spacing;
    while (placed < want && attempts < want * 5) {
        ++attempts;
        V3 c = pos(cand[cur]);
        for (size_t t = 0; t < cand.size(); ++t) {
            V3 d = pos(cand[t]) - c;
            minD[t] = std::min(minD[t], dot(d, d));
        }
        V3 sp = F.project(c);
        V3 n = F.normal(sp);
        V3 t1, t2;
        frame(n, t1, t2);
        if (type == DT_PISTONS || type == DT_CABLES) {
            // alterna horizontal/vertical para variar
            if (placed % 2 == 1) std::swap(t1, t2);
        }
        bool ok = true;
        if (flatExt > 0.f) {
            V3 offs[4] = {t1 * flatExt, t1 * -flatExt, t2 * flatExt, t2 * -flatExt};
            for (V3 o : offs) {
                V3 q = F.project(sp + o);
                if (dot(F.normal(q), n) < 0.72f || len(q - (sp + o)) > 0.6f * flatExt + 1.f) {
                    ok = false;
                    break;
                }
            }
        }
        float depthNeed = 0.f;
        switch (type) {
            case DT_PANELS: depthNeed = std::max(1.2f, 0.45f * S); break;
            case DT_GROOVES: depthNeed = std::max(1.3f, 0.4f * S); break;
            case DT_SOCKETS: depthNeed = std::max(1.5f, 1.2f * S); break;
            default: break;
        }
        // não fura paredes finas
        if (ok && depthNeed > 0.f && F.sample(sp - n * (depthNeed + 1.5f)) < 0.5f) ok = false;

        if (ok) {
            const float rv = rng.next();
            switch (type) {
                case DT_SCREWS: {
                    const float r = S, hgt = std::max(1.2f, 0.6f * r);
                    const bool slot = r >= 2.2f;
                    stamp(F, sp, n, t1, t2, r, hgt, [=](float u, float v) {
                        float d = hgt * dome(u, v, r);
                        if (slot && std::fabs(v) < std::max(0.5f, 0.18f * r) && u * u + v * v < 0.72f * r * r) d *= 0.35f;
                        return d;
                    });
                    break;
                }
                case DT_PANELS: {
                    const float hu = 2.2f * S * (0.8f + 0.4f * rv), hv = 1.6f * S * (0.8f + 0.4f * rng.next());
                    const float g = std::max(1.1f, 0.35f * S), dd = depthNeed;
                    const bool rivets = S >= 2.f;
                    const float rr = std::max(0.8f, 0.35f * S);
                    stamp(F, sp, n, t1, t2, std::max(hu, hv), dd, [=](float u, float v) {
                        float outer = box(u, v, hu, hv), inner = box(u, v, hu - g, hv - g);
                        float d = -dd * (outer - inner) + 0.3f * dd * inner;
                        if (rivets) {
                            for (int a = -1; a <= 1; a += 2)
                                for (int b = -1; b <= 1; b += 2)
                                    d += 0.6f * dome(u - a * (hu - 2.2f * g), v - b * (hv - 2.2f * g), rr);
                        }
                        return d;
                    });
                    break;
                }
                case DT_GROOVES: {
                    const float hu = 2.8f * S, hv = 2.2f * S;
                    const float spc = std::max(3.2f, 1.3f * S), gw = std::max(1.2f, 0.35f * S), dd = depthNeed;
                    stamp(F, sp, n, t1, t2, std::max(hu, hv), dd, [=](float u, float v) {
                        float m = std::fmod(v + 1000.f * spc, spc) - 0.5f * spc;
                        return -dd * soft(0.5f * gw, m) * box(u, v, hu, hv);
                    });
                    break;
                }
                case DT_RELIEF: {
                    const float hw = 2.8f * S, spc = std::max(3.8f, 1.4f * S);
                    const float rb = std::max(1.5f, 0.5f * S), hb = std::max(1.4f, 0.4f * S);
                    stamp(F, sp, n, t1, t2, hw, hb, [=](float u, float v) {
                        float cu = std::fmod(u + 1000.f * spc, spc) - 0.5f * spc;
                        float cv = std::fmod(v + 1000.f * spc, spc) - 0.5f * spc;
                        return hb * dome(cu, cv, rb) * box(u, v, hw, hw);
                    });
                    break;
                }
                case DT_SOCKETS: {
                    const float hu = std::max(1.2f, 1.1f * S), hv = std::max(1.0f, 0.7f * S), dd = depthNeed;
                    stamp(F, sp, n, t1, t2, std::max(hu, hv), dd, [=](float u, float v) { return -dd * box(u, v, hu, hv); });
                    break;
                }
                case DT_PISTONS: {
                    const float r1 = std::max(1.6f, 0.55f * S), r2 = std::max(1.15f, 0.32f * S);
                    const float L = std::min(R / 4.f, 5.f * S * (0.9f + 0.2f * rv));
                    V3 s0 = F.project(sp - t1 * (0.5f * L)), s1 = F.project(sp + t1 * (0.5f * L));
                    V3 e0 = s0 + F.normal(s0) * (0.8f * r1), e1 = s1 + F.normal(s1) * (0.8f * r1);  // meio embutido: sem frestas
                    V3 mid = e0 + (e1 - e0) * 0.58f;
                    capsule(F, e0, mid, r1);
                    capsule(F, mid - (e1 - e0) * 0.08f, e1, r2);
                    capsule(F, s0 - F.normal(s0) * 0.8f, e0, r1 * 0.9f);
                    capsule(F, s1 - F.normal(s1) * 0.8f, e1, r2 * 1.4f);
                    break;
                }
                case DT_CABLES: {
                    const float rc = std::max(1.15f, 0.28f * S);
                    const float Lc = std::min(R / 3.f, 8.f * S * (0.8f + 0.4f * rv));
                    // ponta B: candidato com a distância mais perto de Lc e normal parecida
                    size_t bestB = cur;
                    float bestScore = 1e9f;
                    for (int s = 0; s < 2000; ++s) {
                        size_t t = hash32(static_cast<uint32_t>(s * 31 + attempts * 7919)) % cand.size();
                        V3 b = pos(cand[t]);
                        float dl = std::fabs(len(b - c) - Lc);
                        float nd = dot(F.normal(b), n);
                        float score = dl + (nd < 0.2f ? 1e3f : (1.f - nd) * 4.f);
                        if (score < bestScore) {
                            bestScore = score;
                            bestB = t;
                        }
                    }
                    V3 a = sp, b = F.project(pos(cand[bestB]));
                    float dist = len(b - a);
                    if (dist < 2.f * S) {
                        ok = false;
                        break;
                    }
                    int K = std::max(4, static_cast<int>(dist / 1.5f));
                    const float arch = 0.f;  // encostado na superfície (frestas finas deixam a malha com defeitos)
                    V3 prev{};
                    for (int s = 0; s <= K; ++s) {
                        float t = static_cast<float>(s) / K;
                        V3 q = F.project(a + (b - a) * t);
                        V3 c2 = q + F.normal(q) * (0.7f * rc + arch * std::sin(3.14159265f * t));
                        if (s > 0) capsule(F, prev, c2, rc);
                        prev = c2;
                    }
                    capsule(F, a - n * 0.6f, a + n * (rc + 0.6f), rc * 1.7f);
                    V3 nb = F.normal(b);
                    capsule(F, b - nb * 0.6f, b + nb * (rc + 0.6f), rc * 1.7f);
                    break;
                }
                default: break;
            }
            if (ok) ++placed;
        }
        // próximo: o candidato mais longe dos já usados
        size_t nxt = 0;
        float far = -1.f;
        for (size_t t = 0; t < cand.size(); ++t)
            if (minD[t] > far) {
                far = minD[t];
                nxt = t;
            }
        if (far < sp2) break;
        cur = nxt;
    }
    std::snprintf(buf, sizeof buf, "%s: %d de %d em %s%s", TYPE_NAMES[type], placed, want, REGION_NAMES[region],
                  target ? " (peça escolhida)" : "");
    return buf;
}

// ───────────────────────── atlas de textura ─────────────────────────

bool textureAtlas(const float* pos, int V, const int32_t* idx, int T, int size, Atlas& out) {
    if (T <= 0 || size < 16) return false;
    const int cells = (T + 1) / 2;
    const int g = static_cast<int>(std::ceil(std::sqrt(static_cast<double>(cells))));
    const int s = size / g;
    if (s < 4) return false;
    out.size = size;
    out.cell = s;
    out.uv.assign(static_cast<size_t>(T) * 6, 0.f);
    out.points.clear();
    out.pixels.clear();
    const size_t used = static_cast<size_t>(T) * s * s / 2 + static_cast<size_t>(s) * s;
    out.points.reserve(used * 3);
    out.pixels.reserve(used);
    const float inv = 1.f / size;
    for (int c = 0; c < cells; ++c) {
        const int cx = (c % g) * s, cy = (c / g) * s;
        for (int half = 0; half < 2; ++half) {
            const int t = 2 * c + half;
            if (t >= T) break;
            // cantos do triângulo no atlas (pixels; centros dos texels em +0,5)
            float u[3], v[3];
            if (half == 0) {
                u[0] = cx + 0.5f;     v[0] = cy + 0.5f;
                u[1] = cx + s - 2.5f; v[1] = cy + 0.5f;
                u[2] = cx + 0.5f;     v[2] = cy + s - 2.5f;
            } else {
                u[0] = cx + s - 0.5f; v[0] = cy + s - 0.5f;
                u[1] = cx + 2.5f;     v[1] = cy + s - 0.5f;
                u[2] = cx + s - 0.5f; v[2] = cy + 2.5f;
            }
            for (int k = 0; k < 3; ++k) {
                out.uv[6 * t + 2 * k] = u[k] * inv;
                out.uv[6 * t + 2 * k + 1] = v[k] * inv;
            }
            const int32_t a = idx[3 * t], b = idx[3 * t + 1], cc = idx[3 * t + 2];
            if (a < 0 || b < 0 || cc < 0 || a >= V || b >= V || cc >= V) continue;
            const float* P0 = pos + 3 * a;
            const float* P1 = pos + 3 * b;
            const float* P2 = pos + 3 * cc;
            const float det = (u[1] - u[0]) * (v[2] - v[0]) - (u[2] - u[0]) * (v[1] - v[0]);
            if (std::fabs(det) < 1e-6f) continue;
            for (int j = 0; j < s; ++j)
                for (int i = 0; i < s; ++i) {
                    const bool mine = half == 0 ? (i + j <= s - 1) : (i + j >= s);
                    if (!mine) continue;
                    const float px = cx + i + 0.5f, py = cy + j + 0.5f;
                    float b1 = ((px - u[0]) * (v[2] - v[0]) - (u[2] - u[0]) * (py - v[0])) / det;
                    float b2 = ((u[1] - u[0]) * (py - v[0]) - (px - u[0]) * (v[1] - v[0])) / det;
                    b1 = std::max(0.f, b1);
                    b2 = std::max(0.f, b2);
                    float sum = b1 + b2;
                    if (sum > 1.f) {
                        b1 /= sum;
                        b2 /= sum;
                    }
                    const float b0 = 1.f - b1 - b2;
                    for (int d = 0; d < 3; ++d) out.points.push_back(b0 * P0[d] + b1 * P1[d] + b2 * P2[d]);
                    out.pixels.push_back((cy + j) * size + (cx + i));
                }
        }
    }
    return true;
}

}  // namespace p3d
