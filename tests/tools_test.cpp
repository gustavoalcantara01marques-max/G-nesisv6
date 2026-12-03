// Teste das ferramentas da v9: inspecao, reparo, simplificacao, impressao 3D, textura projetada.
#include <cmath>
#include <cstdio>
#include <vector>
#include "../app/src/main/cpp/surfacenets.h"
#include "../app/src/main/cpp/tools.h"
using namespace p3d;
static int fails = 0;
#define CHECK(c, m) do { if (c) std::printf("ok: %s\n", m); else { std::printf("FALHOU: %s\n", m); ++fails; } } while (0)

static CMesh fromField(const std::vector<float>& f, int R) {
    Mesh m = surfaceNets(f.data(), R, 0.f);
    CMesh c; c.pos = m.positions; c.idx = m.indices; c.col.assign(c.pos.size(), 0.5f);
    computeNormals(c); return c;
}
static std::vector<float> field(int R, float (*sdf)(float, float, float)) {
    std::vector<float> f(R * R * R); float h = 2.f / (R - 1);
    for (int i = 0; i < R; ++i) for (int j = 0; j < R; ++j) for (int k = 0; k < R; ++k)
        f[(i * R + j) * R + k] = std::max(-8.f, std::min(8.f, -sdf(-1 + i * h, -1 + j * h, -1 + k * h) / h));
    return f;
}
static float sphere(float x, float y, float z) { return std::sqrt(x * x + y * y + z * z) - 0.6f; }
static float slab(float x, float y, float z) { float d[3] = {std::fabs(x) - 0.6f, std::fabs(y) - 0.2f, std::fabs(z) - 0.6f};
    float o = 0; for (float v : d) o += std::max(v, 0.f) * std::max(v, 0.f); return std::sqrt(o) + std::min(0.f, std::max(d[0], std::max(d[1], d[2]))); }
static std::vector<float> ins(const CMesh& m) { return inspect(m.pos.data(), m.V(), m.idx.data(), m.T(), 5000000); }

int main() {
    const int R = 64;
    CMesh s = fromField(field(R, sphere), R);
    auto r = ins(s);
    std::printf("esfera: T=%.0f borda %.0f nm %.0f comp %.0f vol %.4f (esperado %.4f) cruz %.0f viradas %.0f avesso %.0f\n", r[INS_TRIS],
        r[INS_BORDER_EDGES], r[INS_NONMANIFOLD_EDGES], r[INS_COMPONENTS], r[INS_VOLUME], 4.18879 * 0.216, r[INS_INTERSECTIONS], r[INS_FLIPPED_EDGES], r[INS_INVERTED_COMPONENTS]);
    CHECK(r[INS_BORDER_EDGES] == 0 && r[INS_NONMANIFOLD_EDGES] == 0 && r[INS_COMPONENTS] == 1 && r[INS_FLIPPED_EDGES] == 0
          && r[INS_INVERTED_COMPONENTS] == 0 && r[INS_INTERSECTIONS] == 0 && r[INS_DEGENERATE] == 0, "esfera limpa: nada acusado");
    CHECK(std::fabs(r[INS_VOLUME] - 0.9048f) < 0.03f, "volume da esfera certo");

    // defeitos: faces viradas, face duplicada, buraco, degenerada, componente do avesso
    CMesh d = s;
    for (int t = 0; t < 40; ++t) std::swap(d.idx[3 * (t * 7) + 1], d.idx[3 * (t * 7) + 2]);
    for (int k = 0; k < 3; ++k) d.idx.push_back(d.idx[k]);
    d.idx.erase(d.idx.begin() + 300, d.idx.begin() + 309);           // tira 3 faces: buraco
    d.idx.push_back(5); d.idx.push_back(5); d.idx.push_back(6);       // degenerada
    CMesh inv = fromField(field(32, [](float x, float y, float z) { return std::sqrt((x - 0.f) * x + y * y + z * z) - 0.3f; }), 32);
    for (auto& p : inv.pos) p *= 0.3f;
    for (size_t i = 0; i < inv.pos.size(); i += 3) inv.pos[i] += 0.8f;
    int off = d.V();
    d.pos.insert(d.pos.end(), inv.pos.begin(), inv.pos.end());
    d.col.insert(d.col.end(), inv.col.begin(), inv.col.end());
    for (int t = 0; t < inv.T(); ++t) { d.idx.push_back(off + inv.idx[3 * t]); d.idx.push_back(off + inv.idx[3 * t + 2]); d.idx.push_back(off + inv.idx[3 * t + 1]); }
    auto rd = ins(d);
    std::printf("com defeitos: borda %.0f buracos %.0f viradas %.0f dupl %.0f degen %.0f avesso %.0f comp %.0f\n", rd[INS_BORDER_EDGES], rd[INS_HOLES],
        rd[INS_FLIPPED_EDGES], rd[INS_DUP_FACES], rd[INS_DEGENERATE], rd[INS_INVERTED_COMPONENTS], rd[INS_COMPONENTS]);
    CHECK(rd[INS_HOLES] >= 1 && rd[INS_FLIPPED_EDGES] > 0 && rd[INS_DUP_FACES] >= 1 && rd[INS_DEGENERATE] >= 1 && rd[INS_INVERTED_COMPONENTS] >= 1,
          "inspetor acha buraco, faces viradas, duplicada, degenerada e parte do avesso");
    std::string log = repair(d, 64, false);
    auto rr = ins(d);
    std::printf("reparo: %s\n  depois: borda %.0f nm %.0f viradas %.0f avesso %.0f degen %.0f dupl %.0f\n", log.c_str(), rr[INS_BORDER_EDGES],
        rr[INS_NONMANIFOLD_EDGES], rr[INS_FLIPPED_EDGES], rr[INS_INVERTED_COMPONENTS], rr[INS_DEGENERATE], rr[INS_DUP_FACES]);
    CHECK(rr[INS_BORDER_EDGES] == 0 && rr[INS_FLIPPED_EDGES] == 0 && rr[INS_INVERTED_COMPONENTS] == 0 && rr[INS_DEGENERATE] == 0
          && rr[INS_DUP_FACES] == 0 && rr[INS_NONMANIFOLD_EDGES] == 0, "reparo deixa a malha fechada e coerente");

    // cruzamento: duas esferas sobrepostas como malhas separadas
    CMesh two = s; int o2 = two.V();
    for (size_t i = 0; i < s.pos.size(); ++i) two.pos.push_back(s.pos[i] + (i % 3 == 0 ? 0.5f : 0.f));
    for (int x : s.idx) two.idx.push_back(o2 + x);
    auto rt = ins(two);
    CHECK(rt[INS_INTERSECTIONS] > 10 && rt[INS_COMPONENTS] == 2, "acha faces que se atravessam");

    // simplificacao
    for (float frac : {0.5f, 0.2f, 0.08f}) {
        CMesh q = s;
        int target = static_cast<int>(s.T() * frac);
        std::string dl = decimate(q, target);
        auto rq = ins(q);
        char what[128];
        std::snprintf(what, sizeof what, "simplificar a %.0f%%: %s, fechada, manifold, sem dobras, volume %.4f", 100 * frac, dl.c_str(), rq[INS_VOLUME]);
        CHECK(rq[INS_BORDER_EDGES] == 0 && rq[INS_NONMANIFOLD_EDGES] == 0 && rq[INS_FLIPPED_EDGES] == 0 && q.T() <= target * 1.1 + 4
              && std::fabs(rq[INS_VOLUME] - r[INS_VOLUME]) < 0.05f * r[INS_VOLUME], what);
    }

    // impressao: suspensos e espessura
    std::vector<float> per;
    auto oh = overhangs(s, 45.f, per);
    CMesh sl = fromField(field(R, slab), R);
    std::vector<float> per2;
    auto oh2 = overhangs(sl, 45.f, per2);
    std::printf("suspenso: esfera %.3f (proj %.3f), placa %.4f\n", oh[0], oh[1], oh2[0]);
    CHECK(oh[0] > 0.2f && oh2[0] < 0.02f, "esfera tem area suspensa; placa deitada nao");
    auto th = thickness(sl, 0.1f, per2);
    int near = 0, cnt = 0;
    for (int v = 0; v < sl.V(); ++v) if (std::fabs(sl.nor[3 * v + 1]) > 0.95f && per2[v] > 0) { ++cnt; if (std::fabs(per2[v] - 0.4f) < 0.05f) ++near; }
    std::printf("espessura placa: min %.3f media %.3f; faces grandes %d/%d com ~0.40\n", th[0], th[1], near, cnt);
    CHECK(cnt > 0 && near > 0.9 * cnt, "espessura da placa (0.4) medida certa");

    // textura projetada: metade esquerda vermelha, direita azul
    const int W = 128;
    std::vector<uint32_t> img(W * W); std::vector<uint8_t> mask(W * W, 0);
    for (int y = 0; y < W; ++y) for (int x = 0; x < W; ++x) {
        img[y * W + x] = x < W / 2 ? 0xFFFF0000u : 0xFF0000FFu;
        float dx = x - 63.5f, dy = y - 63.5f; mask[y * W + x] = dx * dx + dy * dy < 50 * 50;
    }
    float pts[] = {0.3f, 0.f, -0.52f, -0.3f, 0.f, -0.52f, 0.f, 0.f, 0.6f};  // frente x>0 (esq. da imagem), frente x<0, costas
    std::vector<float> pr;
    projectImage(s.pos.data(), s.V(), s.idx.data(), s.T(), img.data(), mask.data(), W, W, pts, 3, pr);
    std::printf("projecao: p0 (%.2f %.2f %.2f w%.2f) p1 (%.2f %.2f %.2f w%.2f) costas w%.2f\n", pr[0], pr[1], pr[2], pr[3], pr[4], pr[5], pr[6], pr[7], pr[11]);
    CHECK(pr[0] > 0.9f && pr[3] > 0.5f && pr[6] > 0.9f && pr[7] > 0.5f && pr[11] == 0.f, "textura da foto na frente, nada nas costas");

    // dividir com pinos
    std::vector<float> f = field(R, sphere), a, b;
    float lo[3] = {-0.6f, -0.6f, -0.6f}, hi[3] = {0.6f, 0.6f, 0.6f};
    pieceField(f.data(), R, lo, hi, 2, 1, 1, 0, 0, 0, 0.08f, 0.01f, a);
    pieceField(f.data(), R, lo, hi, 2, 1, 1, 1, 0, 0, 0.08f, 0.01f, b);
    CMesh ma = fromField(a, R), mb = fromField(b, R);
    auto ra = ins(ma), rb = ins(mb);
    float maxXa = -9, minXb = 9;
    for (int v = 0; v < ma.V(); ++v) maxXa = std::max(maxXa, ma.pos[3 * v]);
    for (int v = 0; v < mb.V(); ++v) minXb = std::min(minXb, mb.pos[3 * v]);
    std::printf("pecas: A vol %.3f borda %.0f (vai ate x=%.3f), B vol %.3f borda %.0f (comeca em x=%.3f), soma %.3f\n", ra[INS_VOLUME], ra[INS_BORDER_EDGES], maxXa,
        rb[INS_VOLUME], rb[INS_BORDER_EDGES], minXb, ra[INS_VOLUME] + rb[INS_VOLUME]);
    CHECK(ra[INS_BORDER_EDGES] == 0 && rb[INS_BORDER_EDGES] == 0 && ra[INS_NONMANIFOLD_EDGES] == 0 && rb[INS_NONMANIFOLD_EDGES] == 0, "pecas fechadas e manifold");
    CHECK(maxXa > 0.15f && minXb > -0.05f, "peca A tem o pino entrando na B");
    CHECK(std::fabs(ra[INS_VOLUME] + rb[INS_VOLUME] - r[INS_VOLUME]) < 0.06f, "as duas pecas somam a esfera");
    // escalar uma parte (edicao por conversa): esfera pequena 1,5x maior, a grande igual
    {
        std::vector<float> g(R * R * R); float hh = 2.f / (R - 1);
        for (int i = 0; i < R; ++i) for (int j = 0; j < R; ++j) for (int k = 0; k < R; ++k) {
            float x = -1 + i * hh, y = -1 + j * hh, z = -1 + k * hh;
            float a = std::sqrt((x + 0.3f) * (x + 0.3f) + y * y + z * z) - 0.35f, b = std::sqrt((x - 0.55f) * (x - 0.55f) + y * y + z * z) - 0.15f;
            g[(i * R + j) * R + k] = std::max(-8.f, std::min(8.f, -std::min(a, b) / hh));
        }
        auto vol = [&](const std::vector<float>& f, float x0, float x1) { CMesh m = fromField(f, R); double v = 0;
            for (int t = 0; t < m.T(); ++t) { const float* A = &m.pos[3 * m.idx[3 * t]]; const float* B = &m.pos[3 * m.idx[3 * t + 1]]; const float* C = &m.pos[3 * m.idx[3 * t + 2]];
                float cx = (A[0] + B[0] + C[0]) / 3; if (cx < x0 || cx > x1) continue;
                v += (A[0] * (B[1] * C[2] - B[2] * C[1]) - A[1] * (B[0] * C[2] - B[2] * C[0]) + A[2] * (B[0] * C[1] - B[1] * C[0])) / 6.0; } return v; };
        double small0 = vol(g, 0.3f, 1.f), big0 = vol(g, -1.f, 0.1f);
        float pr[9] = {0.55f, 0.f, 0.f, 0.17f, 0.17f, 0.17f, 1.5f, 1.5f, 1.5f};
        std::string lg = opScaleRegion(g.data(), nullptr, R, pr, 9);
        double small1 = vol(g, 0.3f, 1.f), big1 = vol(g, -1.f, 0.1f);
        std::printf("escalar parte: %s; pequena %.4f -> %.4f (x%.2f), grande %.4f -> %.4f\n", lg.c_str(), small0, small1, small1 / small0, big0, big1);
        CHECK(small1 / small0 > 2.8 && small1 / small0 < 4.0 && std::fabs(big1 - big0) < 0.01 * big0, "escalar so a parte pedida (1,5x -> ~3,4x volume)");
    }
    std::printf(fails ? "%d FALHA(S)\n" : "TUDO OK\n", fails);
    return fails;
}
