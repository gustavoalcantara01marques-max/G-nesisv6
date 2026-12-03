#include "tools.h"

#include <algorithm>
#include <array>
#include <iterator>
#include <cmath>
#include <cstdio>
#include <numeric>
#include <queue>
#include <unordered_map>
#include <unordered_set>

namespace p3d {
namespace {

struct V3 {
    double x, y, z;
};
inline V3 sub(V3 a, V3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
inline V3 add(V3 a, V3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
inline V3 mul(V3 a, double s) { return {a.x * s, a.y * s, a.z * s}; }
inline V3 cross(V3 a, V3 b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
inline double dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline double len(V3 a) { return std::sqrt(dot(a, a)); }
inline V3 P(const float* p, int v) { return {p[3 * v], p[3 * v + 1], p[3 * v + 2]}; }

inline long long ekey(int a, int b) {
    return (static_cast<long long>(std::min(a, b)) << 32) | static_cast<unsigned int>(std::max(a, b));
}
inline long long dkey(int a, int b) { return (static_cast<long long>(a) << 32) | static_cast<unsigned int>(b); }

struct DSU {
    std::vector<int> p;
    explicit DSU(int n) : p(n) { std::iota(p.begin(), p.end(), 0); }
    int f(int x) {
        while (p[x] != x) {
            p[x] = p[p[x]];
            x = p[x];
        }
        return x;
    }
    void u(int a, int b) { p[f(a)] = f(b); }
};

double triArea(const float* pos, int a, int b, int c) {
    return 0.5 * len(cross(sub(P(pos, b), P(pos, a)), sub(P(pos, c), P(pos, a))));
}

// Grade uniforme de triangulos (cruzamentos, raios)
struct TriGrid {
    double lo[3], cell;
    int G[3];
    std::vector<std::vector<int>> cells;
    void build(const float* pos, int V, const int32_t* idx, int T, int perAxis) {
        double hi[3];
        for (int d = 0; d < 3; ++d) { lo[d] = 1e30; hi[d] = -1e30; }
        for (int v = 0; v < V; ++v)
            for (int d = 0; d < 3; ++d) { lo[d] = std::min(lo[d], (double)pos[3 * v + d]); hi[d] = std::max(hi[d], (double)pos[3 * v + d]); }
        double ext = 1e-9;
        for (int d = 0; d < 3; ++d) ext = std::max(ext, hi[d] - lo[d]);
        cell = ext / perAxis + 1e-12;
        for (int d = 0; d < 3; ++d) {
            lo[d] -= 1e-6;
            G[d] = std::max(1, std::min(perAxis + 1, static_cast<int>((hi[d] - lo[d]) / cell) + 1));
        }
        cells.assign(static_cast<size_t>(G[0]) * G[1] * G[2], {});
        for (int t = 0; t < T; ++t) {
            int c0[3], c1[3];
            for (int d = 0; d < 3; ++d) {
                double a = pos[3 * idx[3 * t] + d], b = pos[3 * idx[3 * t + 1] + d], c = pos[3 * idx[3 * t + 2] + d];
                c0[d] = clampc(static_cast<int>((std::min({a, b, c}) - lo[d]) / cell), d);
                c1[d] = clampc(static_cast<int>((std::max({a, b, c}) - lo[d]) / cell), d);
            }
            for (int i = c0[0]; i <= c1[0]; ++i)
                for (int j = c0[1]; j <= c1[1]; ++j)
                    for (int k = c0[2]; k <= c1[2]; ++k) cells[id(i, j, k)].push_back(t);
        }
    }
    int clampc(int c, int d) const { return std::max(0, std::min(G[d] - 1, c)); }
    size_t id(int i, int j, int k) const { return (static_cast<size_t>(i) * G[1] + j) * G[2] + k; }
};

// Raio x triangulo (Moller-Trumbore): t > 0 ou -1
double rayTri(V3 o, V3 d, V3 a, V3 b, V3 c) {
    const V3 e1 = sub(b, a), e2 = sub(c, a);
    const V3 p = cross(d, e2);
    const double det = dot(e1, p);
    if (std::fabs(det) < 1e-14) return -1;
    const double inv = 1.0 / det;
    const V3 s = sub(o, a);
    const double u = dot(s, p) * inv;
    if (u < -1e-9 || u > 1 + 1e-9) return -1;
    const V3 q = cross(s, e1);
    const double v = dot(d, q) * inv;
    if (v < -1e-9 || u + v > 1 + 1e-9) return -1;
    return dot(e2, q) * inv;
}

// Segmento [p,q] cruza o triangulo (fora das bordas)?
bool segTri(V3 p, V3 q, V3 a, V3 b, V3 c) {
    const V3 d = sub(q, p);
    const double t = rayTri(p, d, a, b, c);
    return t > 1e-7 && t < 1 - 1e-7;
}

bool triTri(const float* pos, const int32_t* A, const int32_t* B) {
    const V3 a[3] = {P(pos, A[0]), P(pos, A[1]), P(pos, A[2])};
    const V3 b[3] = {P(pos, B[0]), P(pos, B[1]), P(pos, B[2])};
    for (int e = 0; e < 3; ++e) {
        if (segTri(a[e], a[(e + 1) % 3], b[0], b[1], b[2])) return true;
        if (segTri(b[e], b[(e + 1) % 3], a[0], a[1], a[2])) return true;
    }
    return false;
}

}  // namespace

CMesh weld(const float* pos, const float* col, int V, const int32_t* idx, int T, float eps) {
    CMesh m;
    std::unordered_map<long long, int> map;
    map.reserve(static_cast<size_t>(V));
    std::vector<int> remap(V);
    const double inv = 1.0 / std::max(eps, 1e-9f);
    for (int v = 0; v < V; ++v) {
        const long long qx = std::llround(pos[3 * v] * inv), qy = std::llround(pos[3 * v + 1] * inv), qz = std::llround(pos[3 * v + 2] * inv);
        const long long key = ((qx & 0x1FFFFF) << 42) | ((qy & 0x1FFFFF) << 21) | (qz & 0x1FFFFF);
        auto it = map.find(key);
        if (it == map.end()) {
            const int n = m.V();
            map.emplace(key, n);
            remap[v] = n;
            for (int d = 0; d < 3; ++d) m.pos.push_back(pos[3 * v + d]);
            if (col) for (int d = 0; d < 3; ++d) m.col.push_back(col[3 * v + d]);
        } else {
            remap[v] = it->second;
        }
    }
    m.idx.reserve(static_cast<size_t>(T) * 3);
    for (int t = 0; t < T; ++t)
        for (int k = 0; k < 3; ++k) m.idx.push_back(remap[idx[3 * t + k]]);
    computeNormals(m);
    return m;
}

void computeNormals(CMesh& m) {
    const int V = m.V(), T = m.T();
    std::vector<double> n(static_cast<size_t>(V) * 3, 0.0);
    for (int t = 0; t < T; ++t) {
        const int a = m.idx[3 * t], b = m.idx[3 * t + 1], c = m.idx[3 * t + 2];
        const V3 f = cross(sub(P(m.pos.data(), b), P(m.pos.data(), a)), sub(P(m.pos.data(), c), P(m.pos.data(), a)));
        for (int v : {a, b, c}) { n[3 * v] += f.x; n[3 * v + 1] += f.y; n[3 * v + 2] += f.z; }
    }
    m.nor.assign(static_cast<size_t>(V) * 3, 0.f);
    for (int v = 0; v < V; ++v) {
        const double l = std::sqrt(n[3 * v] * n[3 * v] + n[3 * v + 1] * n[3 * v + 1] + n[3 * v + 2] * n[3 * v + 2]);
        if (l > 1e-20)
            for (int d = 0; d < 3; ++d) m.nor[3 * v + d] = static_cast<float>(n[3 * v + d] / l);
        else
            m.nor[3 * v + 1] = 1.f;
    }
}

std::vector<float> inspect(const float* pos, int V, const int32_t* idx, int T, long long maxPairs) {
    std::vector<float> r(INS_COUNT, 0.f);
    r[INS_TRIS] = static_cast<float>(T);
    r[INS_VERTS] = static_cast<float>(V);
    if (V == 0 || T == 0) return r;
    std::unordered_map<long long, int> und, dir;
    und.reserve(static_cast<size_t>(T) * 3);
    dir.reserve(static_cast<size_t>(T) * 3);
    std::unordered_set<long long> faces;
    DSU comp(V);
    double area = 0, lo[3] = {1e30, 1e30, 1e30}, hi[3] = {-1e30, -1e30, -1e30};
    int degenerate = 0, dupFaces = 0;
    for (int v = 0; v < V; ++v)
        for (int d = 0; d < 3; ++d) { lo[d] = std::min(lo[d], (double)pos[3 * v + d]); hi[d] = std::max(hi[d], (double)pos[3 * v + d]); }
    for (int t = 0; t < T; ++t) {
        int a = idx[3 * t], b = idx[3 * t + 1], c = idx[3 * t + 2];
        const double ar = triArea(pos, a, b, c);
        area += ar;
        if (a == b || b == c || a == c || ar < 1e-12) ++degenerate;
        int s[3] = {a, b, c};
        std::sort(s, s + 3);
        const long long fk = (static_cast<long long>(s[0]) * V + s[1]) * V + s[2];
        if (!faces.insert(fk).second) ++dupFaces;
        const int vs[3] = {a, b, c};
        for (int e = 0; e < 3; ++e) {
            const int p = vs[e], q = vs[(e + 1) % 3];
            und[ekey(p, q)]++;
            dir[dkey(p, q)]++;
            comp.u(p, q);
        }
    }
    int border = 0, nonManifold = 0, flipped = 0;
    DSU holes(V);
    std::vector<uint8_t> onBorder(V, 0);
    for (auto& kv : und) {
        const int a = static_cast<int>(kv.first >> 32), b = static_cast<int>(kv.first & 0xFFFFFFFF);
        if (kv.second == 1) {
            ++border;
            holes.u(a, b);
            onBorder[a] = onBorder[b] = 1;
        } else if (kv.second > 2) {
            ++nonManifold;
        } else {
            // duas faces: devem percorrer a aresta em sentidos opostos
            auto ab = dir.find(dkey(a, b));
            auto ba = dir.find(dkey(b, a));
            const int nab = ab == dir.end() ? 0 : ab->second, nba = ba == dir.end() ? 0 : ba->second;
            if (nab != 1 || nba != 1) ++flipped;
        }
    }
    int nHoles = 0;
    for (int v = 0; v < V; ++v)
        if (onBorder[v] && holes.f(v) == v) ++nHoles;
    // componentes, volume de cada um (sinal negativo = do avesso)
    std::unordered_map<int, int> compId;
    std::vector<double> compVol, compTris;
    for (int t = 0; t < T; ++t) {
        const int a = idx[3 * t], b = idx[3 * t + 1], c = idx[3 * t + 2];
        const int root = comp.f(a);
        auto it = compId.find(root);
        int ci;
        if (it == compId.end()) { ci = static_cast<int>(compVol.size()); compId.emplace(root, ci); compVol.push_back(0); compTris.push_back(0); }
        else ci = it->second;
        const V3 A = P(pos, a), B = P(pos, b), C = P(pos, c);
        compVol[ci] += dot(A, cross(B, C)) / 6.0;
        compTris[ci] += 1;
    }
    double vol = 0;
    int inverted = 0, small = 0;
    for (size_t i = 0; i < compVol.size(); ++i) {
        vol += compVol[i];
        if (compVol[i] < -1e-9) ++inverted;
        if (compVol.size() > 1 && compTris[i] < 0.01 * T) ++small;
    }
    // vertices duplicados (mesma posicao, indices diferentes)
    std::unordered_set<long long> seen;
    int dupV = 0;
    for (int v = 0; v < V; ++v) {
        const long long qx = std::llround(pos[3 * v] * 1e6), qy = std::llround(pos[3 * v + 1] * 1e6), qz = std::llround(pos[3 * v + 2] * 1e6);
        if (!seen.insert(((qx & 0x1FFFFF) << 42) | ((qy & 0x1FFFFF) << 21) | (qz & 0x1FFFFF)).second) ++dupV;
    }
    // faces que se atravessam (grade uniforme; pares que nao dividem vertice)
    long long tested = 0;
    int inter = 0;
    bool capped = false;
    {
        TriGrid g;
        g.build(pos, V, idx, T, std::max(8, std::min(96, static_cast<int>(std::cbrt(static_cast<double>(T)) * 1.2))));
        std::unordered_set<long long> pairs;
        std::vector<uint8_t> hit(T, 0);
        for (auto& cell : g.cells) {
            for (size_t i = 0; i < cell.size() && !capped; ++i)
                for (size_t j = i + 1; j < cell.size(); ++j) {
                    const int t1 = cell[i], t2 = cell[j];
                    const int32_t* A = idx + 3 * t1;
                    const int32_t* B = idx + 3 * t2;
                    bool share = false;
                    for (int x = 0; x < 3 && !share; ++x)
                        for (int y = 0; y < 3; ++y)
                            if (A[x] == B[y]) { share = true; break; }
                    if (share) continue;
                    if (!pairs.insert(ekey(t1, t2)).second) continue;
                    if (++tested > maxPairs) { capped = true; break; }
                    if (triTri(pos, A, B)) {
                        ++inter;
                        hit[t1] = hit[t2] = 1;
                    }
                }
            if (capped) break;
        }
    }
    r[INS_BORDER_EDGES] = static_cast<float>(border);
    r[INS_NONMANIFOLD_EDGES] = static_cast<float>(nonManifold);
    r[INS_HOLES] = static_cast<float>(nHoles);
    r[INS_DEGENERATE] = static_cast<float>(degenerate);
    r[INS_DUP_VERTS] = static_cast<float>(dupV);
    r[INS_DUP_FACES] = static_cast<float>(dupFaces);
    r[INS_COMPONENTS] = static_cast<float>(compVol.size());
    r[INS_FLIPPED_EDGES] = static_cast<float>(flipped);
    r[INS_INVERTED_COMPONENTS] = static_cast<float>(inverted);
    r[INS_INTERSECTIONS] = static_cast<float>(inter);
    r[INS_INTERSECT_CAPPED] = capped ? 1.f : 0.f;
    r[INS_AREA] = static_cast<float>(area);
    r[INS_VOLUME] = static_cast<float>(vol);
    r[INS_SIZE_X] = static_cast<float>(hi[0] - lo[0]);
    r[INS_SIZE_Y] = static_cast<float>(hi[1] - lo[1]);
    r[INS_SIZE_Z] = static_cast<float>(hi[2] - lo[2]);
    r[INS_SMALL_COMPONENTS] = static_cast<float>(small);
    return r;
}

std::string repair(CMesh& m, int maxHole, bool removeSmall) {
    char buf[512];
    // 1) junta vertices iguais
    CMesh w = weld(m.pos.data(), m.col.empty() ? nullptr : m.col.data(), m.V(), m.idx.data(), m.T(), 1e-6f);
    const int merged = m.V() - w.V();
    // 2) tira faces degeneradas e duplicadas
    std::vector<int32_t> idx;
    std::unordered_set<long long> faces;
    int removed = 0;
    const int V = w.V();
    for (int t = 0; t < w.T(); ++t) {
        const int a = w.idx[3 * t], b = w.idx[3 * t + 1], c = w.idx[3 * t + 2];
        int s[3] = {a, b, c};
        std::sort(s, s + 3);
        const long long fk = (static_cast<long long>(s[0]) * V + s[1]) * V + s[2];
        if (a == b || b == c || a == c || triArea(w.pos.data(), a, b, c) < 1e-14 || !faces.insert(fk).second) { ++removed; continue; }
        idx.push_back(a); idx.push_back(b); idx.push_back(c);
    }
    w.idx.swap(idx);
    int T = w.T();
    // 3) orientacao coerente (busca em largura pelas arestas com 2 faces)
    std::unordered_map<long long, std::vector<int>> edgeFaces;
    for (int t = 0; t < T; ++t)
        for (int e = 0; e < 3; ++e) edgeFaces[ekey(w.idx[3 * t + e], w.idx[3 * t + (e + 1) % 3])].push_back(t);
    std::vector<int> compOf(T, -1);
    std::vector<uint8_t> turned(T, 0);
    int comps = 0;
    auto hasDir = [&](int t, int a, int b) {
        for (int e = 0; e < 3; ++e)
            if (w.idx[3 * t + e] == a && w.idx[3 * t + (e + 1) % 3] == b) return true;
        return false;
    };
    for (int s0 = 0; s0 < T; ++s0) {
        if (compOf[s0] >= 0) continue;
        std::queue<int> q;
        q.push(s0);
        compOf[s0] = comps;
        while (!q.empty()) {
            const int t = q.front();
            q.pop();
            for (int e = 0; e < 3; ++e) {
                const int a = w.idx[3 * t + e], b = w.idx[3 * t + (e + 1) % 3];
                const auto& lst = edgeFaces[ekey(a, b)];
                if (lst.size() != 2) continue;
                const int o = lst[0] == t ? lst[1] : lst[0];
                if (compOf[o] >= 0) continue;
                compOf[o] = comps;
                if (hasDir(o, a, b)) {  // mesmo sentido: vira o vizinho
                    std::swap(w.idx[3 * o + 1], w.idx[3 * o + 2]);
                    turned[o] ^= 1;
                }
                q.push(o);
            }
        }
        ++comps;
    }
    // 4) componentes do avesso (volume negativo) e componentes pequenos
    std::vector<double> vol(comps, 0.0), tris(comps, 0.0);
    for (int t = 0; t < T; ++t) {
        const V3 A = P(w.pos.data(), w.idx[3 * t]), B = P(w.pos.data(), w.idx[3 * t + 1]), C = P(w.pos.data(), w.idx[3 * t + 2]);
        vol[compOf[t]] += dot(A, cross(B, C)) / 6.0;
        tris[compOf[t]] += 1;
    }
    int inverted = 0, dropped = 0;
    for (int c = 0; c < comps; ++c) if (vol[c] < -1e-12) ++inverted;
    std::vector<int32_t> kept;
    int flips = 0;
    for (int t = 0; t < T; ++t) {
        const int c = compOf[t];
        if (removeSmall && comps > 1 && tris[c] < 0.01 * T) { ++dropped; continue; }
        if (vol[c] < -1e-12) { std::swap(w.idx[3 * t + 1], w.idx[3 * t + 2]); turned[t] ^= 1; }
        flips += turned[t];
        kept.push_back(w.idx[3 * t]); kept.push_back(w.idx[3 * t + 1]); kept.push_back(w.idx[3 * t + 2]);
    }
    w.idx.swap(kept);
    T = w.T();
    // 5) fecha buracos pequenos: arestas de borda a->b viram o laco b->a, preenchido em leque
    std::unordered_map<long long, int> dircount;
    for (int t = 0; t < T; ++t)
        for (int e = 0; e < 3; ++e) dircount[dkey(w.idx[3 * t + e], w.idx[3 * t + (e + 1) % 3])]++;
    std::unordered_map<int, std::vector<int>> next;
    for (auto& kv : dircount) {
        const int a = static_cast<int>(kv.first >> 32), b = static_cast<int>(kv.first & 0xFFFFFFFF);
        if (dircount.find(dkey(b, a)) == dircount.end()) next[b].push_back(a);
    }
    int filled = 0, big = 0;
    std::unordered_set<int> visited;
    for (auto& kv : next) {
        const int start = kv.first;
        if (visited.count(start) || kv.second.size() != 1) continue;
        std::vector<int> loop;
        int cur = start;
        bool ok = true;
        while (true) {
            loop.push_back(cur);
            visited.insert(cur);
            auto it = next.find(cur);
            if (it == next.end() || it->second.size() != 1) { ok = false; break; }
            cur = it->second[0];
            if (cur == start) break;
            if (visited.count(cur) || static_cast<int>(loop.size()) > maxHole) { ok = false; break; }
        }
        if (!ok || loop.size() < 3) { if (loop.size() > static_cast<size_t>(maxHole)) ++big; continue; }
        V3 c{0, 0, 0};
        for (int v : loop) c = add(c, P(w.pos.data(), v));
        c = mul(c, 1.0 / loop.size());
        const int nv = w.V();
        w.pos.push_back(static_cast<float>(c.x)); w.pos.push_back(static_cast<float>(c.y)); w.pos.push_back(static_cast<float>(c.z));
        if (!w.col.empty()) {
            float cc[3] = {0, 0, 0};
            for (int v : loop) for (int d = 0; d < 3; ++d) cc[d] += w.col[3 * v + d] / loop.size();
            for (int d = 0; d < 3; ++d) w.col.push_back(cc[d]);
        }
        for (size_t i = 0; i < loop.size(); ++i) {
            w.idx.push_back(loop[i]);
            w.idx.push_back(loop[(i + 1) % loop.size()]);
            w.idx.push_back(nv);
        }
        ++filled;
    }
    computeNormals(w);
    m = std::move(w);
    std::snprintf(buf, sizeof buf,
                  "%d vertices juntados, %d faces ruins tiradas, %d faces desviradas (%d partes do avesso), %d buracos fechados%s%s",
                  merged, removed, flips, inverted, filled, big ? " (alguns grandes demais para fechar)" : "",
                  dropped ? ", pedacos soltos tirados" : "");
    return buf;
}

// ───────────────────────── simplificacao QEM ─────────────────────────

namespace {
struct Quadric {
    double a[10] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    void addPlane(double nx, double ny, double nz, double d, double w) {
        a[0] += w * nx * nx; a[1] += w * nx * ny; a[2] += w * nx * nz; a[3] += w * nx * d;
        a[4] += w * ny * ny; a[5] += w * ny * nz; a[6] += w * ny * d;
        a[7] += w * nz * nz; a[8] += w * nz * d; a[9] += w * d * d;
    }
    void add(const Quadric& q) { for (int i = 0; i < 10; ++i) a[i] += q.a[i]; }
    double eval(V3 p) const {
        const double x = p.x, y = p.y, z = p.z;
        return a[0] * x * x + 2 * a[1] * x * y + 2 * a[2] * x * z + 2 * a[3] * x + a[4] * y * y + 2 * a[5] * y * z +
               2 * a[6] * y + a[7] * z * z + 2 * a[8] * z + a[9];
    }
};
struct Cand {
    double cost;
    int a, b, sa, sb;
    V3 p;
    bool operator<(const Cand& o) const { return cost > o.cost; }
};
}  // namespace

std::string decimate(CMesh& m, int targetTris) {
    char buf[256];
    const int V = m.V();
    int T = m.T();
    const int startT = T;
    if (T <= targetTris || V < 4) return "nada a simplificar";
    std::vector<V3> pos(V);
    for (int v = 0; v < V; ++v) pos[v] = P(m.pos.data(), v);
    std::vector<std::array<int, 3>> tri(T);
    for (int t = 0; t < T; ++t) tri[t] = {m.idx[3 * t], m.idx[3 * t + 1], m.idx[3 * t + 2]};
    std::vector<uint8_t> deadT(T, 0), deadV(V, 0);
    std::vector<std::vector<int>> vf(V);
    for (int t = 0; t < T; ++t) for (int k = 0; k < 3; ++k) vf[tri[t][k]].push_back(t);
    std::vector<Quadric> Q(V);
    std::unordered_map<long long, int> ecount;
    for (int t = 0; t < T; ++t) {
        const V3 a = pos[tri[t][0]], b = pos[tri[t][1]], c = pos[tri[t][2]];
        V3 n = cross(sub(b, a), sub(c, a));
        const double l = len(n);
        if (l < 1e-20) continue;
        n = mul(n, 1.0 / l);
        const double d = -dot(n, a);
        for (int k = 0; k < 3; ++k) Q[tri[t][k]].addPlane(n.x, n.y, n.z, d, l * 0.5);
        for (int e = 0; e < 3; ++e) ecount[ekey(tri[t][e], tri[t][(e + 1) % 3])]++;
    }
    // bordas: plano perpendicular com peso alto (nao encolhe a borda)
    std::vector<uint8_t> border(V, 0);
    for (int t = 0; t < T; ++t)
        for (int e = 0; e < 3; ++e) {
            const int a = tri[t][e], b = tri[t][(e + 1) % 3];
            if (ecount[ekey(a, b)] != 1) continue;
            border[a] = border[b] = 1;
            const V3 A = pos[a], B = pos[b], C = pos[tri[t][(e + 2) % 3]];
            const V3 fn = cross(sub(B, A), sub(C, A));
            V3 n = cross(sub(B, A), fn);
            const double l = len(n);
            if (l < 1e-20) continue;
            n = mul(n, 1.0 / l);
            const double w = 1000.0 * len(sub(B, A));
            Q[a].addPlane(n.x, n.y, n.z, -dot(n, A), w);
            Q[b].addPlane(n.x, n.y, n.z, -dot(n, A), w);
        }
    std::vector<int> stamp(V, 0);
    std::priority_queue<Cand> heap;
    auto push = [&](int a, int b) {
        if (a == b || deadV[a] || deadV[b]) return;
        Quadric q = Q[a];
        q.add(Q[b]);
        const V3 mid = mul(add(pos[a], pos[b]), 0.5);
        V3 best = mid;
        double bc = q.eval(mid);
        for (const V3& c : {pos[a], pos[b]}) {
            const double v = q.eval(c);
            if (v < bc) { bc = v; best = c; }
        }
        heap.push({bc, a, b, stamp[a], stamp[b], best});
    };
    for (auto& kv : ecount) push(static_cast<int>(kv.first >> 32), static_cast<int>(kv.first & 0xFFFFFFFF));
    auto neighbors = [&](int v, std::vector<int>& out) {
        out.clear();
        for (int t : vf[v]) {
            if (deadT[t]) continue;
            for (int k = 0; k < 3; ++k) if (tri[t][k] != v) out.push_back(tri[t][k]);
        }
        std::sort(out.begin(), out.end());
        out.erase(std::unique(out.begin(), out.end()), out.end());
    };
    std::vector<int> na, nb, common;
    int collapses = 0;
    while (T > targetTris && !heap.empty()) {
        Cand c = heap.top();
        heap.pop();
        if (deadV[c.a] || deadV[c.b] || stamp[c.a] != c.sa || stamp[c.b] != c.sb) continue;
        const int a = c.a, b = c.b;
        // faces da aresta
        int shared = 0;
        for (int t : vf[a]) {
            if (deadT[t]) continue;
            for (int k = 0; k < 3; ++k) if (tri[t][k] == b) { ++shared; break; }
        }
        if (shared == 0) continue;
        // condicao do elo: vizinhos em comum = faces da aresta (senao vira nao-manifold)
        neighbors(a, na);
        neighbors(b, nb);
        common.clear();
        std::set_intersection(na.begin(), na.end(), nb.begin(), nb.end(), std::back_inserter(common));
        if (static_cast<int>(common.size()) != shared) continue;
        if (border[a] && border[b] && shared != 1) continue;
        // sem dobras: as faces que sobram nao podem virar
        bool fold = false;
        for (int v : {a, b}) {
            for (int t : vf[v]) {
                if (deadT[t]) continue;
                bool hasBoth = false;
                for (int k = 0; k < 3; ++k) if (tri[t][k] == (v == a ? b : a)) hasBoth = true;
                if (hasBoth) continue;
                V3 p[3];
                for (int k = 0; k < 3; ++k) p[k] = pos[tri[t][k]];
                const V3 n0 = cross(sub(p[1], p[0]), sub(p[2], p[0]));
                for (int k = 0; k < 3; ++k) if (tri[t][k] == v) p[k] = c.p;
                const V3 n1 = cross(sub(p[1], p[0]), sub(p[2], p[0]));
                const double l0 = len(n0), l1 = len(n1);
                if (l1 < 1e-14 || dot(n0, n1) < 0.3 * l0 * l1) { fold = true; break; }
            }
            if (fold) break;
        }
        if (fold) continue;
        // junta b em a
        pos[a] = c.p;
        Q[a].add(Q[b]);
        border[a] = border[a] | border[b];
        if (!m.col.empty())
            for (int d = 0; d < 3; ++d) m.col[3 * a + d] = 0.5f * (m.col[3 * a + d] + m.col[3 * b + d]);
        for (int t : vf[b]) {
            if (deadT[t]) continue;
            bool hasA = false;
            for (int k = 0; k < 3; ++k) if (tri[t][k] == a) hasA = true;
            if (hasA) { deadT[t] = 1; --T; continue; }
            for (int k = 0; k < 3; ++k) if (tri[t][k] == b) tri[t][k] = a;
            vf[a].push_back(t);
        }
        deadV[b] = 1;
        vf[b].clear();
        ++stamp[a];
        ++collapses;
        neighbors(a, na);
        for (int n : na) { ++stamp[n]; }
        for (int n : na) {
            neighbors(n, nb);
            for (int x : nb) push(n, x);
        }
    }
    // compacta
    std::vector<int> remap(V, -1);
    CMesh out;
    for (int t = 0; t < static_cast<int>(tri.size()); ++t) {
        if (deadT[t]) continue;
        for (int k = 0; k < 3; ++k) {
            const int v = tri[t][k];
            if (remap[v] < 0) {
                remap[v] = out.V();
                out.pos.push_back(static_cast<float>(pos[v].x));
                out.pos.push_back(static_cast<float>(pos[v].y));
                out.pos.push_back(static_cast<float>(pos[v].z));
                if (!m.col.empty()) for (int d = 0; d < 3; ++d) out.col.push_back(m.col[3 * v + d]);
            }
            out.idx.push_back(remap[v]);
        }
    }
    computeNormals(out);
    m = std::move(out);
    std::snprintf(buf, sizeof buf, "%d -> %d triangulos (%d juncoes)", startT, m.T(), collapses);
    return buf;
}

// ───────────────────────── impressao 3D ─────────────────────────

std::vector<float> overhangs(const CMesh& m, float maxDeg, std::vector<float>& per) {
    const int V = m.V(), T = m.T();
    per.assign(V, 0.f);
    double ylo = 1e30;
    for (int v = 0; v < V; ++v) ylo = std::min(ylo, (double)m.pos[3 * v + 1]);
    double ext = 0;
    for (int d = 0; d < 3; ++d) {
        double lo = 1e30, hi = -1e30;
        for (int v = 0; v < V; ++v) { lo = std::min(lo, (double)m.pos[3 * v + d]); hi = std::max(hi, (double)m.pos[3 * v + d]); }
        ext = std::max(ext, hi - lo);
    }
    const double bed = ylo + 0.01 * ext;
    const double lim = std::sin((90.0 - maxDeg) * 3.14159265358979 / 180.0);  // -n.y acima disso = suspenso
    double area = 0, proj = 0;
    for (int t = 0; t < T; ++t) {
        const int a = m.idx[3 * t], b = m.idx[3 * t + 1], c = m.idx[3 * t + 2];
        V3 n = cross(sub(P(m.pos.data(), b), P(m.pos.data(), a)), sub(P(m.pos.data(), c), P(m.pos.data(), a)));
        const double l = len(n);
        if (l < 1e-20) continue;
        n = mul(n, 1.0 / l);
        const double ymin = std::min({m.pos[3 * a + 1], m.pos[3 * b + 1], m.pos[3 * c + 1]});
        if (-n.y > lim && ymin > bed) {
            area += 0.5 * l;
            proj += 0.5 * l * (-n.y);
            per[a] = per[b] = per[c] = 1.f;
        }
    }
    return {static_cast<float>(area), static_cast<float>(proj)};
}

std::vector<float> thickness(const CMesh& m, float minThick, std::vector<float>& per) {
    const int V = m.V(), T = m.T();
    per.assign(V, -1.f);
    if (V == 0 || T == 0) return {0.f, 0.f, 0.f};
    TriGrid g;
    g.build(m.pos.data(), V, m.idx.data(), T, std::max(8, std::min(80, static_cast<int>(std::cbrt(static_cast<double>(T)) * 1.0))));
    std::vector<std::vector<int>> vfaces(V);
    for (int t = 0; t < T; ++t) for (int k = 0; k < 3; ++k) vfaces[m.idx[3 * t + k]].push_back(t);
    std::vector<int> mark(T, -1);
    double sum = 0, mn = 1e30;
    int cnt = 0, thin = 0;
    for (int v = 0; v < V; ++v) {
        const V3 n = P(m.nor.data(), v);
        if (len(n) < 0.5) continue;
        const V3 d = mul(n, -1.0);
        const V3 o = add(P(m.pos.data(), v), mul(d, 1e-5));
        for (int t : vfaces[v]) mark[t] = v;
        // DDA na grade
        int c[3];
        double tMax[3], tDelta[3];
        int stepc[3];
        const double od[3] = {o.x, o.y, o.z}, dd[3] = {d.x, d.y, d.z};
        for (int k = 0; k < 3; ++k) {
            c[k] = g.clampc(static_cast<int>((od[k] - g.lo[k]) / g.cell), k);
            if (std::fabs(dd[k]) < 1e-12) { stepc[k] = 0; tMax[k] = 1e30; tDelta[k] = 1e30; continue; }
            stepc[k] = dd[k] > 0 ? 1 : -1;
            const double bound = g.lo[k] + (c[k] + (dd[k] > 0 ? 1 : 0)) * g.cell;
            tMax[k] = (bound - od[k]) / dd[k];
            tDelta[k] = g.cell / std::fabs(dd[k]);
        }
        double best = 1e30;
        for (int steps = 0; steps < 3 * 200; ++steps) {
            for (int t : g.cells[g.id(c[0], c[1], c[2])]) {
                if (mark[t] == v) continue;
                const double h = rayTri(o, d, P(m.pos.data(), m.idx[3 * t]), P(m.pos.data(), m.idx[3 * t + 1]), P(m.pos.data(), m.idx[3 * t + 2]));
                if (h > 1e-6 && h < best) best = h;
            }
            const int k = (tMax[0] < tMax[1]) ? (tMax[0] < tMax[2] ? 0 : 2) : (tMax[1] < tMax[2] ? 1 : 2);
            if (best <= tMax[k]) break;
            if (stepc[k] == 0) break;
            c[k] += stepc[k];
            if (c[k] < 0 || c[k] >= g.G[k]) break;
            tMax[k] += tDelta[k];
        }
        if (best < 1e29) {
            per[v] = static_cast<float>(best);
            sum += best;
            mn = std::min(mn, best);
            ++cnt;
            if (best < minThick) ++thin;
        }
    }
    return {cnt ? static_cast<float>(mn) : 0.f, cnt ? static_cast<float>(sum / cnt) : 0.f, cnt ? static_cast<float>(thin) / cnt : 0.f};
}

// ───────────────────────── textura projetada ─────────────────────────

void projectImage(const float* pos, int V, const int32_t* idx, int T, const uint32_t* argb, const uint8_t* mask, int w, int h,
                  const float* pts, int n, std::vector<float>& out) {
    out.assign(static_cast<size_t>(n) * 4, 0.f);
    if (V == 0 || T == 0 || w < 8 || h < 8) return;
    // enquadramento: malha vista de frente (u = -x, v = y) no retangulo da mascara (igual a silhouetteIoU)
    double ulo = 1e30, uhi = -1e30, vlo = 1e30, vhi = -1e30;
    for (int i = 0; i < V; ++i) {
        ulo = std::min(ulo, -(double)pos[3 * i]); uhi = std::max(uhi, -(double)pos[3 * i]);
        vlo = std::min(vlo, (double)pos[3 * i + 1]); vhi = std::max(vhi, (double)pos[3 * i + 1]);
    }
    int mx0 = w, mx1 = -1, my0 = h, my1 = -1;
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x)
            if (mask[static_cast<size_t>(y) * w + x]) { mx0 = std::min(mx0, x); mx1 = std::max(mx1, x); my0 = std::min(my0, y); my1 = std::max(my1, y); }
    if (mx1 < 0) return;
    const double side = std::max(uhi - ulo, vhi - vlo), mside = std::max(mx1 + 1 - mx0, my1 + 1 - my0);
    if (side <= 0) return;
    const double s = mside / side, cu = 0.5 * (ulo + uhi), cv = 0.5 * (vlo + vhi);
    const double cx = 0.5 * (mx0 + mx1 + 1), cy = 0.5 * (my0 + my1 + 1);
    auto toPix = [&](const float* p, double& px, double& py) {
        px = cx + (-p[0] - cu) * s;
        py = cy - (p[1] - cv) * s;
    };
    std::vector<float> zb(static_cast<size_t>(w) * h, 1e30f);
    std::vector<int> tid(static_cast<size_t>(w) * h, -1);
    for (int t = 0; t < T; ++t) {
        double X[3], Y[3], Z[3];
        for (int k = 0; k < 3; ++k) { const float* p = pos + 3 * idx[3 * t + k]; toPix(p, X[k], Y[k]); Z[k] = p[2]; }
        const double area = (X[1] - X[0]) * (Y[2] - Y[0]) - (Y[1] - Y[0]) * (X[2] - X[0]);
        if (std::fabs(area) < 1e-12) continue;
        const int x0 = std::max(0, (int)std::floor(std::min({X[0], X[1], X[2]})));
        const int x1 = std::min(w - 1, (int)std::ceil(std::max({X[0], X[1], X[2]})));
        const int y0 = std::max(0, (int)std::floor(std::min({Y[0], Y[1], Y[2]})));
        const int y1 = std::min(h - 1, (int)std::ceil(std::max({Y[0], Y[1], Y[2]})));
        for (int py = y0; py <= y1; ++py)
            for (int px = x0; px <= x1; ++px) {
                const double fx = px + 0.5, fy = py + 0.5;
                const double w0 = ((X[2] - X[1]) * (fy - Y[1]) - (Y[2] - Y[1]) * (fx - X[1])) / area;
                const double w1 = ((X[0] - X[2]) * (fy - Y[2]) - (Y[0] - Y[2]) * (fx - X[2])) / area;
                const double w2 = 1 - w0 - w1;
                if (w0 < 0 || w1 < 0 || w2 < 0) continue;
                const double z = w0 * Z[0] + w1 * Z[1] + w2 * Z[2];
                const size_t q = static_cast<size_t>(py) * w + px;
                if (z < zb[q]) { zb[q] = static_cast<float>(z); tid[q] = t; }
            }
    }
    const double eps = 0.02 * side;
    for (int i = 0; i < n; ++i) {
        double px, py;
        toPix(pts + 3 * i, px, py);
        const int ix = static_cast<int>(px), iy = static_cast<int>(py);
        if (ix < 1 || iy < 1 || ix >= w - 1 || iy >= h - 1) continue;
        const size_t q = static_cast<size_t>(iy) * w + ix;
        if (!mask[q] || tid[q] < 0) continue;
        if (pts[3 * i + 2] > zb[q] + eps) continue;  // escondido atras de outra parte
        const int t = tid[q];
        const V3 A = P(pos, idx[3 * t]), B = P(pos, idx[3 * t + 1]), C = P(pos, idx[3 * t + 2]);
        V3 nn = cross(sub(B, A), sub(C, A));
        const double l = len(nn);
        if (l < 1e-20) continue;
        const double facing = -nn.z / l;  // camera em -z
        const double wgt = std::max(0.0, std::min(1.0, (facing - 0.3) / 0.45));
        if (wgt <= 0) continue;
        // bilinear
        const double fx = px - 0.5, fy = py - 0.5;
        const int x0 = std::max(0, std::min(w - 2, (int)std::floor(fx))), y0 = std::max(0, std::min(h - 2, (int)std::floor(fy)));
        const double ax = std::max(0.0, std::min(1.0, fx - x0)), ay = std::max(0.0, std::min(1.0, fy - y0));
        double rgb[3] = {0, 0, 0};
        const double wts[4] = {(1 - ax) * (1 - ay), ax * (1 - ay), (1 - ax) * ay, ax * ay};
        const uint32_t px4[4] = {argb[static_cast<size_t>(y0) * w + x0], argb[static_cast<size_t>(y0) * w + x0 + 1],
                                 argb[static_cast<size_t>(y0 + 1) * w + x0], argb[static_cast<size_t>(y0 + 1) * w + x0 + 1]};
        for (int k = 0; k < 4; ++k) {
            rgb[0] += wts[k] * ((px4[k] >> 16) & 0xFF);
            rgb[1] += wts[k] * ((px4[k] >> 8) & 0xFF);
            rgb[2] += wts[k] * (px4[k] & 0xFF);
        }
        for (int d = 0; d < 3; ++d) out[4 * i + d] = static_cast<float>(rgb[d] / 255.0);
        out[4 * i + 3] = static_cast<float>(wgt);
    }
}

// ───────────────────────── dividir para a mesa da impressora ─────────────────────────

void pieceField(const float* f, int R, const float* lo, const float* hi, int nx, int ny, int nz, int ix, int iy, int iz,
                float pinR, float tol, std::vector<float>& out) {
    const size_t N = static_cast<size_t>(R) * R * R;
    out.assign(N, -8.f);
    const double h = 2.0 / (R - 1);
    const int n[3] = {std::max(1, nx), std::max(1, ny), std::max(1, nz)};
    const int ii[3] = {ix, iy, iz};
    double b0[3], b1[3];
    for (int d = 0; d < 3; ++d) {
        const double step = (hi[d] - lo[d]) / n[d];
        b0[d] = ii[d] == 0 ? -1e9 : lo[d] + ii[d] * step;
        b1[d] = ii[d] == n[d] - 1 ? 1e9 : lo[d] + (ii[d] + 1) * step;
    }
    auto coord = [&](int i) { return -1.0 + i * h; };
    // pinos: um por face de corte, no centro da secao (quem fica do lado "de baixo" ganha o pino)
    struct Pin { int axis; double plane, c[3]; bool peg; };
    std::vector<Pin> pins;
    if (pinR > 0) {
        for (int d = 0; d < 3; ++d) {
            for (int side = 0; side < 2; ++side) {
                const bool lower = side == 1;  // face de cima desta peca: ela e a "de baixo" deste corte
                if (lower && ii[d] == n[d] - 1) continue;
                if (!lower && ii[d] == 0) continue;
                const double plane = lower ? b1[d] : b0[d];
                const int pi = static_cast<int>(std::lround((plane + 1.0) / h));
                if (pi < 1 || pi >= R - 1) continue;
                // secao no plano, dentro da faixa desta peca nos outros eixos
                double sx = 0, sy = 0, cnt = 0;
                const int a1 = (d + 1) % 3, a2 = (d + 2) % 3;
                for (int u = 0; u < R; ++u) {
                    const double cu = coord(u);
                    if (cu < b0[a1] || cu > b1[a1]) continue;
                    for (int v = 0; v < R; ++v) {
                        const double cv = coord(v);
                        if (cv < b0[a2] || cv > b1[a2]) continue;
                        int g[3];
                        g[d] = pi; g[a1] = u; g[a2] = v;
                        if (f[(static_cast<size_t>(g[0]) * R + g[1]) * R + g[2]] > 0) { sx += cu; sy += cv; cnt += 1; }
                    }
                }
                const double areaVox = cnt;
                const double need = 3.14159 * (2.2 * pinR / h) * (2.2 * pinR / h);
                if (areaVox < need) continue;
                Pin p;
                p.axis = d;
                p.plane = plane;
                p.c[d] = plane;
                p.c[a1] = sx / cnt;
                p.c[a2] = sy / cnt;
                // o centro tem de estar dentro do material
                int g[3];
                g[d] = pi;
                g[a1] = static_cast<int>(std::lround((p.c[a1] + 1) / h));
                g[a2] = static_cast<int>(std::lround((p.c[a2] + 1) / h));
                if (f[(static_cast<size_t>(g[0]) * R + g[1]) * R + g[2]] < pinR / h) continue;
                p.peg = lower;
                pins.push_back(p);
            }
        }
    }
    const double L = 3.0 * pinR;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const size_t q = (static_cast<size_t>(i) * R + j) * R + k;
                const double x[3] = {coord(i), coord(j), coord(k)};
                double box = 1e9;
                for (int d = 0; d < 3; ++d) box = std::min(box, std::min(x[d] - b0[d], b1[d] - x[d]));
                double v = std::min(static_cast<double>(f[q]), box / h);
                for (const Pin& p : pins) {
                    const int d = p.axis, a1 = (d + 1) % 3, a2 = (d + 2) % 3;
                    const double r = std::sqrt((x[a1] - p.c[a1]) * (x[a1] - p.c[a1]) + (x[a2] - p.c[a2]) * (x[a2] - p.c[a2]));
                    // eixo: o pino sai da peca de baixo para dentro da de cima (lado + do eixo)
                    const double ax = x[d] - p.plane;
                    if (p.peg) {
                        const double inside = std::min(pinR - r, std::min(ax + L, L - ax)) / h;
                        v = std::max(v, inside);
                    } else {
                        const double hole = std::min(pinR + tol - r, std::min(ax + tol, L + tol - ax)) / h;
                        v = std::min(v, -hole);
                    }
                }
                out[q] = static_cast<float>(std::max(-8.0, std::min(8.0, v)));
            }
}


std::string opScaleRegion(float* f, uint8_t* labels, int R, const float* p, int np) {
    if (np < 9) return "escala de parte: parametros faltando";
    const double h = 2.0 / (R - 1);
    double c[3], hs[3], k[3];
    for (int d = 0; d < 3; ++d) {
        c[d] = p[d];
        hs[d] = std::max(2 * h, std::fabs((double)p[3 + d]));
        k[d] = std::max(0.25, std::min(4.0, (double)p[6 + d]));
    }
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<float> src(f, f + N);
    std::vector<uint8_t> lsrc;
    if (labels) lsrc.assign(labels, labels + N);
    auto sample = [&](double x, double y, double z, uint8_t* lab) -> float {
        const double gx = (x + 1) / h, gy = (y + 1) / h, gz = (z + 1) / h;
        if (gx < 0 || gy < 0 || gz < 0 || gx > R - 1 || gy > R - 1 || gz > R - 1) return -8.f;
        const int i = std::min(R - 2, (int)gx), j = std::min(R - 2, (int)gy), l = std::min(R - 2, (int)gz);
        const double a = gx - i, b = gy - j, e = gz - l;
        auto F = [&](int di, int dj, int dk) { return (double)src[(static_cast<size_t>(i + di) * R + j + dj) * R + l + dk]; };
        const double v = ((F(0, 0, 0) * (1 - e) + F(0, 0, 1) * e) * (1 - b) + (F(0, 1, 0) * (1 - e) + F(0, 1, 1) * e) * b) * (1 - a) +
                         ((F(1, 0, 0) * (1 - e) + F(1, 0, 1) * e) * (1 - b) + (F(1, 1, 0) * (1 - e) + F(1, 1, 1) * e) * b) * a;
        if (lab && !lsrc.empty()) *lab = lsrc[(static_cast<size_t>(std::lround(gx)) * R + std::lround(gy)) * R + std::lround(gz)];
        return static_cast<float>(v);
    };
    long long changed = 0;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int l = 0; l < R; ++l) {
                const double x[3] = {-1 + i * h, -1 + j * h, -1 + l * h};
                bool inOld = true, inNew = true;
                double s[3];
                for (int d = 0; d < 3; ++d) {
                    if (std::fabs(x[d] - c[d]) > hs[d]) inOld = false;
                    s[d] = c[d] + (x[d] - c[d]) / k[d];
                    if (std::fabs(s[d] - c[d]) > hs[d]) inNew = false;
                }
                if (!inOld && !inNew) continue;
                const size_t q = (static_cast<size_t>(i) * R + j) * R + l;
                // dentro da caixa antiga: o material original sai (vira a copia escalada)
                float v = inOld ? -8.f : src[q];
                if (inNew) {
                    uint8_t lab = 0;
                    const float sv = sample(s[0], s[1], s[2], &lab);
                    if (sv > v) {
                        v = sv;
                        if (labels && sv > 0) labels[q] = lab;
                    }
                }
                if (v != f[q]) ++changed;
                f[q] = v;
            }
    char buf[160];
    std::snprintf(buf, sizeof buf, "parte em (%.2f %.2f %.2f) escalada x%.2f x%.2f x%.2f (%lld voxels)", c[0], c[1], c[2], k[0], k[1], k[2], changed);
    return buf;
}

}  // namespace p3d
