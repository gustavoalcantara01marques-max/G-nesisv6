// Naive Surface Nets: gera um vertice por celula cortada pela superficie
// e um quad por aresta da grade que cruza a superficie.
// Nao precisa de tabelas como o marching cubes e gera malhas mais suaves.
#include "surfacenets.h"

#include <algorithm>
#include <cmath>

namespace p3d {

namespace {
// Bits do indice do canto: x = bit0, y = bit1, z = bit2
const int kCorner[8][3] = {{0, 0, 0}, {1, 0, 0}, {0, 1, 0}, {1, 1, 0},
                           {0, 0, 1}, {1, 0, 1}, {0, 1, 1}, {1, 1, 1}};
const int kEdge[12][2] = {{0, 1}, {2, 3}, {4, 5}, {6, 7},   // ao longo de x
                          {0, 2}, {1, 3}, {4, 6}, {5, 7},   // ao longo de y
                          {0, 4}, {1, 5}, {2, 6}, {3, 7}};  // ao longo de z

inline size_t gid(int i, int j, int k, int R) {
    return (static_cast<size_t>(i) * R + j) * R + k;
}

// Uma face da grade (2x2 pontos) e xadrez quando os cantos de dentro estao so na diagonal.
// Ela faz 4 quads dividirem a mesma aresta da malha (aresta nao-manifold).
inline bool checker(bool a, bool b, bool c, bool d) {  // a b / c d (a-d e b-c sao as diagonais)
    return a == d && b == c && a != b;
}

// Percorre as faces perpendiculares a um eixo. Se fix, poe dentro o canto de fora mais perto de iso.
int checkerPass(float* f, int R, float iso, bool fix) {
    int count = 0;
    const size_t sI = static_cast<size_t>(R) * R, sJ = R, sK = 1;
    const size_t steps[3][2] = {{sJ, sK}, {sI, sK}, {sI, sJ}};  // eixos que formam a face, para cada normal
    const float inside = iso + 1e-3f;
    for (int axis = 0; axis < 3; ++axis) {
        const size_t u = steps[axis][0], v = steps[axis][1];
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    // a face comeca no ponto (i,j,k) e anda +1 nos dois eixos dela
                    const int c[3] = {i, j, k};
                    const int ua = axis == 0 ? 1 : 0, va = axis == 2 ? 1 : 2;
                    if (c[ua] + 1 >= R || c[va] + 1 >= R) continue;
                    const size_t q = gid(i, j, k, R);
                    float* p0 = f + q;
                    float* p1 = f + q + u;
                    float* p2 = f + q + v;
                    float* p3 = f + q + u + v;
                    const bool a = *p0 > iso, b = *p1 > iso, cc = *p2 > iso, d = *p3 > iso;
                    if (!checker(a, b, cc, d)) continue;
                    ++count;
                    if (!fix) continue;
                    // cantos de fora: (p1, p2) se a esta dentro, senao (p0, p3)
                    float* x = a ? p1 : p0;
                    float* y = a ? p2 : p3;
                    float* pick = (*x >= *y) ? x : y;
                    *pick = inside;
                }
    }
    return count;
}

}  // namespace

int fixCheckerboards(float* f, int R, float iso) {
    if (R < 2) return 0;
    int total = 0;
    for (int pass = 0; pass < 64; ++pass) {
        const int n = checkerPass(f, R, iso, true);
        total += n;
        if (n == 0) break;
    }
    return total;
}

Mesh surfaceNetsLod(const float* f, int R, float iso, int step, int* fixedCorners) {
    if (step <= 1 || R < 4 * step) return surfaceNets(f, R, iso, fixedCorners);
    // grade grossa: media de blocos step^3 (antisserrilhado); o ponto I fica no centro do bloco
    const int r = (R - 1) / step;  // pontos por eixo
    std::vector<float> g(static_cast<size_t>(r) * r * r);
    const float inv = 1.0f / static_cast<float>(step * step * step);
    for (int I = 0; I < r; ++I)
        for (int J = 0; J < r; ++J)
            for (int K = 0; K < r; ++K) {
                float s = 0;
                for (int a = 0; a < step; ++a)
                    for (int b = 0; b < step; ++b)
                        for (int c = 0; c < step; ++c) s += f[gid(I * step + a, J * step + b, K * step + c, R)];
                float val = s * inv;
                // borda da grade grossa sempre fora: a malha fecha mesmo se o objeto encosta nela
                if (I == 0 || J == 0 || K == 0 || I == r - 1 || J == r - 1 || K == r - 1) val = std::min(val, iso - 1e-3f);
                g[gid(I, J, K, r)] = val;
            }
    Mesh m = surfaceNets(g.data(), r, iso, fixedCorners);
    // posicoes da grade grossa -> espaco da grade original
    const float off = 0.5f * (step - 1);
    for (float& p : m.positions) {
        const float idx = (p + 1.0f) * 0.5f * static_cast<float>(r - 1);  // indice na grade grossa
        p = -1.0f + 2.0f * (idx * step + off) / static_cast<float>(R - 1);
    }
    return m;
}

Mesh surfaceNets(const float* fin, int R, float iso, int* fixedCorners) {
    Mesh m;
    if (fixedCorners) *fixedCorners = 0;
    if (R < 2) return m;
    // so copia o campo se houver face xadrez (o caso comum e nao ter nenhuma)
    std::vector<float> copy;
    const float* f = fin;
    if (checkerPass(const_cast<float*>(fin), R, iso, false) > 0) {
        copy.assign(fin, fin + static_cast<size_t>(R) * R * R);
        const int n = fixCheckerboards(copy.data(), R, iso);
        if (fixedCorners) *fixedCorners = n;
        f = copy.data();
    }
    const int C = R - 1;  // celulas por eixo
    std::vector<int32_t> cellVert(static_cast<size_t>(C) * C * C, -1);
    const float toUnit = 2.0f / static_cast<float>(R - 1);

    // 1) Um vertice por celula cortada
    for (int i = 0; i < C; ++i) {
        for (int j = 0; j < C; ++j) {
            for (int k = 0; k < C; ++k) {
                float v[8];
                int mask = 0;
                for (int c = 0; c < 8; ++c) {
                    v[c] = f[gid(i + kCorner[c][0], j + kCorner[c][1], k + kCorner[c][2], R)] - iso;
                    if (v[c] > 0.0f) mask |= 1 << c;
                }
                if (mask == 0 || mask == 255) continue;

                float px = 0, py = 0, pz = 0;
                int n = 0;
                for (const auto& e : kEdge) {
                    const float va = v[e[0]], vb = v[e[1]];
                    if ((va > 0.0f) == (vb > 0.0f)) continue;
                    const float t = va / (va - vb);
                    const int* a = kCorner[e[0]];
                    const int* b = kCorner[e[1]];
                    px += a[0] + t * (b[0] - a[0]);
                    py += a[1] + t * (b[1] - a[1]);
                    pz += a[2] + t * (b[2] - a[2]);
                    ++n;
                }
                px /= n; py /= n; pz /= n;

                // Gradiente trilinear no ponto do vertice
                float gx = 0, gy = 0, gz = 0;
                for (int c = 0; c < 8; ++c) {
                    const int cx = kCorner[c][0], cy = kCorner[c][1], cz = kCorner[c][2];
                    const float wx = cx ? px : 1 - px;
                    const float wy = cy ? py : 1 - py;
                    const float wz = cz ? pz : 1 - pz;
                    const float sx = cx ? 1.f : -1.f, sy = cy ? 1.f : -1.f, sz = cz ? 1.f : -1.f;
                    gx += sx * wy * wz * v[c];
                    gy += sy * wx * wz * v[c];
                    gz += sz * wx * wy * v[c];
                }
                float len = std::sqrt(gx * gx + gy * gy + gz * gz);
                if (len < 1e-12f) len = 1.0f;
                // Dentro = f > iso, entao a normal para fora e -grad
                cellVert[gid(i, j, k, C)] = static_cast<int32_t>(m.positions.size() / 3);
                m.positions.push_back((i + px) * toUnit - 1.0f);
                m.positions.push_back((j + py) * toUnit - 1.0f);
                m.positions.push_back((k + pz) * toUnit - 1.0f);
                m.normals.push_back(-gx / len);
                m.normals.push_back(-gy / len);
                m.normals.push_back(-gz / len);
            }
        }
    }

    auto emitTri = [&](int32_t a, int32_t b, int32_t c) {
        // Orienta o triangulo de acordo com as normais dos vertices
        const float* P = m.positions.data();
        const float* N = m.normals.data();
        const float e1x = P[3 * b] - P[3 * a], e1y = P[3 * b + 1] - P[3 * a + 1], e1z = P[3 * b + 2] - P[3 * a + 2];
        const float e2x = P[3 * c] - P[3 * a], e2y = P[3 * c + 1] - P[3 * a + 1], e2z = P[3 * c + 2] - P[3 * a + 2];
        const float fx = e1y * e2z - e1z * e2y;
        const float fy = e1z * e2x - e1x * e2z;
        const float fz = e1x * e2y - e1y * e2x;
        const float nx = N[3 * a] + N[3 * b] + N[3 * c];
        const float ny = N[3 * a + 1] + N[3 * b + 1] + N[3 * c + 1];
        const float nz = N[3 * a + 2] + N[3 * b + 2] + N[3 * c + 2];
        if (fx * nx + fy * ny + fz * nz < 0) std::swap(b, c);
        m.indices.push_back(a);
        m.indices.push_back(b);
        m.indices.push_back(c);
    };
    auto quad = [&](int32_t q0, int32_t q1, int32_t q2, int32_t q3) {
        if (q0 < 0 || q1 < 0 || q2 < 0 || q3 < 0) return;
        emitTri(q0, q1, q2);
        emitTri(q0, q2, q3);
    };

    // 2) Um quad por aresta da grade que cruza a superficie
    for (int i = 0; i < R; ++i) {
        for (int j = 0; j < R; ++j) {
            for (int k = 0; k < R; ++k) {
                const bool s = f[gid(i, j, k, R)] > iso;
                // aresta em x: celulas (i, j-1..j, k-1..k)
                if (i < C && j >= 1 && k >= 1 && j < C && k < C &&
                    s != (f[gid(i + 1, j, k, R)] > iso)) {
                    quad(cellVert[gid(i, j - 1, k - 1, C)], cellVert[gid(i, j, k - 1, C)],
                         cellVert[gid(i, j, k, C)], cellVert[gid(i, j - 1, k, C)]);
                }
                // aresta em y: celulas (i-1..i, j, k-1..k)
                if (j < C && i >= 1 && k >= 1 && i < C && k < C &&
                    s != (f[gid(i, j + 1, k, R)] > iso)) {
                    quad(cellVert[gid(i - 1, j, k - 1, C)], cellVert[gid(i, j, k - 1, C)],
                         cellVert[gid(i, j, k, C)], cellVert[gid(i - 1, j, k, C)]);
                }
                // aresta em z: celulas (i-1..i, j-1..j, k)
                if (k < C && i >= 1 && j >= 1 && i < C && j < C &&
                    s != (f[gid(i, j, k + 1, R)] > iso)) {
                    quad(cellVert[gid(i - 1, j - 1, k, C)], cellVert[gid(i, j - 1, k, C)],
                         cellVert[gid(i, j, k, C)], cellVert[gid(i - 1, j, k, C)]);
                }
            }
        }
    }
    return m;
}

}  // namespace p3d
