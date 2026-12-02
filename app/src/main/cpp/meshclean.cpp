#include "meshclean.h"

#include <algorithm>
#include <cmath>
#include <numeric>
#include <unordered_map>
#include <vector>

namespace p3d {
namespace {

struct DSU {
    std::vector<int> p;
    explicit DSU(int n) : p(n) { std::iota(p.begin(), p.end(), 0); }
    int find(int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }
    void unite(int a, int b) { p[find(a)] = find(b); }
};

// Remove vertices nao usados e triangulos degenerados; reindexa.
Mesh compact(const std::vector<float>& pos, const std::vector<float>& nor, const std::vector<int32_t>& idx) {
    Mesh out;
    const int V = static_cast<int>(pos.size() / 3);
    std::vector<int32_t> remap(V, -1);
    for (size_t t = 0; t + 2 < idx.size(); t += 3) {
        const int32_t a = idx[t], b = idx[t + 1], c = idx[t + 2];
        if (a == b || b == c || a == c) continue;
        for (int32_t v : {a, b, c}) {
            if (remap[v] < 0) {
                remap[v] = static_cast<int32_t>(out.positions.size() / 3);
                for (int d = 0; d < 3; ++d) {
                    out.positions.push_back(pos[3 * v + d]);
                    out.normals.push_back(nor.empty() ? 0.f : nor[3 * v + d]);
                }
            }
        }
        out.indices.push_back(remap[a]);
        out.indices.push_back(remap[b]);
        out.indices.push_back(remap[c]);
    }
    return out;
}

void keepLargestComponent(Mesh& m) {
    const int V = static_cast<int>(m.positions.size() / 3);
    if (V == 0) return;
    DSU dsu(V);
    for (size_t t = 0; t < m.indices.size(); t += 3) {
        dsu.unite(m.indices[t], m.indices[t + 1]);
        dsu.unite(m.indices[t], m.indices[t + 2]);
    }
    std::vector<int> count(V, 0);
    for (size_t t = 0; t < m.indices.size(); t += 3) count[dsu.find(m.indices[t])]++;
    const int best = static_cast<int>(std::max_element(count.begin(), count.end()) - count.begin());
    std::vector<int32_t> kept;
    kept.reserve(m.indices.size());
    for (size_t t = 0; t < m.indices.size(); t += 3) {
        if (dsu.find(m.indices[t]) == best) {
            kept.insert(kept.end(), {m.indices[t], m.indices[t + 1], m.indices[t + 2]});
        }
    }
    m = compact(m.positions, m.normals, kept);
}

void clusterSimplify(Mesh& m, int res) {
    const int V = static_cast<int>(m.positions.size() / 3);
    if (V == 0 || res < 2) return;
    float lo[3] = {1e30f, 1e30f, 1e30f}, hi[3] = {-1e30f, -1e30f, -1e30f};
    for (int v = 0; v < V; ++v)
        for (int d = 0; d < 3; ++d) {
            lo[d] = std::min(lo[d], m.positions[3 * v + d]);
            hi[d] = std::max(hi[d], m.positions[3 * v + d]);
        }
    float ext = std::max({hi[0] - lo[0], hi[1] - lo[1], hi[2] - lo[2], 1e-6f});
    const float cell = ext / res;
    std::unordered_map<long long, int32_t> cellId;
    std::vector<int32_t> remap(V);
    std::vector<float> sum;
    std::vector<int> cnt;
    for (int v = 0; v < V; ++v) {
        long long key = 0;
        for (int d = 0; d < 3; ++d) {
            long long q = static_cast<long long>((m.positions[3 * v + d] - lo[d]) / cell);
            q = std::min<long long>(q, res);
            key = key * (res + 1) + q;
        }
        auto it = cellId.find(key);
        int32_t id;
        if (it == cellId.end()) {
            id = static_cast<int32_t>(cnt.size());
            cellId.emplace(key, id);
            sum.insert(sum.end(), {0.f, 0.f, 0.f});
            cnt.push_back(0);
        } else {
            id = it->second;
        }
        remap[v] = id;
        for (int d = 0; d < 3; ++d) sum[3 * id + d] += m.positions[3 * v + d];
        cnt[id]++;
    }
    std::vector<float> pos(sum.size());
    for (size_t i = 0; i < cnt.size(); ++i)
        for (int d = 0; d < 3; ++d) pos[3 * i + d] = sum[3 * i + d] / cnt[i];
    std::vector<int32_t> idx;
    idx.reserve(m.indices.size());
    for (int32_t i : m.indices) idx.push_back(remap[i]);
    m = compact(pos, {}, idx);
}

std::vector<std::vector<int32_t>> neighbors(const Mesh& m) {
    std::vector<std::vector<int32_t>> nb(m.positions.size() / 3);
    for (size_t t = 0; t < m.indices.size(); t += 3) {
        for (int e = 0; e < 3; ++e) {
            const int32_t a = m.indices[t + e], b = m.indices[t + (e + 1) % 3];
            nb[a].push_back(b);
            nb[b].push_back(a);
        }
    }
    for (auto& n : nb) {
        std::sort(n.begin(), n.end());
        n.erase(std::unique(n.begin(), n.end()), n.end());
    }
    return nb;
}

void taubin(Mesh& m, int iters) {
    if (iters <= 0) return;
    const auto nb = neighbors(m);
    const int V = static_cast<int>(nb.size());
    std::vector<float> tmp(m.positions.size());
    for (int it = 0; it < 2 * iters; ++it) {
        const float k = (it % 2 == 0) ? 0.5f : -0.53f;
        for (int v = 0; v < V; ++v) {
            float avg[3] = {0, 0, 0};
            for (int32_t u : nb[v])
                for (int d = 0; d < 3; ++d) avg[d] += m.positions[3 * u + d];
            const float n = static_cast<float>(nb[v].size());
            for (int d = 0; d < 3; ++d) {
                const float p = m.positions[3 * v + d];
                tmp[3 * v + d] = n > 0 ? p + k * (avg[d] / n - p) : p;
            }
        }
        m.positions.swap(tmp);
    }
}

// Normais por area dos triangulos; orienta para concordar com as normais antigas (se houver).
void recomputeNormals(Mesh& m, const std::vector<float>& oldNormals) {
    std::vector<float> n(m.positions.size(), 0.f);
    const float* P = m.positions.data();
    for (size_t t = 0; t < m.indices.size(); t += 3) {
        const int32_t a = m.indices[t], b = m.indices[t + 1], c = m.indices[t + 2];
        float e1[3], e2[3];
        for (int d = 0; d < 3; ++d) {
            e1[d] = P[3 * b + d] - P[3 * a + d];
            e2[d] = P[3 * c + d] - P[3 * a + d];
        }
        const float f[3] = {e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2], e1[0] * e2[1] - e1[1] * e2[0]};
        for (int32_t v : {a, b, c})
            for (int d = 0; d < 3; ++d) n[3 * v + d] += f[d];
    }
    for (size_t v = 0; v < n.size() / 3; ++v) {
        float l = std::sqrt(n[3 * v] * n[3 * v] + n[3 * v + 1] * n[3 * v + 1] + n[3 * v + 2] * n[3 * v + 2]);
        if (l < 1e-20f) {  // vertice degenerado: qualquer normal valida
            n[3 * v] = 0.f; n[3 * v + 1] = 0.f; n[3 * v + 2] = 1.f;
            continue;
        }
        for (int d = 0; d < 3; ++d) n[3 * v + d] /= l;
    }
    // Se a malha inteira ficou "do avesso" em relacao as normais do campo, inverte os triangulos
    if (oldNormals.size() == n.size()) {
        double agree = 0;
        for (size_t i = 0; i < n.size(); ++i) agree += n[i] * oldNormals[i];
        if (agree < 0) {
            for (size_t t = 0; t < m.indices.size(); t += 3) std::swap(m.indices[t + 1], m.indices[t + 2]);
            for (float& x : n) x = -x;
        }
    }
    m.normals.swap(n);
}

}  // namespace

Mesh cleanMesh(const Mesh& in, const CleanOptions& opt) {
    Mesh m = compact(in.positions, in.normals, in.indices);
    if (opt.keepLargest) keepLargestComponent(m);
    const std::vector<float> fieldNormals = m.normals;
    if (opt.clusterRes > 0) {
        clusterSimplify(m, opt.clusterRes);
        if (opt.keepLargest) keepLargestComponent(m);
    }
    taubin(m, opt.smoothIters);
    recomputeNormals(m, opt.clusterRes > 0 ? std::vector<float>{} : fieldNormals);
    return m;
}

}  // namespace p3d
