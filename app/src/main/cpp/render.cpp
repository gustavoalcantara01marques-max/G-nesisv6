#include "render.h"

#include <algorithm>
#include <cmath>
#include <numeric>
#include <unordered_map>

namespace p3d {
namespace {

struct Bounds {
    float c[3];
    float ext;
};

Bounds bounds(const float* pos, int V) {
    float lo[3] = {1e30f, 1e30f, 1e30f}, hi[3] = {-1e30f, -1e30f, -1e30f};
    for (int v = 0; v < V; ++v)
        for (int d = 0; d < 3; ++d) {
            lo[d] = std::min(lo[d], pos[3 * v + d]);
            hi[d] = std::max(hi[d], pos[3 * v + d]);
        }
    Bounds b;
    float e = 0;
    for (int d = 0; d < 3; ++d) {
        b.c[d] = 0.5f * (lo[d] + hi[d]);
        e = std::max(e, hi[d] - lo[d]);
    }
    b.ext = std::max(e * 0.5f * 1.8f, 1e-6f);  // raio aproximado da esfera envolvente
    return b;
}

// Gira (yaw em y, depois pitch em x) e devolve coordenadas de tela
inline void viewXform(const float* p, const Bounds& b, float cy, float sy, float cp, float sp, float& x, float& y,
                      float& z) {
    const float px = p[0] - b.c[0], py = p[1] - b.c[1], pz = p[2] - b.c[2];
    const float x1 = cy * px + sy * pz;
    const float z1 = -sy * px + cy * pz;
    const float y2 = cp * py - sp * z1;
    const float z2 = sp * py + cp * z1;
    x = x1 / b.ext;
    y = y2 / b.ext;
    z = z2;
}

inline float edgeFn(float ax, float ay, float bx, float by, float px, float py) {
    return (bx - ax) * (py - ay) - (by - ay) * (px - ax);
}

}  // namespace

std::vector<uint32_t> renderViews(const float* pos, const float* nor, const float* col, int V, const int32_t* idx,
                                  int T, int tile, const float* views, int nViews, int cols) {
    cols = std::max(1, cols);
    const int rows = (nViews + cols - 1) / cols;
    const int W = tile * cols, H = tile * rows;
    std::vector<uint32_t> img(static_cast<size_t>(W) * H, 0xFF26262Eu);
    if (V == 0 || T == 0) return img;
    const Bounds b = bounds(pos, V);
    std::vector<float> zb(static_cast<size_t>(tile) * tile);
    std::vector<float> sx(V), sy(V), sz(V), nz(V), nxv(V), nyv(V);
    const float d2r = 3.14159265f / 180.f;
    for (int vi = 0; vi < nViews; ++vi) {
        const float yaw = views[2 * vi] * d2r, pitch = views[2 * vi + 1] * d2r;
        const float cy = std::cos(yaw), syw = std::sin(yaw), cp = std::cos(pitch), sp = std::sin(pitch);
        for (int v = 0; v < V; ++v) {
            float x, y, z;
            viewXform(pos + 3 * v, b, cy, syw, cp, sp, x, y, z);
            sx[v] = (x * 0.5f + 0.5f) * tile;
            sy[v] = (0.5f - y * 0.5f) * tile;
            sz[v] = z;
            // normal no espaco da vista
            const float* n = nor + 3 * v;
            const float n1x = cy * n[0] + syw * n[2];
            const float n1z = -syw * n[0] + cy * n[2];
            nxv[v] = n1x;
            nyv[v] = cp * n[1] - sp * n1z;
            nz[v] = sp * n[1] + cp * n1z;
        }
        std::fill(zb.begin(), zb.end(), -1e30f);
        const int ox = (vi % cols) * tile, oy = (vi / cols) * tile;
        for (int t = 0; t < T; ++t) {
            const int a = idx[3 * t], bb = idx[3 * t + 1], c = idx[3 * t + 2];
            const float area = edgeFn(sx[a], sy[a], sx[bb], sy[bb], sx[c], sy[c]);
            if (std::fabs(area) < 1e-9f) continue;
            const int x0 = std::max(0, static_cast<int>(std::floor(std::min({sx[a], sx[bb], sx[c]}))));
            const int x1 = std::min(tile - 1, static_cast<int>(std::ceil(std::max({sx[a], sx[bb], sx[c]}))));
            const int y0 = std::max(0, static_cast<int>(std::floor(std::min({sy[a], sy[bb], sy[c]}))));
            const int y1 = std::min(tile - 1, static_cast<int>(std::ceil(std::max({sy[a], sy[bb], sy[c]}))));
            for (int py = y0; py <= y1; ++py)
                for (int px = x0; px <= x1; ++px) {
                    const float fx = px + 0.5f, fy = py + 0.5f;
                    float w0 = edgeFn(sx[bb], sy[bb], sx[c], sy[c], fx, fy) / area;
                    float w1 = edgeFn(sx[c], sy[c], sx[a], sy[a], fx, fy) / area;
                    float w2 = 1.f - w0 - w1;
                    if (w0 < 0 || w1 < 0 || w2 < 0) continue;
                    const float z = w0 * sz[a] + w1 * sz[bb] + w2 * sz[c];
                    float& zz = zb[static_cast<size_t>(py) * tile + px];
                    if (z <= zz) continue;
                    zz = z;
                    float nx = w0 * nxv[a] + w1 * nxv[bb] + w2 * nxv[c];
                    float ny = w0 * nyv[a] + w1 * nyv[bb] + w2 * nyv[c];
                    float nzz = w0 * nz[a] + w1 * nz[bb] + w2 * nz[c];
                    const float l = std::sqrt(nx * nx + ny * ny + nzz * nzz) + 1e-9f;
                    // luz vinda da frente e de cima; dos dois lados (malhas abertas)
                    const float dif = std::fabs((0.35f * nx + 0.55f * ny - 0.76f * nzz) / l);
                    const float sh = 0.30f + 0.70f * dif;
                    uint32_t rgb = 0;
                    for (int ch = 0; ch < 3; ++ch) {
                        const float cv = w0 * col[3 * a + ch] + w1 * col[3 * bb + ch] + w2 * col[3 * c + ch];
                        const int v8 = std::max(0, std::min(255, static_cast<int>(cv * sh * 255.f)));
                        rgb = (rgb << 8) | static_cast<uint32_t>(v8);
                    }
                    img[static_cast<size_t>(oy + py) * W + ox + px] = 0xFF000000u | rgb;
                }
        }
    }
    return img;
}

float silhouetteIoU(const float* pos, int V, const int32_t* idx, int T, const uint8_t* mask, int w, int h) {
    const int S = 160;
    if (V == 0 || T == 0) return 0.f;
    // 1) silhueta da malha: camera em -z olhando +z, direita da imagem = -x, cima = +y
    std::vector<float> u(V), v(V);
    for (int i = 0; i < V; ++i) {
        u[i] = -pos[3 * i];
        v[i] = pos[3 * i + 1];
    }
    auto fit = [&](float ulo, float uhi, float vlo, float vhi, float& s, float& ou, float& ov) {
        const float side = std::max(uhi - ulo, vhi - vlo);
        s = side > 0 ? 0.9f * S / side : 1.f;
        ou = 0.5f * S - s * 0.5f * (ulo + uhi);
        ov = 0.5f * S - s * 0.5f * (vlo + vhi);
    };
    float ulo = 1e30f, uhi = -1e30f, vlo = 1e30f, vhi = -1e30f;
    for (int i = 0; i < V; ++i) {
        ulo = std::min(ulo, u[i]); uhi = std::max(uhi, u[i]);
        vlo = std::min(vlo, v[i]); vhi = std::max(vhi, v[i]);
    }
    float s, ou, ov;
    fit(ulo, uhi, vlo, vhi, s, ou, ov);
    std::vector<uint8_t> A(S * S, 0), B(S * S, 0);
    for (int t = 0; t < T; ++t) {
        const int a = idx[3 * t], b = idx[3 * t + 1], c = idx[3 * t + 2];
        const float ax = u[a] * s + ou, ay = S - (v[a] * s + ov);
        const float bx = u[b] * s + ou, by = S - (v[b] * s + ov);
        const float cx = u[c] * s + ou, cy = S - (v[c] * s + ov);
        const float area = edgeFn(ax, ay, bx, by, cx, cy);
        if (std::fabs(area) < 1e-9f) continue;
        const int x0 = std::max(0, static_cast<int>(std::min({ax, bx, cx})));
        const int x1 = std::min(S - 1, static_cast<int>(std::max({ax, bx, cx})) + 1);
        const int y0 = std::max(0, static_cast<int>(std::min({ay, by, cy})));
        const int y1 = std::min(S - 1, static_cast<int>(std::max({ay, by, cy})) + 1);
        for (int py = y0; py <= y1; ++py)
            for (int px = x0; px <= x1; ++px) {
                const float fx = px + 0.5f, fy = py + 0.5f;
                const float w0 = edgeFn(bx, by, cx, cy, fx, fy) / area;
                const float w1 = edgeFn(cx, cy, ax, ay, fx, fy) / area;
                if (w0 < 0 || w1 < 0 || 1.f - w0 - w1 < 0) continue;
                A[py * S + px] = 1;
            }
    }
    // 2) mascara da foto, enquadrada do mesmo jeito (pelo retangulo envolvente)
    int mx0 = w, mx1 = -1, my0 = h, my1 = -1;
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            if (mask[static_cast<size_t>(y) * w + x]) {
                mx0 = std::min(mx0, x); mx1 = std::max(mx1, x);
                my0 = std::min(my0, y); my1 = std::max(my1, y);
            }
    if (mx1 < 0) return 0.f;
    // mesma convencao: v cresce para cima
    fit(static_cast<float>(mx0), static_cast<float>(mx1 + 1), static_cast<float>(h - my1 - 1), static_cast<float>(h - my0),
        s, ou, ov);
    for (int py = 0; py < S; ++py)
        for (int px = 0; px < S; ++px) {
            const float uu = (px + 0.5f - ou) / s;
            const float vv = (S - py - 0.5f - ov) / s;
            const int x = static_cast<int>(uu), y = h - 1 - static_cast<int>(vv);
            if (x >= 0 && x < w && y >= 0 && y < h && mask[static_cast<size_t>(y) * w + x]) B[py * S + px] = 1;
        }
    long long inter = 0, uni = 0;
    for (int q = 0; q < S * S; ++q) {
        inter += A[q] && B[q];
        uni += A[q] || B[q];
    }
    return uni > 0 ? static_cast<float>(inter) / uni : 0.f;
}

std::vector<float> meshStats(const float* pos, int V, const int32_t* idx, int T) {
    std::unordered_map<long long, int> edges;
    edges.reserve(static_cast<size_t>(T) * 3);
    std::vector<int> parent(V);
    std::iota(parent.begin(), parent.end(), 0);
    auto find = [&](int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    };
    double area = 0, vol = 0;
    int degenerate = 0;
    std::vector<uint8_t> used(V, 0);
    for (int t = 0; t < T; ++t) {
        const int a = idx[3 * t], b = idx[3 * t + 1], c = idx[3 * t + 2];
        used[a] = used[b] = used[c] = 1;
        const int vs[3] = {a, b, c};
        for (int e = 0; e < 3; ++e) {
            const int p = vs[e], q = vs[(e + 1) % 3];
            const long long key = static_cast<long long>(std::min(p, q)) * V + std::max(p, q);
            edges[key]++;
            parent[find(p)] = find(q);
        }
        const float* A = pos + 3 * a;
        const float* B = pos + 3 * b;
        const float* C = pos + 3 * c;
        const double e1[3] = {B[0] - A[0], B[1] - A[1], B[2] - A[2]};
        const double e2[3] = {C[0] - A[0], C[1] - A[1], C[2] - A[2]};
        const double n[3] = {e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0]};
        const double ar = 0.5 * std::sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
        if (ar < 1e-12) ++degenerate;
        area += ar;
        vol += (A[0] * (B[1] * C[2] - B[2] * C[1]) - A[1] * (B[0] * C[2] - B[2] * C[0]) +
                A[2] * (B[0] * C[1] - B[1] * C[0])) / 6.0;
    }
    int boundary = 0, nonManifold = 0;
    for (auto& kv : edges) {
        if (kv.second == 1) ++boundary;
        else if (kv.second > 2) ++nonManifold;
    }
    int comps = 0, usedV = 0;
    for (int v = 0; v < V; ++v)
        if (used[v]) {
            ++usedV;
            if (find(v) == v) ++comps;
        }
    const int euler = usedV - static_cast<int>(edges.size()) + T;
    const float genus = comps > 0 ? (2.f * comps - euler) / 2.f : 0.f;
    return {static_cast<float>(V), static_cast<float>(T), static_cast<float>(boundary), static_cast<float>(nonManifold),
            static_cast<float>(comps), static_cast<float>(euler), genus, static_cast<float>(area),
            static_cast<float>(std::fabs(vol)), static_cast<float>(degenerate)};
}

}  // namespace p3d
