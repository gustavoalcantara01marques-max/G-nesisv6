#include "volume.h"
#include "refine.h"
#include "tools.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <limits>
#include <thread>
#include <vector>

namespace p3d {
namespace {

constexpr float OUT = -8.f;  // valor "bem fora" do objeto
constexpr float CLAMP = 8.f;
constexpr double INF = 1e20;

template <class F>
void parallelFor(int n, F&& fn) {
    unsigned hc = std::thread::hardware_concurrency();
    int T = static_cast<int>(std::max(1u, std::min(8u, hc == 0 ? 4u : hc)));
    if (n < 2 || T == 1) {
        for (int i = 0; i < n; ++i) fn(i);
        return;
    }
    std::atomic<int> next{0};
    std::vector<std::thread> th;
    for (int t = 0; t < T; ++t)
        th.emplace_back([&] {
            for (int i; (i = next.fetch_add(1)) < n;) fn(i);
        });
    for (auto& x : th) x.join();
}

inline size_t at(int R, int i, int j, int k) { return (static_cast<size_t>(i) * R + j) * R + k; }

inline float cl(float v) { return std::max(-CLAMP, std::min(CLAMP, v)); }

// Transformada de distancia 1D (Felzenszwalb): d[q] = min_p (q - p)^2 + f[p]
void edt1d(const double* f, double* d, int n, int* v, double* z) {
    int k = -1;
    for (int q = 0; q < n; ++q) {
        if (f[q] >= INF) continue;
        if (k < 0) {
            k = 0;
            v[0] = q;
            z[0] = -INF;
            z[1] = INF;
            continue;
        }
        double s;
        while (true) {
            const int p = v[k];
            s = ((f[q] + double(q) * q) - (f[p] + double(p) * p)) / (2.0 * (q - p));
            if (s <= z[k]) {
                --k;  // z[0] = -INF, entao k nunca fica negativo aqui
                continue;
            }
            break;
        }
        ++k;
        v[k] = q;
        z[k] = s;
        z[k + 1] = INF;
    }
    if (k < 0) {
        for (int q = 0; q < n; ++q) d[q] = INF;
        return;
    }
    int j = 0;
    for (int q = 0; q < n; ++q) {
        while (z[j + 1] < q) ++j;
        const double dq = q - v[j];
        d[q] = dq * dq + f[v[j]];
    }
}

// Distancia ao quadrado (voxels) ate o conjunto "feature".
void sqEdt(const std::vector<uint8_t>& feature, int R, std::vector<float>& out) {
    const size_t N = static_cast<size_t>(R) * R * R;
    out.assign(N, 0.f);
    for (size_t q = 0; q < N; ++q) out[q] = feature[q] ? 0.f : static_cast<float>(INF);
    // 3 passadas, uma por eixo
    for (int axis = 2; axis >= 0; --axis) {
        parallelFor(R, [&](int a) {
            std::vector<double> f(R), d(R), z(R + 1);
            std::vector<int> v(R);
            for (int b = 0; b < R; ++b) {
                for (int c = 0; c < R; ++c) {
                    size_t idx = 0;
                    switch (axis) {
                        case 2: idx = at(R, a, b, 0) + c; break;
                        case 1: idx = at(R, a, c, b); break;
                        default: idx = at(R, c, a, b); break;
                    }
                    const float x = out[idx];
                    f[c] = x >= 1e19f ? INF : x;
                }
                edt1d(f.data(), d.data(), R, v.data(), z.data());
                for (int c = 0; c < R; ++c) {
                    size_t idx = 0;
                    switch (axis) {
                        case 2: idx = at(R, a, b, 0) + c; break;
                        case 1: idx = at(R, a, c, b); break;
                        default: idx = at(R, c, a, b); break;
                    }
                    out[idx] = d[c] >= INF ? static_cast<float>(INF) : static_cast<float>(d[c]);
                }
            }
        });
    }
}

// Componentes conexas (vizinhanca 6) de mask. Retorna rotulo por voxel (-1 = fora) e tamanhos.
std::vector<int> components(const std::vector<uint8_t>& mask, int R, std::vector<int>& sizes) {
    const size_t N = mask.size();
    std::vector<int> lab(N, -1);
    sizes.clear();
    std::vector<size_t> stack;
    for (size_t s = 0; s < N; ++s) {
        if (!mask[s] || lab[s] >= 0) continue;
        const int id = static_cast<int>(sizes.size());
        int count = 0;
        lab[s] = id;
        stack.push_back(s);
        while (!stack.empty()) {
            const size_t q = stack.back();
            stack.pop_back();
            ++count;
            const int k = static_cast<int>(q % R);
            const int j = static_cast<int>((q / R) % R);
            const int i = static_cast<int>(q / (static_cast<size_t>(R) * R));
            const int nb[6][3] = {{i - 1, j, k}, {i + 1, j, k}, {i, j - 1, k}, {i, j + 1, k}, {i, j, k - 1}, {i, j, k + 1}};
            for (auto& n : nb) {
                if (n[0] < 0 || n[1] < 0 || n[2] < 0 || n[0] >= R || n[1] >= R || n[2] >= R) continue;
                const size_t w = at(R, n[0], n[1], n[2]);
                if (mask[w] && lab[w] < 0) {
                    lab[w] = id;
                    stack.push_back(w);
                }
            }
        }
        sizes.push_back(count);
    }
    return lab;
}

std::vector<uint8_t> occupancy(const float* f, size_t N) {
    std::vector<uint8_t> a(N);
    for (size_t q = 0; q < N; ++q) a[q] = f[q] > 0.f;
    return a;
}

// Vazios do lado de fora (alcancaveis pela borda). Retorna mascara "fora".
std::vector<uint8_t> outsideReach(const std::vector<uint8_t>& occ, int R) {
    const size_t N = occ.size();
    std::vector<uint8_t> out(N, 0);
    std::vector<size_t> stack;
    auto push = [&](int i, int j, int k) {
        const size_t q = at(R, i, j, k);
        if (!occ[q] && !out[q]) {
            out[q] = 1;
            stack.push_back(q);
        }
    };
    for (int a = 0; a < R; ++a)
        for (int b = 0; b < R; ++b) {
            push(0, a, b); push(R - 1, a, b);
            push(a, 0, b); push(a, R - 1, b);
            push(a, b, 0); push(a, b, R - 1);
        }
    while (!stack.empty()) {
        const size_t q = stack.back();
        stack.pop_back();
        const int k = static_cast<int>(q % R);
        const int j = static_cast<int>((q / R) % R);
        const int i = static_cast<int>(q / (static_cast<size_t>(R) * R));
        if (i > 0) push(i - 1, j, k);
        if (i < R - 1) push(i + 1, j, k);
        if (j > 0) push(i, j - 1, k);
        if (j < R - 1) push(i, j + 1, k);
        if (k > 0) push(i, j, k - 1);
        if (k < R - 1) push(i, j, k + 1);
    }
    return out;
}

void sdfFromField(const float* f, int R, float offset, std::vector<float>& sdf) {
    // conjunto = f + offset > 0
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<uint8_t> in(N), outF(N);
    for (size_t q = 0; q < N; ++q) {
        in[q] = f[q] + offset > 0.f;
        outF[q] = !in[q];
    }
    std::vector<float> dIn, dOut;
    sqEdt(outF, R, dIn);  // dentro: distancia ate o lado de fora
    sqEdt(in, R, dOut);   // fora: distancia ate o objeto
    sdf.resize(N);
    const float big = static_cast<float>(R);
    for (size_t q = 0; q < N; ++q) {
        if (in[q]) sdf[q] = dIn[q] >= 1e19f ? big : std::sqrt(dIn[q]) - 0.5f;
        else sdf[q] = dOut[q] >= 1e19f ? -big : -(std::sqrt(dOut[q]) - 0.5f);
    }
}

// Indice do eixo: retorna (u, v) = os outros dois eixos
void otherAxes(int a, int& u, int& v) {
    u = a == 0 ? 1 : 0;
    v = a == 2 ? 1 : 2;
}

inline size_t atAxis(int R, int a, int h, int u, int v, int iu, int iv) {
    int c[3];
    c[a] = h;
    c[u] = iu;
    c[v] = iv;
    return at(R, c[0], c[1], c[2]);
}

// Centro do maior circulo inscrito na "pegada" do objeto vista ao longo do eixo a.
bool footprintCenter(const std::vector<uint8_t>& occ, int R, int a, int& cu, int& cv, float& inscribed) {
    int u, v;
    otherAxes(a, u, v);
    std::vector<uint8_t> fp(static_cast<size_t>(R) * R, 0);
    bool any = false;
    for (int h = 0; h < R; ++h)
        for (int iu = 0; iu < R; ++iu)
            for (int iv = 0; iv < R; ++iv)
                if (occ[atAxis(R, a, h, u, v, iu, iv)]) { fp[static_cast<size_t>(iu) * R + iv] = 1; any = true; }
    if (!any) return false;
    // preenche buracos da pegada (o interior de uma caneca conta como "dentro")
    std::vector<uint8_t> outside(fp.size(), 0);
    std::vector<int> st;
    auto push = [&](int x, int y) {
        const size_t q = static_cast<size_t>(x) * R + y;
        if (!fp[q] && !outside[q]) { outside[q] = 1; st.push_back(static_cast<int>(q)); }
    };
    for (int t = 0; t < R; ++t) { push(0, t); push(R - 1, t); push(t, 0); push(t, R - 1); }
    while (!st.empty()) {
        const int q = st.back();
        st.pop_back();
        const int x = q / R, y = q % R;
        if (x > 0) push(x - 1, y);
        if (x < R - 1) push(x + 1, y);
        if (y > 0) push(x, y - 1);
        if (y < R - 1) push(x, y + 1);
    }
    // distancia 2D ate o lado de fora
    std::vector<double> g(fp.size());
    for (size_t q = 0; q < fp.size(); ++q) g[q] = outside[q] ? 0.0 : INF;
    std::vector<double> f(R), d(R), z(R + 1);
    std::vector<int> vv(R);
    for (int x = 0; x < R; ++x) {
        for (int y = 0; y < R; ++y) f[y] = g[static_cast<size_t>(x) * R + y];
        edt1d(f.data(), d.data(), R, vv.data(), z.data());
        for (int y = 0; y < R; ++y) g[static_cast<size_t>(x) * R + y] = d[y];
    }
    for (int y = 0; y < R; ++y) {
        for (int x = 0; x < R; ++x) f[x] = g[static_cast<size_t>(x) * R + y];
        edt1d(f.data(), d.data(), R, vv.data(), z.data());
        for (int x = 0; x < R; ++x) g[static_cast<size_t>(x) * R + y] = d[x];
    }
    double best = -1;
    for (int x = 0; x < R; ++x)
        for (int y = 0; y < R; ++y) {
            const double val = g[static_cast<size_t>(x) * R + y];
            if (val < INF && val > best) { best = val; cu = x; cv = y; }
        }
    inscribed = static_cast<float>(std::sqrt(std::max(0.0, best)));
    return best > 0;
}

// Voxels a ate "steps" passos (vizinhanca 6) da mascara
std::vector<uint8_t> dilate(const std::vector<uint8_t>& m, int R, int steps) {
    std::vector<uint8_t> cur = m, nxt;
    for (int s = 0; s < steps; ++s) {
        nxt = cur;
        parallelFor(R, [&](int i) {
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    const size_t q = at(R, i, j, k);
                    if (cur[q]) continue;
                    if ((i > 0 && cur[at(R, i - 1, j, k)]) || (i < R - 1 && cur[at(R, i + 1, j, k)]) ||
                        (j > 0 && cur[at(R, i, j - 1, k)]) || (j < R - 1 && cur[at(R, i, j + 1, k)]) ||
                        (k > 0 && cur[q - 1]) || (k < R - 1 && cur[q + 1]))
                        nxt[q] = 1;
                }
        });
        cur.swap(nxt);
    }
    return cur;
}

std::string fmt(const char* f, double a = 0, double b = 0, double c = 0) {
    char buf[256];
    std::snprintf(buf, sizeof(buf), f, a, b, c);
    return buf;
}

// ───────────────────────── operacoes ─────────────────────────

std::string opKeep(float* f, int R, float minFrac, bool onlyLargest) {
    const size_t N = static_cast<size_t>(R) * R * R;
    auto occ = occupancy(f, N);
    std::vector<int> sizes;
    auto lab = components(occ, R, sizes);
    if (sizes.empty()) return "nada para limpar";
    long long total = 0;
    int best = 0;
    for (size_t c = 0; c < sizes.size(); ++c) {
        total += sizes[c];
        if (sizes[c] > sizes[best]) best = static_cast<int>(c);
    }
    std::vector<uint8_t> keep(sizes.size(), 0);
    int removed = 0;
    for (size_t c = 0; c < sizes.size(); ++c) {
        keep[c] = onlyLargest ? (static_cast<int>(c) == best) : (sizes[c] >= minFrac * total);
        if (!keep[c]) ++removed;
    }
    for (size_t q = 0; q < N; ++q)
        if (lab[q] >= 0 && !keep[lab[q]]) f[q] = std::min(f[q], -1.f);
    return fmt("%.0f peças soltas removidas", removed);
}

std::string opFillVoids(float* f, int R) {
    const size_t N = static_cast<size_t>(R) * R * R;
    auto occ = occupancy(f, N);
    auto out = outsideReach(occ, R);
    long long n = 0;
    for (size_t q = 0; q < N; ++q)
        if (!occ[q] && !out[q]) { f[q] = 1.f; ++n; }
    return fmt("%.0f voxels de bolhas internas preenchidos", static_cast<double>(n));
}

std::string opClose(float* f, int R, float rv) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<float> s1, s2;
    sdfFromField(f, R, 0.f, s1);
    sdfFromField(s1.data(), R, rv, s2);  // distancia do conjunto dilatado
    long long added = 0;
    for (size_t q = 0; q < N; ++q) {
        const float c = s2[q] - rv;
        if (c > f[q]) {
            if (f[q] <= 0 && c > 0) ++added;
            f[q] = cl(c);
        }
    }
    return fmt("fechamento r=%.1f voxels: %.0f voxels adicionados", rv, static_cast<double>(added));
}

std::string opOpen(float* f, int R, float rv) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<float> s1, s2;
    sdfFromField(f, R, 0.f, s1);
    sdfFromField(s1.data(), R, -rv, s2);  // distancia do conjunto erodido
    long long removed = 0;
    for (size_t q = 0; q < N; ++q) {
        const float o = s2[q] + rv;
        if (o < f[q]) {
            if (f[q] > 0 && o <= 0) ++removed;
            f[q] = cl(o);
        }
    }
    return fmt("abertura r=%.1f voxels: %.0f voxels removidos", rv, static_cast<double>(removed));
}

std::string opSmooth(float* f, int R, int iters) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<float> tmp(N);
    iters = std::max(1, std::min(iters, 10));
    for (int it = 0; it < iters; ++it) {
        for (int axis = 0; axis < 3; ++axis) {
            parallelFor(R, [&](int i) {
                for (int j = 0; j < R; ++j)
                    for (int k = 0; k < R; ++k) {
                        int c[3] = {i, j, k};
                        const size_t q = at(R, i, j, k);
                        int lo[3] = {i, j, k}, hi[3] = {i, j, k};
                        lo[axis] = std::max(0, c[axis] - 1);
                        hi[axis] = std::min(R - 1, c[axis] + 1);
                        tmp[q] = 0.25f * f[at(R, lo[0], lo[1], lo[2])] + 0.5f * f[q] + 0.25f * f[at(R, hi[0], hi[1], hi[2])];
                    }
            });
            std::copy(tmp.begin(), tmp.end(), f);
        }
    }
    return fmt("campo suavizado (%.0f iterações)", iters);
}

std::string opRevolve(float* f, int R, int a, bool keepDetails) {
    const size_t N = static_cast<size_t>(R) * R * R;
    a = std::max(0, std::min(2, a));
    auto occ = occupancy(f, N);
    int cu = R / 2, cv = R / 2;
    float inscribed = 0;
    if (!footprintCenter(occ, R, a, cu, cv, inscribed)) return "revolução: objeto vazio";
    int u, v;
    otherAxes(a, u, v);
    const float maxr = std::sqrt(2.f) * R;
    const int nR = static_cast<int>(maxr) + 3;
    // agrupa por (raio arredondado, altura) e tira a mediana: robusto a alca e cantos
    std::vector<int> count(static_cast<size_t>(nR) * R, 0);
    auto bin = [&](int h, int iu, int iv) {
        const float du = static_cast<float>(iu - cu), dv = static_cast<float>(iv - cv);
        const int rb = static_cast<int>(std::sqrt(du * du + dv * dv) + 0.5f);
        return static_cast<size_t>(rb) * R + h;
    };
    for (int h = 0; h < R; ++h)
        for (int iu = 0; iu < R; ++iu)
            for (int iv = 0; iv < R; ++iv) count[bin(h, iu, iv)]++;
    std::vector<size_t> offs(count.size() + 1, 0);
    for (size_t b = 0; b < count.size(); ++b) offs[b + 1] = offs[b] + count[b];
    std::vector<float> vals(N);
    std::vector<size_t> fill(offs.begin(), offs.end() - 1);
    for (int h = 0; h < R; ++h)
        for (int iu = 0; iu < R; ++iu)
            for (int iv = 0; iv < R; ++iv) vals[fill[bin(h, iu, iv)]++] = f[atAxis(R, a, h, u, v, iu, iv)];
    std::vector<float> med(count.size(), OUT);
    parallelFor(nR, [&](int rb) {
        for (int h = 0; h < R; ++h) {
            const size_t b = static_cast<size_t>(rb) * R + h;
            if (count[b] == 0) continue;
            float* s = vals.data() + offs[b];
            std::nth_element(s, s + count[b] / 2, s + count[b]);
            med[b] = s[count[b] / 2];
        }
    });
    std::vector<float> g(N);
    float bodyR = 0;
    int hmin = R, hmax = -1;
    for (int h = 0; h < R; ++h)
        for (int iu = 0; iu < R; ++iu)
            for (int iv = 0; iv < R; ++iv) {
                const float du = static_cast<float>(iu - cu), dv = static_cast<float>(iv - cv);
                const float r = std::sqrt(du * du + dv * dv);
                const int r0 = static_cast<int>(r);
                const float t = r - r0;
                const float m0 = med[static_cast<size_t>(r0) * R + h];
                const float m1 = r0 + 1 < nR ? med[static_cast<size_t>(r0 + 1) * R + h] : OUT;
                const float val = m0 * (1 - t) + m1 * t;
                g[atAxis(R, a, h, u, v, iu, iv)] = val;
                if (val > 0) {
                    bodyR = std::max(bodyR, r);
                    hmin = std::min(hmin, h);
                    hmax = std::max(hmax, h);
                }
            }
    int keptDetails = 0;
    if (keepDetails && hmax >= hmin) {
        // detalhes = o que sobrou fora do corpo de revolucao (alca, bico...)
        std::vector<uint8_t> body(N);
        for (size_t q = 0; q < N; ++q) body[q] = g[q] > 0;
        auto bodyD = dilate(body, R, 2);
        std::vector<uint8_t> det(N);
        long long total = 0;
        for (size_t q = 0; q < N; ++q) {
            det[q] = occ[q] && !bodyD[q];
            total += occ[q];
        }
        std::vector<int> sizes;
        auto lab = components(det, R, sizes);
        std::vector<float> cmaxR(sizes.size(), 0.f);
        std::vector<int> chmin(sizes.size(), R), chmax(sizes.size(), -1);
        for (int h = 0; h < R; ++h)
            for (int iu = 0; iu < R; ++iu)
                for (int iv = 0; iv < R; ++iv) {
                    const int c = lab[atAxis(R, a, h, u, v, iu, iv)];
                    if (c < 0) continue;
                    const float du = static_cast<float>(iu - cu), dv = static_cast<float>(iv - cv);
                    cmaxR[c] = std::max(cmaxR[c], std::sqrt(du * du + dv * dv));
                    chmin[c] = std::min(chmin[c], h);
                    chmax[c] = std::max(chmax[c], h);
                }
        std::vector<uint8_t> keepMask(N, 0);
        const int bodyH = hmax - hmin + 1;
        for (size_t c = 0; c < sizes.size(); ++c) {
            const bool bigEnough = sizes[c] > std::max<long long>(30, total / 500);
            const bool sticksOut = cmaxR[c] > 1.35f * bodyR;
            const bool partial = (chmax[c] - chmin[c] + 1) < 0.8f * bodyH;
            if (bigEnough && (sticksOut || partial)) {
                ++keptDetails;
                for (size_t q = 0; q < N; ++q)
                    if (lab[q] == static_cast<int>(c)) keepMask[q] = 1;
            }
        }
        if (keptDetails > 0) {
            auto km = dilate(keepMask, R, 2);
            for (size_t q = 0; q < N; ++q)
                if (km[q]) g[q] = std::max(g[q], f[q]);
        }
    }
    std::copy(g.begin(), g.end(), f);
    const float h = 2.f / (R - 1);
    char buf[200];
    std::snprintf(buf, sizeof(buf), "revolução no eixo %c: centro (%.2f, %.2f), raio %.2f, %d detalhe(s) preservado(s)",
                  "xyz"[a], -1.f + cu * h, -1.f + cv * h, bodyR * h, keptDetails);
    return buf;
}

std::string opMirror(float* f, int R, int a, float planeScene, int mode) {
    const size_t N = static_cast<size_t>(R) * R * R;
    a = std::max(0, std::min(2, a));
    float c;
    if (std::isnan(planeScene)) {
        double s = 0, n = 0;
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k)
                    if (f[at(R, i, j, k)] > 0) { s += (a == 0 ? i : a == 1 ? j : k); n += 1; }
        if (n == 0) return "espelhar: objeto vazio";
        c = static_cast<float>(s / n);
    } else {
        c = (planeScene + 1.f) * (R - 1) / 2.f;
    }
    std::vector<float> g(N);
    parallelFor(R, [&](int i) {
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                int idx[3] = {i, j, k};
                const float xm = 2 * c - idx[a];
                float fm = OUT;
                if (xm >= 0 && xm <= R - 1) {
                    const int x0 = std::min(static_cast<int>(xm), R - 2);
                    const float t = xm - x0;
                    int p0[3] = {i, j, k}, p1[3] = {i, j, k};
                    p0[a] = x0;
                    p1[a] = x0 + 1;
                    fm = f[at(R, p0[0], p0[1], p0[2])] * (1 - t) + f[at(R, p1[0], p1[1], p1[2])] * t;
                }
                const size_t q = at(R, i, j, k);
                g[q] = mode == 1 ? std::max(f[q], fm) : 0.5f * (f[q] + fm);
            }
    });
    std::copy(g.begin(), g.end(), f);
    return std::string("espelhado no eixo ") + "xyz"[a] + fmt(" em %.2f", -1.0 + c * 2.0 / (R - 1)) +
           (mode == 1 ? " (união)" : " (média)");
}

std::string opHollow(float* f, int R, float tv, int side) {
    const size_t N = static_cast<size_t>(R) * R * R;
    tv = std::max(1.5f, tv);
    std::vector<float> sdf;
    sdfFromField(f, R, 0.f, sdf);
    std::vector<float> c(N);
    long long cav = 0;
    for (size_t q = 0; q < N; ++q) {
        c[q] = sdf[q] - tv;
        if (c[q] > 0) ++cav;
    }
    if (cav == 0) return fmt("oco: paredes já são mais finas que %.1f voxels, nada a fazer", tv);
    if (side >= 0 && side <= 5) {
        const int a = side / 2;
        const int dir = side % 2 == 0 ? 1 : -1;
        int u, v;
        otherAxes(a, u, v);
        for (int iu = 0; iu < R; ++iu)
            for (int iv = 0; iv < R; ++iv) {
                float run = -1e30f;
                for (int s = 0; s < R; ++s) {
                    const int h = dir > 0 ? s : R - 1 - s;
                    const size_t q = atAxis(R, a, h, u, v, iu, iv);
                    run = std::max(run, c[q]);
                    c[q] = run;
                }
            }
    }
    for (size_t q = 0; q < N; ++q) f[q] = std::min(f[q], cl(-c[q]));
    static const char* sides[] = {"+x", "-x", "+y (topo)", "-y (base)", "+z", "-z"};
    std::string s = fmt("oco com parede de %.1f voxels, %.0f voxels de cavidade", tv, static_cast<double>(cav));
    if (side >= 0 && side <= 5) s += std::string(", aberto em ") + sides[side];
    return s;
}

// ── formas geometricas (distancias assinadas, negativas dentro) ──
float sdShape(int shape, float x, float y, float z, const float* s) {
    switch (shape) {
        case SH_SPHERE: return std::sqrt(x * x + y * y + z * z) - s[0];
        case SH_ELLIPSOID: {
            const float a = std::max(s[0], 1e-4f), b = std::max(s[1], 1e-4f), c = std::max(s[2], 1e-4f);
            const float k = std::sqrt((x / a) * (x / a) + (y / b) * (y / b) + (z / c) * (z / c));
            return (k - 1.f) * std::min({a, b, c});
        }
        case SH_BOX: {
            const float qx = std::fabs(x) - s[0], qy = std::fabs(y) - s[1], qz = std::fabs(z) - s[2];
            const float ox = std::max(qx, 0.f), oy = std::max(qy, 0.f), oz = std::max(qz, 0.f);
            return std::sqrt(ox * ox + oy * oy + oz * oz) + std::min(std::max({qx, qy, qz}), 0.f);
        }
        case SH_CYLINDER: {
            const float dx = std::sqrt(x * x + z * z) - s[0], dy = std::fabs(y) - s[1];
            const float ox = std::max(dx, 0.f), oy = std::max(dy, 0.f);
            return std::min(std::max(dx, dy), 0.f) + std::sqrt(ox * ox + oy * oy);
        }
        case SH_CAPSULE: {
            const float yy = y - std::max(-s[1], std::min(y, s[1]));
            return std::sqrt(x * x + yy * yy + z * z) - s[0];
        }
        case SH_TORUS: {
            const float qx = std::sqrt(x * x + z * z) - s[0];
            return std::sqrt(qx * qx + y * y) - s[1];
        }
        case SH_CONE: {  // tronco de cone: raio s[0] embaixo, s[2] em cima, meia altura s[1]
            const float h = std::max(s[1], 1e-4f), r1 = s[0], r2 = s[2];
            const float qx = std::sqrt(x * x + z * z), qy = y;
            const float k1x = r2, k1y = h, k2x = r2 - r1, k2y = 2.f * h;
            const float cax = qx - std::min(qx, qy < 0 ? r1 : r2), cay = std::fabs(qy) - h;
            const float dk = k2x * k2x + k2y * k2y;
            const float t = std::max(0.f, std::min(1.f, ((k1x - qx) * k2x + (k1y - qy) * k2y) / dk));
            const float cbx = qx - k1x + k2x * t, cby = qy - k1y + k2y * t;
            const float sg = (cbx < 0 && cay < 0) ? -1.f : 1.f;
            return sg * std::sqrt(std::min(cax * cax + cay * cay, cbx * cbx + cby * cby));
        }
        default: return 1e9f;
    }
}

void rotationMatrix(const float* deg, float* m) {
    const float d2r = 3.14159265f / 180.f;
    const float cx = std::cos(deg[0] * d2r), sx = std::sin(deg[0] * d2r);
    const float cy = std::cos(deg[1] * d2r), sy = std::sin(deg[1] * d2r);
    const float cz = std::cos(deg[2] * d2r), sz = std::sin(deg[2] * d2r);
    // R = Rz * Ry * Rx
    m[0] = cz * cy; m[1] = cz * sy * sx - sz * cx; m[2] = cz * sy * cx + sz * sx;
    m[3] = sz * cy; m[4] = sz * sy * sx + cz * cx; m[5] = sz * sy * cx - cz * sx;
    m[6] = -sy;     m[7] = cy * sx;                m[8] = cy * cx;
}

std::string opPrimitive(float* f, uint8_t* labels, int R, const float* p, int np) {
    if (np < 11) return "forma: parâmetros insuficientes";
    const int shape = static_cast<int>(p[0]);
    const int op = static_cast<int>(p[1]);
    const float* c = p + 2;
    const float* s = p + 5;
    float rm[9];
    rotationMatrix(p + 8, rm);
    const uint8_t lab = np > 11 ? static_cast<uint8_t>(std::max(0.f, std::min(255.f, p[11]))) : 0;
    const float h = 2.f / (R - 1);
    std::atomic<long long> changed{0};
    parallelFor(R, [&](int i) {
        long long local = 0;
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const float wx = -1.f + i * h - c[0], wy = -1.f + j * h - c[1], wz = -1.f + k * h - c[2];
                // local = R^T * (p - c)
                const float lx = rm[0] * wx + rm[3] * wy + rm[6] * wz;
                const float ly = rm[1] * wx + rm[4] * wy + rm[7] * wz;
                const float lz = rm[2] * wx + rm[5] * wy + rm[8] * wz;
                const float sv = cl(-sdShape(shape, lx, ly, lz, s) / h);
                const size_t q = at(R, i, j, k);
                const bool wasIn = f[q] > 0;
                if (op == 0) {
                    if (sv > f[q]) {
                        f[q] = sv;
                        if (labels && sv > 0) labels[q] = lab;
                    }
                } else if (op == 1) {
                    f[q] = std::min(f[q], -sv);
                } else {
                    f[q] = std::min(f[q], sv);
                }
                if (wasIn != (f[q] > 0)) ++local;
            }
        changed += local;
    });
    static const char* names[] = {"esfera", "caixa", "cilindro", "cápsula", "toro", "cone", "elipsoide"};
    static const char* ops[] = {"adicionada", "subtraída", "interseção"};
    std::string n = shape >= 0 && shape <= 6 ? names[shape] : "forma";
    return n + " " + ops[std::max(0, std::min(2, op))] + fmt(" (%.0f voxels alterados)", static_cast<double>(changed.load()));
}

std::string opScale(float* f, int R, int a, float factor) {
    const size_t N = static_cast<size_t>(R) * R * R;
    a = std::max(0, std::min(2, a));
    factor = std::max(0.2f, std::min(5.f, factor));
    int lo = R, hi = -1;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k)
                if (f[at(R, i, j, k)] > 0) {
                    const int x = a == 0 ? i : a == 1 ? j : k;
                    lo = std::min(lo, x);
                    hi = std::max(hi, x);
                }
    if (hi < lo) return "escala: objeto vazio";
    const float c = 0.5f * (lo + hi);
    std::vector<float> g(N);
    parallelFor(R, [&](int i) {
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                int idx[3] = {i, j, k};
                const float xs = c + (idx[a] - c) / factor;
                float val = OUT;
                if (xs >= 0 && xs <= R - 1) {
                    const int x0 = std::min(static_cast<int>(xs), R - 2);
                    const float t = xs - x0;
                    int p0[3] = {i, j, k}, p1[3] = {i, j, k};
                    p0[a] = x0;
                    p1[a] = x0 + 1;
                    val = f[at(R, p0[0], p0[1], p0[2])] * (1 - t) + f[at(R, p1[0], p1[1], p1[2])] * t;
                }
                g[at(R, i, j, k)] = val;
            }
    });
    std::copy(g.begin(), g.end(), f);
    return fmt("escala %.2fx no eixo ", factor) + std::string(1, "xyz"[a]);
}

}  // namespace

// Utilitarios usados por segment.cpp (veja volume_detail.h)
namespace detail {
void sqEdt(const std::vector<uint8_t>& feature, int R, std::vector<float>& out) { ::p3d::sqEdt(feature, R, out); }
std::vector<int> components(const std::vector<uint8_t>& mask, int R, std::vector<int>& sizes) {
    return ::p3d::components(mask, R, sizes);
}
bool footprintCenter(const std::vector<uint8_t>& occ, int R, int a, int& cu, int& cv, float& inscribed) {
    return ::p3d::footprintCenter(occ, R, a, cu, cv, inscribed);
}
std::vector<uint8_t> dilate(const std::vector<uint8_t>& m, int R, int steps) { return ::p3d::dilate(m, R, steps); }
void sdfFromField(const float* f, int R, float offset, std::vector<float>& sdf) { ::p3d::sdfFromField(f, R, offset, sdf); }
}  // namespace detail

void normalizeField(float* f, int R, float iso) {
    const size_t N = static_cast<size_t>(R) * R * R;
    for (size_t q = 0; q < N; ++q) f[q] -= iso;
    double sum = 0;
    long long cnt = 0;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const size_t q = at(R, i, j, k);
                const float a = f[q];
                if (i + 1 < R) { const float b = f[at(R, i + 1, j, k)]; if ((a > 0) != (b > 0)) { sum += std::fabs(a - b); ++cnt; } }
                if (j + 1 < R) { const float b = f[at(R, i, j + 1, k)]; if ((a > 0) != (b > 0)) { sum += std::fabs(a - b); ++cnt; } }
                if (k + 1 < R) { const float b = f[q + 1]; if ((a > 0) != (b > 0)) { sum += std::fabs(a - b); ++cnt; } }
            }
    const float g = cnt > 0 ? static_cast<float>(sum / cnt) : 1.f;
    const float inv = g > 1e-6f ? 1.f / g : 1.f;
    for (size_t q = 0; q < N; ++q) f[q] = cl(f[q] * inv);
}

void signedDistance(const float* f, int R, std::vector<float>& sdf) { sdfFromField(f, R, 0.f, sdf); }

std::string applyOp(float* f, uint8_t* labels, int R, int op, const float* p, int np) {
    const float h = 2.f / (R - 1);
    auto P = [&](int i, float def) { return i < np ? p[i] : def; };
    switch (op) {
        case OP_KEEP_LARGEST: return opKeep(f, R, 0.f, true);
        case OP_REMOVE_SMALL: return opKeep(f, R, std::max(0.f, P(0, 0.02f)), false);
        case OP_FILL_VOIDS: return opFillVoids(f, R);
        case OP_CLOSE: return opClose(f, R, std::max(1.f, std::min(P(0, 0.03f) / h, R / 6.f)));
        case OP_OPEN: return opOpen(f, R, std::max(1.f, std::min(P(0, 0.03f) / h, R / 6.f)));
        case OP_SMOOTH: return opSmooth(f, R, static_cast<int>(P(0, 2)));
        case OP_REVOLVE: return opRevolve(f, R, static_cast<int>(P(0, 1)), P(1, 1) > 0.5f);
        case OP_MIRROR: return opMirror(f, R, static_cast<int>(P(0, 0)), P(1, std::numeric_limits<float>::quiet_NaN()),
                                        static_cast<int>(P(2, 0)));
        case OP_HOLLOW: return opHollow(f, R, P(0, 0.06f) / h, static_cast<int>(P(1, -1)));
        case OP_PRIMITIVE: return opPrimitive(f, labels, R, p, np);
        case OP_SCALE: return opScale(f, R, static_cast<int>(P(0, 1)), P(1, 1));
        case OP_THICKEN: return opThicken(f, R, std::max(0.005f, P(0, 0.03f)));
        case OP_DETAIL: return opDetail(f, labels, R, p, np);
        case OP_SCALE_REGION: return opScaleRegion(f, labels, R, p, np);
        default: return "operação desconhecida";
    }
}

void composeTransformed(float* dst, uint8_t* labels, int R, const float* src, int Rs, const float* m, float valueScale,
                        int op, int label) {
    const float h = 2.f / (R - 1);
    const float hs = (Rs - 1) / 2.f;
    const uint8_t lab = static_cast<uint8_t>(std::max(0, std::min(255, label)));
    parallelFor(R, [&](int i) {
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const float x = -1.f + i * h, y = -1.f + j * h, z = -1.f + k * h;
                const float lx = m[0] * x + m[1] * y + m[2] * z + m[3];
                const float ly = m[4] * x + m[5] * y + m[6] * z + m[7];
                const float lz = m[8] * x + m[9] * y + m[10] * z + m[11];
                const float fx = (lx + 1.f) * hs, fy = (ly + 1.f) * hs, fz = (lz + 1.f) * hs;
                float val = OUT;
                if (fx >= 0 && fy >= 0 && fz >= 0 && fx <= Rs - 1 && fy <= Rs - 1 && fz <= Rs - 1) {
                    const int x0 = std::min(static_cast<int>(fx), Rs - 2), y0 = std::min(static_cast<int>(fy), Rs - 2),
                              z0 = std::min(static_cast<int>(fz), Rs - 2);
                    const float tx = fx - x0, ty = fy - y0, tz = fz - z0;
                    auto S = [&](int a, int b, int c) { return src[at(Rs, x0 + a, y0 + b, z0 + c)]; };
                    const float c00 = S(0, 0, 0) * (1 - tz) + S(0, 0, 1) * tz;
                    const float c01 = S(0, 1, 0) * (1 - tz) + S(0, 1, 1) * tz;
                    const float c10 = S(1, 0, 0) * (1 - tz) + S(1, 0, 1) * tz;
                    const float c11 = S(1, 1, 0) * (1 - tz) + S(1, 1, 1) * tz;
                    const float c0 = c00 * (1 - ty) + c01 * ty, c1 = c10 * (1 - ty) + c11 * ty;
                    val = cl((c0 * (1 - tx) + c1 * tx) * valueScale);
                }
                const size_t q = at(R, i, j, k);
                switch (op) {
                    case 0:
                        if (val > dst[q]) {
                            dst[q] = val;
                            if (labels && val > 0) labels[q] = lab;
                        }
                        break;
                    case 1: dst[q] = std::min(dst[q], -val); break;
                    case 2: dst[q] = std::min(dst[q], val); break;
                    default:
                        dst[q] = val;
                        if (labels) labels[q] = lab;
                        break;
                }
            }
    });
}

std::vector<float> volumeStats(const float* f, int R) {
    const size_t N = static_cast<size_t>(R) * R * R;
    const float h = 2.f / (R - 1);
    auto occ = occupancy(f, N);
    long long n = 0;
    double cx = 0, cy = 0, cz = 0;
    int lo[3] = {R, R, R}, hi[3] = {-1, -1, -1};
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k)
                if (occ[at(R, i, j, k)]) {
                    ++n;
                    cx += i; cy += j; cz += k;
                    lo[0] = std::min(lo[0], i); hi[0] = std::max(hi[0], i);
                    lo[1] = std::min(lo[1], j); hi[1] = std::max(hi[1], j);
                    lo[2] = std::min(lo[2], k); hi[2] = std::max(hi[2], k);
                }
    std::vector<float> out(18, 0.f);
    if (n == 0) return out;
    cx /= n; cy /= n; cz /= n;
    std::vector<int> sizes;
    components(occ, R, sizes);
    int largest = 0;
    for (int s : sizes) largest = std::max(largest, s);
    auto outside = outsideReach(occ, R);
    std::vector<uint8_t> voids(N);
    for (size_t q = 0; q < N; ++q) voids[q] = !occ[q] && !outside[q];
    std::vector<int> vsz;
    components(voids, R, vsz);
    // simetria espelhada em cada eixo (em torno do centro de massa)
    float sym[3];
    const double cen[3] = {cx, cy, cz};
    for (int a = 0; a < 3; ++a) {
        long long inter = 0, uni = 0;
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    int idx[3] = {i, j, k};
                    const int m = static_cast<int>(std::lround(2 * cen[a] - idx[a]));
                    idx[a] = m;
                    const bool A = occ[at(R, i, j, k)];
                    const bool B = m >= 0 && m < R && occ[at(R, idx[0], idx[1], idx[2])];
                    inter += A && B;
                    uni += A || B;
                }
        sym[a] = uni > 0 ? static_cast<float>(inter) / uni : 0.f;
    }
    // simetria de rotacao em torno do eixo y (vertical)
    int cu = R / 2, cv = R / 2;
    float ins = 0;
    float rot = 0;
    if (footprintCenter(occ, R, 1, cu, cv, ins)) {
        const int nR = static_cast<int>(std::sqrt(2.f) * R) + 2;
        std::vector<int> tot(static_cast<size_t>(nR) * R, 0), oc(static_cast<size_t>(nR) * R, 0);
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    const float du = static_cast<float>(i - cu), dv = static_cast<float>(k - cv);
                    const size_t b = static_cast<size_t>(std::sqrt(du * du + dv * dv) + 0.5f) * R + j;
                    tot[b]++;
                    oc[b] += occ[at(R, i, j, k)];
                }
        long long inter = 0, uni = 0;
        for (size_t b = 0; b < tot.size(); ++b) {
            if (tot[b] == 0) continue;
            if (2 * oc[b] > tot[b]) { inter += oc[b]; uni += tot[b]; }
            else uni += oc[b];
        }
        rot = uni > 0 ? static_cast<float>(inter) / uni : 0.f;
    }
    out[0] = static_cast<float>(n) / N;
    for (int d = 0; d < 3; ++d) {
        out[1 + d] = -1.f + lo[d] * h;
        out[4 + d] = -1.f + hi[d] * h;
    }
    out[7] = -1.f + static_cast<float>(cx) * h;
    out[8] = -1.f + static_cast<float>(cy) * h;
    out[9] = -1.f + static_cast<float>(cz) * h;
    out[10] = static_cast<float>(sizes.size());
    out[11] = static_cast<float>(largest) / n;
    out[12] = static_cast<float>(vsz.size());
    out[13] = sym[0];
    out[14] = sym[1];
    out[15] = sym[2];
    out[16] = rot;
    out[17] = ins * h;
    return out;
}

}  // namespace p3d
