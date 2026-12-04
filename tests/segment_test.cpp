// Teste da separacao em pecas (visao explodida), roda no GitHub antes de compilar o APK.
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <vector>
#include "../app/src/main/cpp/meshclean.h"
#include "../app/src/main/cpp/render.h"
#include "../app/src/main/cpp/segment.h"
#include "../app/src/main/cpp/surfacenets.h"

using namespace p3d;

static int fails = 0;
#define CHECK(c, msg) do { if (!(c)) { std::printf("FALHOU: %s\n", msg); ++fails; } else std::printf("ok: %s\n", msg); } while (0)

static float sdBox(float x, float y, float z, float a, float b, float c) {
    float qx = std::fabs(x) - a, qy = std::fabs(y) - b, qz = std::fabs(z) - c;
    float ox = std::fmax(qx, 0), oy = std::fmax(qy, 0), oz = std::fmax(qz, 0);
    return std::sqrt(ox * ox + oy * oy + oz * oz) + std::fmin(std::fmax(qx, std::fmax(qy, qz)), 0.f);
}
static float sdCyl(float x, float y, float z, float r, float hh) {  // eixo y
    float dx = std::sqrt(x * x + z * z) - r, dy = std::fabs(y) - hh;
    float ox = std::fmax(dx, 0), oy = std::fmax(dy, 0);
    return std::sqrt(ox * ox + oy * oy) + std::fmin(std::fmax(dx, dy), 0.f);
}
static float sdCapsule(float px, float py, float pz, float ax, float ay, float az, float bx, float by, float bz, float r) {
    float pax = px - ax, pay = py - ay, paz = pz - az, bax = bx - ax, bay = by - ay, baz = bz - az;
    float t = (pax * bax + pay * bay + paz * baz) / (bax * bax + bay * bay + baz * baz);
    t = std::fmax(0.f, std::fmin(1.f, t));
    float dx = pax - bax * t, dy = pay - bay * t, dz = paz - baz * t;
    return std::sqrt(dx * dx + dy * dy + dz * dz) - r;
}

static std::vector<float> field(int R, const std::function<float(float, float, float)>& sd) {
    const float h = 2.f / (R - 1);
    std::vector<float> f(static_cast<size_t>(R) * R * R);
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k)
                f[(static_cast<size_t>(i) * R + j) * R + k] = std::fmax(-8.f, std::fmin(8.f, -sd(-1 + i * h, -1 + j * h, -1 + k * h) / h));
    return f;
}

static const float* part(const std::vector<float>& info, int p) { return info.data() + 1 + (p - 1) * PART_INFO; }

static void describe(const char* name, const std::vector<float>& info) {
    const int K = static_cast<int>(info[0]);
    std::printf("%s: %d peca(s)\n", name, K);
    for (int p = 1; p <= K; ++p) {
        const float* o = part(info, p);
        std::printf("  #%d tipo %.0f  %.1f%%  centro (%.2f %.2f %.2f)  contatos %.0f  espessura %.3f\n", p, o[PI_KIND],
                    100 * o[PI_FRACTION], o[PI_CENTER], o[PI_CENTER + 1], o[PI_CENTER + 2], o[PI_CONTACTS], o[PI_THICKNESS]);
    }
}

int main(int argc, char** argv) {
    const int R = argc > 1 ? std::atoi(argv[1]) : 96;
    std::vector<uint8_t> lab;

    // 1) caneca: corpo oco redondo + alca
    auto mug = field(R, [](float x, float y, float z) {
        float outer = sdCyl(x, y, z, 0.45f, 0.6f);
        float inner = sdCyl(x, y - 0.1f, z, 0.37f, 0.6f);
        float body = std::fmax(outer, -inner);
        float px = x - 0.45f, py = y;
        float tq = std::sqrt(px * px + py * py) - 0.3f;
        float tor = std::sqrt(tq * tq + z * z) - 0.07f;
        if (px < -0.04f) tor = std::fmax(tor, -px - 0.04f);
        return std::fmin(body, tor);
    });
    auto im = segmentParts(mug.data(), nullptr, R, lab);
    describe("caneca", im);
    int handle = -1;
    for (int p = 2; p <= static_cast<int>(im[0]); ++p)
        if (part(im, p)[PI_CONTACTS] >= 2 && part(im, p)[PI_CENTER] > 0.5f) handle = p;
    CHECK(im[0] >= 2, "caneca: corpo e alca separados");
    CHECK(handle > 0, "caneca: alca presa em 2 pontos, do lado +x");
    CHECK(part(im, 1)[PI_FRACTION] > 0.6f, "caneca: corpo e a maior peca");

    // a peca da alca sai fechada (com tampa) e inteira
    if (handle > 0) {
        std::vector<float> pf;
        partField(mug.data(), lab.data(), R, handle, pf);
        Mesh m = surfaceNets(pf.data(), R, 0.f);
        CleanOptions o;
        o.keepLargest = true;
        o.smoothIters = 4;
        Mesh c = cleanMesh(m, o);
        auto st = meshStats(c.positions.data(), static_cast<int>(c.positions.size() / 3), c.indices.data(),
                            static_cast<int>(c.indices.size() / 3));
        std::printf("  malha da alca: %.0f triangulos, borda %.0f, pecas %.0f\n", st[1], st[2], st[4]);
        CHECK(st[1] > 100 && st[2] == 0, "alca: malha fechada");
    }
    {
        std::vector<float> pf;
        partField(mug.data(), lab.data(), R, 1, pf);
        Mesh m = surfaceNets(pf.data(), R, 0.f);
        auto st = meshStats(m.positions.data(), static_cast<int>(m.positions.size() / 3), m.indices.data(),
                            static_cast<int>(m.indices.size() / 3));
        CHECK(st[2] == 0, "corpo: malha fechada");
    }

    // 2) luminaria: base larga, haste fina, cupula
    auto lamp = field(R, [](float x, float y, float z) {
        float base = sdCyl(x, y + 0.75f, z, 0.6f, 0.08f);
        float pole = sdCyl(x, y + 0.2f, z, 0.08f, 0.5f);
        float shade = sdCyl(x, y - 0.5f, z, 0.55f, 0.25f);
        return std::fmin(base, std::fmin(pole, shade));
    });
    auto il = segmentParts(lamp.data(), nullptr, R, lab);
    describe("luminaria", il);
    CHECK(il[0] >= 3, "luminaria: base, haste e cupula");

    // 3) boneco: tronco, cabeca, bracos e pernas
    auto fig = field(R, [](float x, float y, float z) {
        float torso = sdCapsule(x, y, z, 0, -0.1f, 0, 0, 0.25f, 0, 0.22f);
        float head = std::sqrt(x * x + (y - 0.62f) * (y - 0.62f) + z * z) - 0.17f;
        float neck = sdCapsule(x, y, z, 0, 0.4f, 0, 0, 0.5f, 0, 0.07f);
        head = std::fmin(head, neck);
        float armL = sdCapsule(x, y, z, 0.2f, 0.3f, 0, 0.8f, 0.05f, 0, 0.06f);
        float armR = sdCapsule(x, y, z, -0.2f, 0.3f, 0, -0.8f, 0.05f, 0, 0.06f);
        float legL = sdCapsule(x, y, z, 0.1f, -0.25f, 0, 0.18f, -0.9f, 0, 0.075f);
        float legR = sdCapsule(x, y, z, -0.1f, -0.25f, 0, -0.18f, -0.9f, 0, 0.075f);
        return std::fmin(std::fmin(torso, head), std::fmin(std::fmin(armL, armR), std::fmin(legL, legR)));
    });
    auto ig = segmentParts(fig.data(), nullptr, R, lab);
    describe("boneco", ig);
    CHECK(ig[0] >= 4, "boneco: varias pecas (membros separados)");

    // 3b) esfera: uma peca so (pontas arredondadas nao viram pecas); boneco de neve: duas
    auto sph = field(R, [](float x, float y, float z) { return std::sqrt(x * x + y * y + z * z) - 0.7f; });
    auto isp = segmentParts(sph.data(), nullptr, R, lab);
    describe("esfera", isp);
    CHECK(isp[0] == 1, "esfera: nao divide");
    auto snow = field(R, [](float x, float y, float z) {
        float a = std::sqrt(x * x + (y + 0.4f) * (y + 0.4f) + z * z) - 0.5f;
        float b = std::sqrt(x * x + (y - 0.45f) * (y - 0.45f) + z * z) - 0.38f;
        return std::fmin(a, b);
    });
    auto isn = segmentParts(snow.data(), nullptr, R, lab);
    describe("boneco de neve", isn);
    CHECK(isn[0] == 2, "boneco de neve: 2 bolas");

    // 4) cubo: uma peca so
    auto cube = field(R, [](float x, float y, float z) { return sdBox(x, y, z, 0.6f, 0.6f, 0.6f); });
    auto ic = segmentParts(cube.data(), nullptr, R, lab);
    describe("cubo", ic);
    CHECK(ic[0] == 1, "cubo: nao divide");

    // 5) caixa deitada: uma peca so
    auto slab = field(R, [](float x, float y, float z) { return sdBox(x, y, z, 0.8f, 0.3f, 0.4f); });
    auto is = segmentParts(slab.data(), nullptr, R, lab);
    describe("caixa", is);
    CHECK(is[0] == 1, "caixa: nao divide");

    // 6) rotulos da cena (geracao por partes) tem prioridade
    std::vector<uint8_t> sl(mug.size(), 0);
    for (size_t q = 0; q < sl.size(); ++q)
        if (mug[q] > 0) sl[q] = (q / (static_cast<size_t>(R) * R)) < static_cast<size_t>(R / 2) ? 1 : 100;
    auto isl = segmentParts(mug.data(), sl.data(), R, lab);
    CHECK(isl[0] == 2 && part(isl, 1)[PI_KIND] == 4, "rotulos da cena usados como pecas");

    // 7) voxelizar uma malha volta ao mesmo volume
    Mesh mm = surfaceNets(mug.data(), R, 0.f);
    std::vector<float> vox;
    voxelizeMesh(mm.positions.data(), static_cast<int>(mm.positions.size() / 3), mm.indices.data(),
                 static_cast<int>(mm.indices.size() / 3), R, vox);
    long long inter = 0, uni = 0;
    for (size_t q = 0; q < vox.size(); ++q) {
        const bool a = mug[q] > 0, b = vox[q] > 0;
        inter += a && b;
        uni += a || b;
    }
    const float iou = uni > 0 ? static_cast<float>(inter) / uni : 0.f;
    std::printf("voxelizacao: IoU %.3f\n", iou);
    CHECK(iou > 0.9f, "voxelizacao da malha");
    auto iv = segmentParts(vox.data(), nullptr, R, lab);
    CHECK(iv[0] >= 2, "caneca vinda da galeria (so malha): alca separada");

    // 8) caneca macica (alca pequena perto do corpo) e grade grande (reduz para separar)
    for (int R2 : {R, 160}) {
        auto big = field(R2, [](float x, float y, float z) {
            float outer = sdCyl(x, y, z, 0.45f, 0.6f);
            float px = x - 0.45f;
            float tq = std::sqrt(px * px + y * y) - 0.3f;
            float tor = std::sqrt(tq * tq + z * z) - 0.07f;
            if (px < -0.04f) tor = std::fmax(tor, -px - 0.04f);
            return std::fmin(outer, tor);
        });
        auto ib = segmentParts(big.data(), nullptr, R2, lab);
        describe("caneca macica", ib);
        CHECK(ib[0] >= 2, R2 > 128 ? "caneca macica 160^3: alca separada" : "caneca macica: alca separada");
    }

    std::printf(fails ? "\n%d TESTE(S) FALHARAM\n" : "\nTODOS OS TESTES DE PECAS PASSARAM\n", fails);
    return fails ? 1 : 0;
}
