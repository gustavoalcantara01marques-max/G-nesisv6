// Teste do Refinar (v7/v8): relatorio de geometria, engrossar, detalhes, atlas de textura e malha manifold.
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <random>
#include <set>
#include <string>
#include <vector>
#include "../app/src/main/cpp/refine.h"
#include "../app/src/main/cpp/render.h"
#include "../app/src/main/cpp/surfacenets.h"
#include "../app/src/main/cpp/volume.h"

using namespace p3d;

static int fails = 0;
#define CHECK(c, msg) do { if (!(c)) { std::printf("FALHOU: %s\n", msg); ++fails; } else std::printf("ok: %s\n", msg); } while (0)

static float sdBox(float x, float y, float z, float a, float b, float c) {
    float qx = std::fabs(x) - a, qy = std::fabs(y) - b, qz = std::fabs(z) - c;
    float ox = std::fmax(qx, 0), oy = std::fmax(qy, 0), oz = std::fmax(qz, 0);
    return std::sqrt(ox * ox + oy * oy + oz * oz) + std::fmin(std::fmax(qx, std::fmax(qy, qz)), 0.f);
}

static std::vector<float> field(int R, const std::function<float(float, float, float)>& sd) {
    const float h = 2.f / (R - 1);
    std::vector<float> f(static_cast<size_t>(R) * R * R);
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                float x = -1 + i * h, y = -1 + j * h, z = -1 + k * h;
                f[(static_cast<size_t>(i) * R + j) * R + k] = std::fmax(-8.f, std::fmin(8.f, -sd(x, y, z) / h));
            }
    return f;
}

static size_t volume(const std::vector<float>& f) {
    size_t n = 0;
    for (float v : f) n += v > 0;
    return n;
}

static int placedOf(const std::string& s) {
    size_t p = s.find(": ");
    return p == std::string::npos ? -1 : std::atoi(s.c_str() + p + 2);
}

int main(int argc, char** argv) {
    const int R = argc > 1 ? std::atoi(argv[1]) : 128;
    std::printf("── refine_test %d³ ──\n", R);
    auto body = [](float x, float y, float z) { return sdBox(x, y, z, 0.6f, 0.45f, 0.4f); };

    // 1) caixa limpa
    auto f = field(R, body);
    auto rep = geometryReport(f.data(), nullptr, R, 0.03f);
    std::printf("caixa: pecas %.0f fina %.4f rachaduras %.4f bolhas %.0f\n", rep[GR_PIECES], rep[GR_THIN], rep[GR_CRACKS], rep[GR_VOIDS]);
    CHECK(rep[GR_PIECES] == 1 && rep[GR_THIN] < 0.0005f && rep[GR_CRACKS] < 0.0005f, "caixa sem problemas");

    // 2) aleta fina + peça solta + rachadura
    const float h = 2.f / (R - 1);
    auto bad = field(R, [&](float x, float y, float z) {
        float b = body(x, y, z);
        float fin = sdBox(x - 0.75f, y, z, 0.15f, 0.3f, 0.6f * h);           // parede de ~1 voxel
        float crack = sdBox(x + 0.2f, y, z + 0.2f, 0.6f * h, 0.3f, 0.25f);  // fenda de ~1 voxel entrando pela frente
        float blob = std::sqrt((x + 0.85f) * (x + 0.85f) + (y - 0.8f) * (y - 0.8f) + z * z) - 0.04f;
        return std::fmin(std::fmin(std::fmax(b, -crack), fin), blob);
    });
    rep = geometryReport(bad.data(), nullptr, R, 0.03f);
    std::printf("defeitos: pecas %.0f pequenas %.0f fina %.4f rachaduras %.4f\n", rep[GR_PIECES], rep[GR_SMALL_PIECES], rep[GR_THIN], rep[GR_CRACKS]);
    CHECK(rep[GR_PIECES] >= 2 && rep[GR_SMALL_PIECES] >= 1, "acha peça solta");
    CHECK(rep[GR_THIN] > 0.001f, "acha parede fina");
    CHECK(rep[GR_CRACKS] > 0.0005f, "acha rachadura");
    std::string msg = opThicken(bad.data(), R, 0.03f);
    auto rep2 = geometryReport(bad.data(), nullptr, R, 0.03f);
    std::printf("engrossar: %s | fina %.4f -> %.4f\n", msg.c_str(), rep[GR_THIN], rep2[GR_THIN]);
    if (R >= 128) CHECK(rep2[GR_THIN] < 0.5f * rep[GR_THIN], "engrossar reduz paredes finas");

    // 3) peças sobrepostas (rótulos da cena)
    {
        std::vector<uint8_t> lab(f.size(), 0);
        auto two = field(R, [&](float x, float y, float z) { return std::fmin(sdBox(x, y, z, 0.4f, 0.4f, 0.4f), sdBox(x - 0.1f, y, z, 0.38f, 0.38f, 0.38f)); });
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    size_t q = (static_cast<size_t>(i) * R + j) * R + k;
                    if (two[q] > 0) lab[q] = (i + j + k) % 2 ? 1 : 2;
                }
        auto r3 = geometryReport(two.data(), lab.data(), R, 0.03f);
        CHECK(r3[GR_OVERLAP_PAIRS] >= 1 && r3[GR_MAX_OVERLAP] > 0.6f, "acha peças sobrepostas");
    }

    // 4) cada tipo de detalhe
    const char* names[] = {"parafusos", "paineis", "ranhuras", "pistoes", "cabos", "relevo", "encaixes"};
    const float sizes[] = {0.025f, 0.03f, 0.03f, 0.03f, 0.03f, 0.03f, 0.03f};
    for (int t = 0; t < 7; ++t) {
        auto g = field(R, body);
        size_t v0 = volume(g);
        int region = (t == DT_PISTONS || t == DT_CABLES) ? RG_FRONT : RG_TOP;
        float p[8] = {static_cast<float>(t), static_cast<float>(region), 6, sizes[t], 3, NAN, 0, 0};
        auto t0 = std::chrono::steady_clock::now();
        std::string m = opDetail(g.data(), nullptr, R, p, 8);
        double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        size_t v1 = volume(g);
        Mesh mesh = surfaceNets(g.data(), R, 0.f);
        auto ms2 = meshStats(mesh.positions.data(), static_cast<int>(mesh.positions.size() / 3), mesh.indices.data(),
                             static_cast<int>(mesh.indices.size() / 3));
        std::printf("%s: %s | volume %+ld voxels | borda %.0f nao-manifold %.0f pecas %.0f | %.0f ms\n", names[t], m.c_str(),
                    static_cast<long>(v1) - static_cast<long>(v0), ms2[2], ms2[3], ms2[4], ms);
        char what[80];
        std::snprintf(what, sizeof what, "%s colocados", names[t]);
        CHECK(placedOf(m) >= 1, what);
        std::snprintf(what, sizeof what, "%s mudam o volume", names[t]);
        CHECK(v1 != v0, what);
        std::snprintf(what, sizeof what, "%s: malha fechada", names[t]);
        CHECK(ms2[2] == 0, what);
        std::snprintf(what, sizeof what, "%s: sem arestas nao-manifold", names[t]);
        CHECK(ms2[3] == 0, what);
    }

    // 4b) v8: campo ruidoso (muitas faces "xadrez") -> malha fechada e manifold, cheia e simplificada
    {
        const int r = 64;
        std::mt19937 rng(7);
        std::uniform_real_distribution<float> U(-1, 1);
        std::vector<float> g(static_cast<size_t>(r) * r * r);
        for (auto& v : g) v = U(rng);
        for (int i = 0; i < r; ++i)
            for (int j = 0; j < r; ++j)
                for (int k = 0; k < r; ++k)
                    if (i == 0 || j == 0 || k == 0 || i == r - 1 || j == r - 1 || k == r - 1) g[(static_cast<size_t>(i) * r + j) * r + k] = -1;
        int fixed = 0;
        Mesh a = surfaceNets(g.data(), r, 0.f, &fixed);
        Mesh b = surfaceNetsLod(g.data(), r, 0.f, 2);
        auto sa = meshStats(a.positions.data(), static_cast<int>(a.positions.size() / 3), a.indices.data(), static_cast<int>(a.indices.size() / 3));
        auto sb = meshStats(b.positions.data(), static_cast<int>(b.positions.size() / 3), b.indices.data(), static_cast<int>(b.indices.size() / 3));
        std::printf("ruido: %d cantos ajustados | cheia: borda %.0f nao-manifold %.0f | simplificada: borda %.0f nao-manifold %.0f\n",
                    fixed, sa[2], sa[3], sb[2], sb[3]);
        CHECK(fixed > 0 && sa[2] == 0 && sa[3] == 0, "campo ruidoso: malha cheia fechada e manifold");
        CHECK(sb[2] == 0 && sb[3] == 0, "campo ruidoso: malha simplificada fechada e manifold");
    }

    // 5) detalhe só numa peça (corpo + braço)
    {
        auto g = field(R, [&](float x, float y, float z) {
            return std::fmin(sdBox(x + 0.2f, y, z, 0.45f, 0.45f, 0.4f), sdBox(x - 0.55f, y + 0.1f, z, 0.32f, 0.1f, 0.1f));
        });
        auto orig = g;
        float p[8] = {DT_SCREWS, RG_ALL, 4, 0.02f, 5, 0.55f, -0.1f, 0.f};
        std::string m = opDetail(g.data(), nullptr, R, p, 8);
        size_t changedFar = 0, changed = 0;
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    size_t q = (static_cast<size_t>(i) * R + j) * R + k;
                    if (std::fabs(g[q] - orig[q]) < 1e-4f) continue;
                    ++changed;
                    float x = -1 + i * h;
                    if (x < 0.05f) ++changedFar;  // longe do braço
                }
        std::printf("peça alvo: %s | voxels mudados %zu, fora do braço %zu\n", m.c_str(), changed, changedFar);
        CHECK(changed > 0 && changedFar < changed / 10, "detalhe fica na peça escolhida");
    }

    // 6) atlas de textura
    {
        auto g = field(R, [](float x, float y, float z) { return std::sqrt(x * x + y * y + z * z) - 0.7f; });
        Mesh m = surfaceNets(g.data(), R, 0.f);
        int V = static_cast<int>(m.positions.size() / 3), T = static_cast<int>(m.indices.size() / 3);
        for (int size : {512, 1024, 2048}) {
            Atlas a;
            auto t0 = std::chrono::steady_clock::now();
            bool ok = textureAtlas(m.positions.data(), V, m.indices.data(), T, size, a);
            double ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
            std::printf("atlas %d: %s, T=%d, celula %d, texels %zu, %.0f ms\n", size, ok ? "ok" : "pequeno", T, a.cell, a.pixels.size(), ms);
            if (!ok) continue;
            std::set<int> uniq(a.pixels.begin(), a.pixels.end());
            bool inRange = true, near = true;
            for (float u : a.uv) inRange &= u >= 0.f && u <= 1.f;
            for (size_t q = 0; q < a.pixels.size(); ++q) {
                float x = a.points[3 * q], y = a.points[3 * q + 1], z = a.points[3 * q + 2];
                near &= std::fabs(std::sqrt(x * x + y * y + z * z) - 0.7f) < 3 * h;
            }
            char what[80];
            std::snprintf(what, sizeof what, "atlas %d: texels únicos, uv em [0,1], pontos na superfície", size);
            CHECK(uniq.size() == a.pixels.size() && inRange && near && a.pixels.size() * 3 == a.points.size(), what);
        }
    }
    std::printf(fails ? "\n%d FALHA(S)\n" : "\nTUDO OK\n", fails);
    return fails ? 1 : 0;
}
