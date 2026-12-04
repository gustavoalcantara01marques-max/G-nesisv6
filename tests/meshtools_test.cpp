// v10: testes da voxelizacao por distancia, suavizacao com quinas, cor da superficie e pecas.
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <vector>

#include "meshtools.h"
#include "segment.h"
#include "surfacenets.h"

using namespace p3d;
static int fails = 0;
#define CHECK(c, msg)                                   \
    do {                                                \
        if (!(c)) { std::printf("FALHOU: %s\n", msg); ++fails; } \
        else std::printf("ok: %s\n", msg);              \
    } while (0)

static Mesh sphereMesh(float r, int R) {
    std::vector<float> f(static_cast<size_t>(R) * R * R);
    for (int i = 0; i < R; i++)
        for (int j = 0; j < R; j++)
            for (int k = 0; k < R; k++) {
                float x = -1 + 2.f * i / (R - 1), y = -1 + 2.f * j / (R - 1), z = -1 + 2.f * k / (R - 1);
                f[(static_cast<size_t>(i) * R + j) * R + k] = (r - std::sqrt(x * x + y * y + z * z)) * (R - 1) / 2;
            }
    return surfaceNets(f.data(), R, 0);
}

static double radiusRms(const Mesh& m, double r) {
    double s = 0;
    size_t n = m.positions.size() / 3;
    for (size_t v = 0; v < n; v++) {
        double d = std::sqrt(m.positions[3 * v] * m.positions[3 * v] + m.positions[3 * v + 1] * m.positions[3 * v + 1] +
                             m.positions[3 * v + 2] * m.positions[3 * v + 2]) - r;
        s += d * d;
    }
    return std::sqrt(s / n);
}

int main() {
    // 1) voxelizacao: esfera fina (malha densa) -> volume -> malha: a superficie fica no lugar certo
    {
        Mesh src = sphereMesh(0.6f, 160);
        const int R = 64;
        std::vector<float> f;
        voxelizeMesh(src.positions.data(), static_cast<int>(src.positions.size() / 3), src.indices.data(),
                     static_cast<int>(src.indices.size() / 3), R, f);
        Mesh m = surfaceNets(f.data(), R, 0);
        const double h = 2.0 / (R - 1);
        const double e = radiusRms(m, 0.6) / h;
        std::printf("  erro medio do raio: %.3f voxel (%zu vertices)\n", e, m.positions.size() / 3);
        CHECK(e < 0.12, "voxelizacao por distancia: erro abaixo de 0,12 voxel");
        // degraus: a variacao do raio entre vertices vizinhos e pequena
        CHECK(f[(static_cast<size_t>(R / 2) * R + R / 2) * R + R / 2] > 5, "centro bem dentro");
    }
    // 2) suavizacao: cubo com ruido (vertices duplicados nas arestas) volta a ter faces planas e quinas
    {
        const int n = 12;
        std::vector<float> pos;
        std::vector<int32_t> idx;
        auto face = [&](int axis, float sgn) {
            const int base = static_cast<int>(pos.size() / 3);
            const int u = (axis + 1) % 3, v = (axis + 2) % 3;
            for (int a = 0; a <= n; a++)
                for (int b = 0; b <= n; b++) {
                    float p[3];
                    p[axis] = 0.5f * sgn;
                    p[u] = -0.5f + float(a) / n;
                    p[v] = -0.5f + float(b) / n;
                    pos.insert(pos.end(), {p[0], p[1], p[2]});
                }
            for (int a = 0; a < n; a++)
                for (int b = 0; b < n; b++) {
                    int i00 = base + a * (n + 1) + b, i10 = i00 + n + 1, i01 = i00 + 1, i11 = i10 + 1;
                    if (sgn > 0) idx.insert(idx.end(), {i00, i10, i11, i00, i11, i01});
                    else idx.insert(idx.end(), {i00, i11, i10, i00, i01, i11});
                }
        };
        for (int ax = 0; ax < 3; ax++) { face(ax, 1); face(ax, -1); }
        std::vector<float> clean = pos;
        // ruido igual nos vertices duplicados (mesma posicao = mesmo ruido)
        for (size_t v = 0; v < pos.size() / 3; v++) {
            unsigned hsh = static_cast<unsigned>(std::lround((clean[3 * v] + 1) * 1000) * 73856093u ^
                                                std::lround((clean[3 * v + 1] + 1) * 1000) * 19349663u ^
                                                std::lround((clean[3 * v + 2] + 1) * 1000) * 83492791u);
            for (int d = 0; d < 3; d++) {
                hsh = hsh * 1103515245u + 12345u;
                pos[3 * v + d] += ((hsh >> 8) % 1000 / 1000.f - 0.5f) * 0.02f;
            }
        }
        auto flatErr = [&](const std::vector<float>& p) {
            double s = 0;
            size_t cnt = 0;
            for (size_t v = 0; v < p.size() / 3; v++) {
                // distancia ate a face mais proxima do cubo
                double best = 1e9;
                for (int d = 0; d < 3; d++) best = std::min(best, std::fabs(std::fabs(p[3 * v + d]) - 0.5));
                s += best * best;
                cnt++;
            }
            return std::sqrt(s / cnt);
        };
        const double before = flatErr(pos);
        std::vector<float> nor(pos.size());
        smoothBilateral(pos.data(), static_cast<int>(pos.size() / 3), idx.data(), static_cast<int>(idx.size() / 3), 8, 12, 0.3f, nor.data());
        const double after = flatErr(pos);
        std::printf("  desvio das faces: antes %.4f, depois %.4f\n", before, after);
        CHECK(after < 0.5 * before, "suavizacao: faces mais planas");
        // quina: o vertice mais perto de (0.5,0.5,0.5) continua perto dela
        double bc = 1e9;
        for (size_t v = 0; v < pos.size() / 3; v++) {
            double dx = pos[3 * v] - 0.5, dy = pos[3 * v + 1] - 0.5, dz = pos[3 * v + 2] - 0.5;
            bc = std::min(bc, std::sqrt(dx * dx + dy * dy + dz * dz));
        }
        std::printf("  quina: %.4f\n", bc);
        CHECK(bc < 0.03, "suavizacao: quina preservada");
        // costuras: vertices duplicados continuam na mesma posicao
        int open = 0;
        for (size_t a = 0; a < clean.size() / 3; a++)
            for (size_t b = a + 1; b < clean.size() / 3; b++)
                if (clean[3 * a] == clean[3 * b] && clean[3 * a + 1] == clean[3 * b + 1] && clean[3 * a + 2] == clean[3 * b + 2]) {
                    if (pos[3 * a] != pos[3 * b] || pos[3 * a + 1] != pos[3 * b + 1] || pos[3 * a + 2] != pos[3 * b + 2]) open++;
                }
        CHECK(open == 0, "suavizacao: costuras continuam fechadas");
    }
    // 3) cor da superficie pela textura
    {
        std::vector<float> pos = {-1, -1, 0, 1, -1, 0, 1, 1, 0, -1, 1, 0};
        std::vector<int32_t> idx = {0, 1, 2, 0, 2, 3};
        std::vector<float> uv = {0, 1, 1, 1, 1, 0, 0, 0};  // v 0 = linha de cima (y = +1)
        const int S = 4;
        std::vector<int32_t> tex(S * S);
        for (int y = 0; y < S; y++)
            for (int x = 0; x < S; x++) tex[y * S + x] = y < S / 2 ? 0xFFFF0000 : 0xFF0000FF;  // cima vermelho, baixo azul
        std::vector<float> q = {0.2f, 0.9f, 0.3f, -0.3f, -0.9f, -0.2f};
        std::vector<float> out(6);
        sampleSurface(pos.data(), 4, idx.data(), 2, uv.data(), tex.data(), S, nullptr, q.data(), 2, out.data());
        std::printf("  cores: (%.2f %.2f %.2f) (%.2f %.2f %.2f)\n", out[0], out[1], out[2], out[3], out[4], out[5]);
        CHECK(out[0] > 0.9f && out[2] < 0.1f, "textura: ponto de cima vermelho");
        CHECK(out[5] > 0.9f && out[3] < 0.1f, "textura: ponto de baixo azul");
    }
    // 4) pecas: halteres (2 bolas e uma haste)
    {
        const int R = 64;
        std::vector<float> f(static_cast<size_t>(R) * R * R);
        for (int i = 0; i < R; i++)
            for (int j = 0; j < R; j++)
                for (int k = 0; k < R; k++) {
                    float x = -1 + 2.f * i / (R - 1), y = -1 + 2.f * j / (R - 1), z = -1 + 2.f * k / (R - 1);
                    float a = 0.35f - std::sqrt((x + 0.5f) * (x + 0.5f) + y * y + z * z);
                    float b = 0.35f - std::sqrt((x - 0.5f) * (x - 0.5f) + y * y + z * z);
                    float c = std::min(0.12f - std::sqrt(y * y + z * z), 0.6f - std::fabs(x));
                    f[(static_cast<size_t>(i) * R + j) * R + k] = std::max(a, std::max(b, c)) * (R - 1) / 2;
                }
        std::vector<uint8_t> out;
        SegOptions o;
        o.target = 2;
        o.mode = 1;
        auto info = segmentParts(f.data(), nullptr, R, out, o);
        std::printf("  halteres, 2 pecas: K=%d frac %.2f %.2f\n", int(info[0]), info[0] >= 2 ? info[1 + PI_FRACTION] : 0,
                    info[0] >= 2 ? info[1 + PART_INFO + PI_FRACTION] : 0);
        CHECK(int(info[0]) == 2 && info[1 + PART_INFO + PI_FRACTION] > 0.3f, "forma: 2 pecas parecidas");
        o.target = 1;
        info = segmentParts(f.data(), nullptr, R, out, o);
        CHECK(int(info[0]) == 1, "peca unica");
        // esfera sozinha com 3 pecas pedidas: corta mesmo sem pescoco
        Mesh s = sphereMesh(0.6f, 64);
        std::vector<float> g;
        voxelizeMesh(s.positions.data(), int(s.positions.size() / 3), s.indices.data(), int(s.indices.size() / 3), R, g);
        o.target = 3;
        o.mode = 1;
        info = segmentParts(g.data(), nullptr, R, out, o);
        std::printf("  esfera, 3 pedidas: K=%d\n", int(info[0]));
        CHECK(int(info[0]) == 3, "numero de pecas pedido");
        // cor: metade de cima vermelha, de baixo azul
        std::vector<float> col(s.positions.size());
        for (size_t v = 0; v < s.positions.size() / 3; v++) {
            const bool top = s.positions[3 * v + 1] > 0;
            col[3 * v] = top ? 0.9f : 0.1f;
            col[3 * v + 1] = 0.1f;
            col[3 * v + 2] = top ? 0.1f : 0.9f;
        }
        o.target = 0;
        o.mode = 2;
        o.vpos = s.positions.data();
        o.vcol = col.data();
        o.nv = int(s.positions.size() / 3);
        info = segmentParts(g.data(), nullptr, R, out, o);
        std::printf("  cor automatica: K=%d centros y %.2f %.2f\n", int(info[0]), info[0] >= 1 ? info[1 + PI_CENTER + 1] : 0,
                    info[0] >= 2 ? info[1 + PART_INFO + PI_CENTER + 1] : 0);
        CHECK(int(info[0]) == 2 && info[1 + PI_CENTER + 1] * info[1 + PART_INFO + PI_CENTER + 1] < 0, "cor: cima e baixo separados");
    }
    if (fails) { std::printf("%d FALHA(S)\n", fails); return 1; }
    std::printf("TODOS OS TESTES DAS FERRAMENTAS DE MALHA PASSARAM\n");
    return 0;
}
