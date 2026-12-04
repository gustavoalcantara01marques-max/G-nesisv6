#include "meshtools.h"

#include <algorithm>
#include <cmath>
#include <thread>
#include <unordered_map>

namespace p3d {
namespace {

struct V3 {
    double x, y, z;
};
inline V3 sub(V3 a, V3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
inline V3 add(V3 a, V3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
inline V3 mul(V3 a, double s) { return {a.x * s, a.y * s, a.z * s}; }
inline double dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline V3 cross(V3 a, V3 b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
inline double len(V3 a) { return std::sqrt(dot(a, a)); }

template <class F>
void parallelFor(int n, F&& fn) {
    unsigned hc = std::thread::hardware_concurrency();
    int nt = static_cast<int>(std::max(1u, std::min(4u, hc == 0 ? 2u : hc)));
    if (n < 2048) nt = 1;
    if (nt == 1) {
        fn(0, n);
        return;
    }
    std::vector<std::thread> th;
    const int step = (n + nt - 1) / nt;
    for (int t = 0; t < nt; ++t) {
        const int a = t * step, b = std::min(n, a + step);
        if (a >= b) break;
        th.emplace_back([&fn, a, b] { fn(a, b); });
    }
    for (auto& t : th) t.join();
}

// Ponto mais proximo de p no triangulo abc (Ericson); devolve as baricentricas (u, v, w).
void closestBary(V3 p, V3 a, V3 b, V3 c, double& u, double& v, double& w) {
    const V3 ab = sub(b, a), ac = sub(c, a), ap = sub(p, a);
    const double d1 = dot(ab, ap), d2 = dot(ac, ap);
    if (d1 <= 0 && d2 <= 0) { u = 1; v = 0; w = 0; return; }
    const V3 bp = sub(p, b);
    const double d3 = dot(ab, bp), d4 = dot(ac, bp);
    if (d3 >= 0 && d4 <= d3) { u = 0; v = 1; w = 0; return; }
    const double vc = d1 * d4 - d3 * d2;
    if (vc <= 0 && d1 >= 0 && d3 <= 0) {
        const double t = d1 / (d1 - d3);
        u = 1 - t; v = t; w = 0;
        return;
    }
    const V3 cp = sub(p, c);
    const double d5 = dot(ab, cp), d6 = dot(ac, cp);
    if (d6 >= 0 && d5 <= d6) { u = 0; v = 0; w = 1; return; }
    const double vb = d5 * d2 - d1 * d6;
    if (vb <= 0 && d2 >= 0 && d6 <= 0) {
        const double t = d2 / (d2 - d6);
        u = 1 - t; v = 0; w = t;
        return;
    }
    const double va = d3 * d6 - d5 * d4;
    if (va <= 0 && (d4 - d3) >= 0 && (d5 - d6) >= 0) {
        const double t = (d4 - d3) / ((d4 - d3) + (d5 - d6));
        u = 0; v = 1 - t; w = t;
        return;
    }
    const double den = 1.0 / (va + vb + vc);
    v = vb * den;
    w = vc * den;
    u = 1 - v - w;
}

inline float texel(const int32_t* tex, int s, float uu, float vv, int ch) {
    auto wrap = [](float t) {
        if (t == 1.f) return 1.f;
        return t - std::floor(t);
    };
    const float x = wrap(uu) * (s - 1), y = wrap(vv) * (s - 1);
    const int x0 = std::max(0, std::min(s - 1, static_cast<int>(x))), y0 = std::max(0, std::min(s - 1, static_cast<int>(y)));
    const int x1 = std::min(x0 + 1, s - 1), y1 = std::min(y0 + 1, s - 1);
    const float fx = x - x0, fy = y - y0;
    const int sh = 16 - 8 * ch;
    auto c = [&](int xx, int yy) { return ((static_cast<uint32_t>(tex[yy * s + xx]) >> sh) & 255u) / 255.f; };
    return (c(x0, y0) * (1 - fx) + c(x1, y0) * fx) * (1 - fy) + (c(x0, y1) * (1 - fx) + c(x1, y1) * fx) * fy;
}

}  // namespace

double pointTriangleDist2(const double* p, const float* a, const float* b, const float* c) {
    const V3 P{p[0], p[1], p[2]}, A{a[0], a[1], a[2]}, B{b[0], b[1], b[2]}, C{c[0], c[1], c[2]};
    double u, v, w;
    closestBary(P, A, B, C, u, v, w);
    const V3 d = sub(add(add(mul(A, u), mul(B, v)), mul(C, w)), P);
    return dot(d, d);
}

int weldIds(const float* pos, int V, std::vector<int>& weld) {
    weld.assign(V, 0);
    float lo[3] = {1e30f, 1e30f, 1e30f}, hi[3] = {-1e30f, -1e30f, -1e30f};
    for (int v = 0; v < V; ++v)
        for (int d = 0; d < 3; ++d) {
            lo[d] = std::min(lo[d], pos[3 * v + d]);
            hi[d] = std::max(hi[d], pos[3 * v + d]);
        }
    float ext = 1e-6f;
    for (int d = 0; d < 3; ++d) ext = std::max(ext, hi[d] - lo[d]);
    const double q = ext * 1e-6;
    std::unordered_map<unsigned long long, int> map;
    map.reserve(static_cast<size_t>(V) * 2);
    int n = 0;
    std::vector<int> rep;
    rep.reserve(static_cast<size_t>(V));
    for (int v = 0; v < V; ++v) {
        const long long a = std::llround((pos[3 * v] - lo[0]) / q), b = std::llround((pos[3 * v + 1] - lo[1]) / q),
                        c = std::llround((pos[3 * v + 2] - lo[2]) / q);
        const unsigned long long key = (static_cast<unsigned long long>(a) * 73856093ULL) ^
                                       (static_cast<unsigned long long>(b) * 19349663ULL * 1000003ULL) ^
                                       (static_cast<unsigned long long>(c) * 83492791ULL * 998244353ULL);
        auto it = map.find(key);
        if (it != map.end()) {
            const int o = it->second;
            // confere (colisao de hash): posicao igual dentro da tolerancia
            const int ov = rep[o];
            if (std::fabs(pos[3 * ov] - pos[3 * v]) <= 2 * q && std::fabs(pos[3 * ov + 1] - pos[3 * v + 1]) <= 2 * q &&
                std::fabs(pos[3 * ov + 2] - pos[3 * v + 2]) <= 2 * q) {
                weld[v] = o;
                continue;
            }
        }
        map[key] = n;
        rep.push_back(v);
        weld[v] = n++;
    }
    return n;
}

void smoothBilateral(float* pos, int V, const int32_t* idx, int T, int normalIters, int vertexIters, float sigmaN,
                     float* normals) {
    if (V <= 0 || T <= 0) return;
    std::vector<int> weld;
    const int W = weldIds(pos, V, weld);
    std::vector<V3> P(W);
    for (int v = 0; v < V; ++v) P[weld[v]] = {pos[3 * v], pos[3 * v + 1], pos[3 * v + 2]};
    // triangulos nos ids unidos (sem degenerados)
    std::vector<int> tri;
    tri.reserve(static_cast<size_t>(T) * 3);
    for (int t = 0; t < T; ++t) {
        const int a = weld[idx[3 * t]], b = weld[idx[3 * t + 1]], c = weld[idx[3 * t + 2]];
        if (a == b || b == c || a == c) continue;
        tri.push_back(a);
        tri.push_back(b);
        tri.push_back(c);
    }
    const int F = static_cast<int>(tri.size() / 3);
    if (F == 0) return;
    // vertice -> faces
    std::vector<int> vfStart(W + 1, 0), vf(static_cast<size_t>(F) * 3);
    for (int f = 0; f < F; ++f)
        for (int k = 0; k < 3; ++k) vfStart[tri[3 * f + k] + 1]++;
    for (int w = 0; w < W; ++w) vfStart[w + 1] += vfStart[w];
    {
        std::vector<int> fill(vfStart.begin(), vfStart.end() - 1);
        for (int f = 0; f < F; ++f)
            for (int k = 0; k < 3; ++k) vf[fill[tri[3 * f + k]]++] = f;
    }
    // vizinhas de cada face (dividem um vertice)
    std::vector<int> nbStart(F + 1, 0), nb;
    {
        std::vector<int> mark(F, -1);
        std::vector<int> tmp;
        for (int f = 0; f < F; ++f) {
            tmp.clear();
            for (int k = 0; k < 3; ++k) {
                const int w = tri[3 * f + k];
                for (int s = vfStart[w]; s < vfStart[w + 1]; ++s) {
                    const int g = vf[s];
                    if (mark[g] != f) {
                        mark[g] = f;
                        tmp.push_back(g);
                    }
                }
            }
            nb.insert(nb.end(), tmp.begin(), tmp.end());
            nbStart[f + 1] = static_cast<int>(nb.size());
        }
    }
    std::vector<V3> N(F), C(F);
    std::vector<double> A(F);
    auto faceGeom = [&]() {
        for (int f = 0; f < F; ++f) {
            const V3 a = P[tri[3 * f]], b = P[tri[3 * f + 1]], c = P[tri[3 * f + 2]];
            const V3 n = cross(sub(b, a), sub(c, a));
            const double l = len(n);
            A[f] = 0.5 * l;
            N[f] = l > 1e-30 ? mul(n, 1.0 / l) : V3{0, 0, 0};
            C[f] = mul(add(add(a, b), c), 1.0 / 3.0);
        }
    };
    faceGeom();
    double sc = 0;
    long long cnt = 0;
    for (int f = 0; f < F; ++f)
        for (int s = nbStart[f]; s < nbStart[f + 1]; s += 3) {
            sc += len(sub(C[f], C[nb[s]]));
            ++cnt;
        }
    const double sigmaC = std::max(1e-9, cnt > 0 ? sc / cnt : 1e-3);
    double edge = 0;
    for (int f = 0; f < F; ++f) edge += len(sub(P[tri[3 * f]], P[tri[3 * f + 1]]));
    edge /= F;
    const double maxStep = 0.35 * edge;
    const double sn = std::max(0.05, static_cast<double>(sigmaN));
    std::vector<V3> N2(F);
    for (int it = 0; it < normalIters; ++it) {
        parallelFor(F, [&](int a0, int a1) {
            for (int f = a0; f < a1; ++f) {
                V3 acc{0, 0, 0};
                for (int s = nbStart[f]; s < nbStart[f + 1]; ++s) {
                    const int g = nb[s];
                    const double dc = len(sub(C[f], C[g])) / sigmaC;
                    const double dn = len(sub(N[f], N[g])) / sn;
                    const double wgt = A[g] * std::exp(-0.5 * dc * dc) * std::exp(-0.5 * dn * dn);
                    acc = add(acc, mul(N[g], wgt));
                }
                const double l = len(acc);
                N2[f] = l > 1e-30 ? mul(acc, 1.0 / l) : N[f];
            }
        });
        N.swap(N2);
    }
    std::vector<V3> Pn(W);
    for (int it = 0; it < vertexIters; ++it) {
        for (int f = 0; f < F; ++f) C[f] = mul(add(add(P[tri[3 * f]], P[tri[3 * f + 1]]), P[tri[3 * f + 2]]), 1.0 / 3.0);
        parallelFor(W, [&](int a0, int a1) {
            for (int w = a0; w < a1; ++w) {
                const int n = vfStart[w + 1] - vfStart[w];
                if (n == 0) { Pn[w] = P[w]; continue; }
                V3 d{0, 0, 0};
                for (int s = vfStart[w]; s < vfStart[w + 1]; ++s) {
                    const int f = vf[s];
                    d = add(d, mul(N[f], dot(N[f], sub(C[f], P[w]))));
                }
                d = mul(d, 1.0 / n);
                const double l = len(d);
                if (l > maxStep) d = mul(d, maxStep / l);
                Pn[w] = add(P[w], d);
            }
        });
        P.swap(Pn);
    }
    // normais por vertice (faces finais, ponderadas pela area)
    std::vector<V3> VN(W, V3{0, 0, 0});
    for (int f = 0; f < F; ++f) {
        const V3 a = P[tri[3 * f]], b = P[tri[3 * f + 1]], c = P[tri[3 * f + 2]];
        const V3 n = cross(sub(b, a), sub(c, a));
        for (int k = 0; k < 3; ++k) VN[tri[3 * f + k]] = add(VN[tri[3 * f + k]], n);
    }
    for (int v = 0; v < V; ++v) {
        const V3 p = P[weld[v]];
        pos[3 * v] = static_cast<float>(p.x);
        pos[3 * v + 1] = static_cast<float>(p.y);
        pos[3 * v + 2] = static_cast<float>(p.z);
        if (normals) {
            V3 n = VN[weld[v]];
            const double l = len(n);
            n = l > 1e-30 ? mul(n, 1.0 / l) : V3{0, 1, 0};
            normals[3 * v] = static_cast<float>(n.x);
            normals[3 * v + 1] = static_cast<float>(n.y);
            normals[3 * v + 2] = static_cast<float>(n.z);
        }
    }
}

void sampleSurface(const float* pos, int V, const int32_t* idx, int T, const float* uv, const int32_t* tex, int texSize,
                   const float* col, const float* q, int nq, float* out) {
    for (int i = 0; i < 3 * nq; ++i) out[i] = 0.72f;
    if (V <= 0 || T <= 0 || nq <= 0) return;
    double lo[3] = {1e30, 1e30, 1e30}, hi[3] = {-1e30, -1e30, -1e30};
    for (int v = 0; v < V; ++v)
        for (int d = 0; d < 3; ++d) {
            lo[d] = std::min(lo[d], static_cast<double>(pos[3 * v + d]));
            hi[d] = std::max(hi[d], static_cast<double>(pos[3 * v + d]));
        }
    double ext = 1e-6;
    for (int d = 0; d < 3; ++d) ext = std::max(ext, hi[d] - lo[d]);
    const int G = std::max(8, std::min(96, static_cast<int>(std::cbrt(static_cast<double>(T)) * 1.5)));
    const double cs = ext / G * 1.0001;
    for (int d = 0; d < 3; ++d) lo[d] -= 1e-7;
    auto cell = [&](double x, int d) { return std::max(0, std::min(G - 1, static_cast<int>((x - lo[d]) / cs))); };
    std::vector<int> start(static_cast<size_t>(G) * G * G + 1, 0), list;
    for (int pass = 0; pass < 2; ++pass) {
        std::vector<int> fill;
        if (pass == 1) {
            for (size_t c = 1; c < start.size(); ++c) start[c] += start[c - 1];
            list.assign(static_cast<size_t>(start.back()), 0);
            fill.assign(start.begin(), start.end() - 1);
        }
        for (int t = 0; t < T; ++t) {
            int c0[3], c1[3];
            for (int d = 0; d < 3; ++d) {
                const double a = pos[3 * idx[3 * t] + d], b = pos[3 * idx[3 * t + 1] + d], c = pos[3 * idx[3 * t + 2] + d];
                c0[d] = cell(std::min(a, std::min(b, c)), d);
                c1[d] = cell(std::max(a, std::max(b, c)), d);
            }
            for (int i = c0[0]; i <= c1[0]; ++i)
                for (int j = c0[1]; j <= c1[1]; ++j)
                    for (int k = c0[2]; k <= c1[2]; ++k) {
                        const size_t c = (static_cast<size_t>(i) * G + j) * G + k;
                        if (pass == 0) start[c + 1]++;
                        else list[static_cast<size_t>(fill[c]++)] = t;
                    }
        }
    }
    parallelFor(nq, [&](int a0, int a1) {
        for (int n = a0; n < a1; ++n) {
            const V3 p{q[3 * n], q[3 * n + 1], q[3 * n + 2]};
            const int ci = cell(p.x, 0), cj = cell(p.y, 1), ck = cell(p.z, 2);
            double best = 1e300, bu = 1, bv = 0, bw = 0;
            int bt = -1;
            for (int r = 0; r < G; ++r) {
                // a distancia ate as celulas do anel r e pelo menos (r - 1) * cs
                if (bt >= 0 && (r - 1) * cs > std::sqrt(best)) break;
                for (int i = ci - r; i <= ci + r; ++i) {
                    if (i < 0 || i >= G) continue;
                    for (int j = cj - r; j <= cj + r; ++j) {
                        if (j < 0 || j >= G) continue;
                        for (int k = ck - r; k <= ck + r; ++k) {
                            if (k < 0 || k >= G) continue;
                            if (std::max(std::abs(i - ci), std::max(std::abs(j - cj), std::abs(k - ck))) != r) continue;
                            const size_t c = (static_cast<size_t>(i) * G + j) * G + k;
                            for (int s = start[c]; s < start[c + 1]; ++s) {
                                const int t = list[static_cast<size_t>(s)];
                                const int ia = idx[3 * t], ib = idx[3 * t + 1], ic = idx[3 * t + 2];
                                const V3 A{pos[3 * ia], pos[3 * ia + 1], pos[3 * ia + 2]};
                                const V3 B{pos[3 * ib], pos[3 * ib + 1], pos[3 * ib + 2]};
                                const V3 Cc{pos[3 * ic], pos[3 * ic + 1], pos[3 * ic + 2]};
                                double u, v, w;
                                closestBary(p, A, B, Cc, u, v, w);
                                const V3 x = add(add(mul(A, u), mul(B, v)), mul(Cc, w));
                                const V3 dd = sub(x, p);
                                const double d2 = dot(dd, dd);
                                if (d2 < best) { best = d2; bt = t; bu = u; bv = v; bw = w; }
                            }
                        }
                    }
                }
            }
            if (bt < 0) continue;
            const int ia = idx[3 * bt], ib = idx[3 * bt + 1], ic = idx[3 * bt + 2];
            if (tex && uv && texSize > 0) {
                const float uu = static_cast<float>(bu * uv[2 * ia] + bv * uv[2 * ib] + bw * uv[2 * ic]);
                const float vv = static_cast<float>(bu * uv[2 * ia + 1] + bv * uv[2 * ib + 1] + bw * uv[2 * ic + 1]);
                for (int ch = 0; ch < 3; ++ch) out[3 * n + ch] = texel(tex, texSize, uu, vv, ch);
            } else if (col) {
                for (int ch = 0; ch < 3; ++ch)
                    out[3 * n + ch] = static_cast<float>(bu * col[3 * ia + ch] + bv * col[3 * ib + ch] + bw * col[3 * ic + ch]);
            }
        }
    });
}

}  // namespace p3d
