// Teste do nucleo C++ no PC (roda no GitHub antes de compilar o APK).
// Simula o erro da caneca: corpo quadrado, macico (sem furo), alca baixa.
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>
#include "../app/src/main/cpp/meshclean.h"
#include "../app/src/main/cpp/render.h"
#include "../app/src/main/cpp/surfacenets.h"
#include "../app/src/main/cpp/volume.h"

using namespace p3d;

static int fails = 0;
#define CHECK(c, msg) do { if (!(c)) { std::printf("FALHOU: %s\n", msg); ++fails; } else std::printf("ok: %s\n", msg); } while (0)

int main(int argc, char** argv) {
    const int R = argc > 1 ? std::atoi(argv[1]) : 96;
    const float h = 2.f / (R - 1);
    std::vector<float> f(static_cast<size_t>(R) * R * R);
    std::vector<uint8_t> lab(f.size(), 0);
    for (int i = 0; i < R; ++i) for (int j = 0; j < R; ++j) for (int k = 0; k < R; ++k) {
        float x = -1 + i * h, y = -1 + j * h, z = -1 + k * h;
        // corpo quadrado macico 0.8 x 1.2 x 0.8
        float qx = std::fabs(x) - 0.4f, qy = std::fabs(y) - 0.6f, qz = std::fabs(z) - 0.4f;
        float ox = std::fmax(qx, 0), oy = std::fmax(qy, 0), oz = std::fmax(qz, 0);
        float box = std::sqrt(ox*ox+oy*oy+oz*oz) + std::fmin(std::fmax(qx, std::fmax(qy, qz)), 0.f);
        // alca: toro no plano xy, centrado em x=0.45, y=-0.2 (baixa)
        float px = x - 0.45f, py = y + 0.2f;
        float tq = std::sqrt(px*px + py*py) - 0.3f;
        float tor = std::sqrt(tq*tq + z*z) - 0.07f;
        if (px < 0) tor = std::fmax(tor, -px - 0.05f);  // meia alca para fora
        float d = std::fmin(box, tor);
        f[(static_cast<size_t>(i) * R + j) * R + k] = 50.f * (-d) + 10.f;  // parecido com densidade - limiar 10
    }
    normalizeField(f.data(), R, 10.f);
    auto s0 = volumeStats(f.data(), R);
    std::printf("antes: volume %.3f, simetria rotacao %.3f, pecas %.0f\n", s0[0], s0[16], s0[10]);

    float pRev[] = {1, 1};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_REVOLVE, pRev, 2).c_str());
    auto s1 = volumeStats(f.data(), R);
    std::printf("depois da revolucao: simetria %.3f\n", s1[16]);
    CHECK(s1[16] > s0[16], "revolucao deixou o corpo mais redondo");

    float pHol[] = {0.08f, 2};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_HOLLOW, pHol, 2).c_str());
    float pSm[] = {1};
    applyOp(f.data(), lab.data(), R, OP_SMOOTH, pSm, 1);
    float pKeep[] = {};
    applyOp(f.data(), lab.data(), R, OP_KEEP_LARGEST, pKeep, 0);

    // furo no topo: o centro do topo tem que estar vazio, e a base cheia
    auto val = [&](float x, float y, float z) {
        int i = static_cast<int>((x + 1) / h + 0.5f), j = static_cast<int>((y + 1) / h + 0.5f), k = static_cast<int>((z + 1) / h + 0.5f);
        return f[(static_cast<size_t>(i) * R + j) * R + k];
    };
    CHECK(val(0, 0.55f, 0) < 0, "topo aberto (furo do meio)");
    CHECK(val(0, 0.0f, 0) < 0, "interior oco");
    CHECK(val(0, -0.57f, 0) > 0, "fundo continua fechado");
    CHECK(val(0.75f, -0.2f, 0) > 0, "alca preservada");

    Mesh m = surfaceNets(f.data(), R, 0.f);
    CleanOptions o; o.keepLargest = true; o.smoothIters = 5;
    Mesh c = cleanMesh(m, o);
    auto st = meshStats(c.positions.data(), static_cast<int>(c.positions.size() / 3), c.indices.data(), static_cast<int>(c.indices.size() / 3));
    std::printf("malha: %.0f vertices, %.0f triangulos, borda %.0f, nao-manifold %.0f, pecas %.0f, genero %.1f\n",
                st[0], st[1], st[2], st[3], st[4], st[6]);
    CHECK(st[2] == 0, "malha fechada (sem bordas)");
    CHECK(std::fabs(st[6] - 1) < 0.01f, "genero 1 (a alca tem um furo)");

    // primitiva: subtrair um cilindro e adicionar uma esfera
    float pCyl[] = {SH_CYLINDER, 1, 0, 0, 0, 0.1f, 2.f, 0.1f, 90, 0, 0, 0};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_PRIMITIVE, pCyl, 12).c_str());
    float pSph[] = {SH_SPHERE, 0, 0, 0.8f, 0, 0.12f, 0, 0, 0, 0, 0, 3};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_PRIMITIVE, pSph, 12).c_str());
    CHECK(lab[(static_cast<size_t>((0 + 1) / h + 0.5f) * R + static_cast<size_t>((0.8f + 1) / h + 0.5f)) * R + static_cast<size_t>((1) / h + 0.5f)] == 3, "rotulo da esfera");
    float pClose[] = {0.05f};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_CLOSE, pClose, 1).c_str());
    float pMir[] = {2, NAN, 0};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_MIRROR, pMir, 3).c_str());
    float pSc[] = {1, 1.2f};
    std::printf("%s\n", applyOp(f.data(), lab.data(), R, OP_SCALE, pSc, 2).c_str());

    // composicao: copia o campo para outra grade, encolhido e deslocado
    std::vector<float> g(f.size(), -8.f);
    std::vector<uint8_t> lg(f.size(), 0);
    float M[12] = {2, 0, 0, -1, 0, 2, 0, 0, 0, 0, 2, 0};  // local = 2*cena + t
    composeTransformed(g.data(), lg.data(), R, f.data(), R, M, 0.5f, 0, 7);
    auto sg = volumeStats(g.data(), R);
    CHECK(sg[0] > 0 && sg[0] < s1[0], "composicao com transformacao");

    // render e silhueta
    std::vector<float> col(c.positions.size(), 0.7f);
    float views[] = {0, 0, 90, 0, 0, 89, 35, 25};
    auto img = renderViews(c.positions.data(), c.normals.data(), col.data(), static_cast<int>(c.positions.size() / 3),
                           c.indices.data(), static_cast<int>(c.indices.size() / 3), 128, views, 4, 2);
    long long lit = 0;
    for (auto p : img) lit += (p & 0xFFFFFF) != 0x26262E;
    CHECK(lit > 4000, "renderizacao desenhou o objeto");
    FILE* fp = std::fopen("render_test.ppm", "wb");
    std::fprintf(fp, "P6 256 256 255\n");
    for (auto p : img) { unsigned char rgb[3] = {(unsigned char)(p >> 16), (unsigned char)(p >> 8), (unsigned char)p}; std::fwrite(rgb, 1, 3, fp); }
    std::fclose(fp);
    std::vector<uint8_t> mask(200 * 200, 0);
    for (int y = 0; y < 200; ++y) for (int x = 0; x < 200; ++x) mask[y * 200 + x] = std::abs(x - 100) < 40 && std::abs(y - 100) < 60;
    float iou = silhouetteIoU(c.positions.data(), static_cast<int>(c.positions.size() / 3), c.indices.data(), static_cast<int>(c.indices.size() / 3), mask.data(), 200, 200);
    std::printf("IoU da silhueta com um retangulo: %.3f\n", iou);
    CHECK(iou > 0.5f && iou < 0.98f, "IoU da silhueta plausivel");

    std::printf(fails ? "\n%d TESTE(S) FALHARAM\n" : "\nTODOS OS TESTES PASSARAM\n", fails);
    return fails ? 1 : 0;
}
