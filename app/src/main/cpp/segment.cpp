#include "segment.h"

#include <algorithm>
#include <cmath>
#include <vector>

#include "volume_detail.h"

namespace p3d {
namespace {

constexpr float OUTV = -8.f;   // "bem fora" (igual ao volume.cpp)
constexpr int MAX_PARTS = 16;
constexpr int SEG_RES = 128;   // acima disso a divisao e feita numa grade reduzida

inline size_t at(int R, int i, int j, int k) { return (static_cast<size_t>(i) * R + j) * R + k; }

struct Rec {
    int kind = 0;        // veja PI_KIND
    int sceneLabel = 0;
    bool alive = true;
};

// Chama fn(w) para cada vizinho 6 de q.
template <class F>
inline void nb6(int R, size_t q, F&& fn) {
    const size_t RR = static_cast<size_t>(R) * R;
    const int k = static_cast<int>(q % R);
    const int j = static_cast<int>((q / R) % R);
    const int i = static_cast<int>(q / RR);
    if (i > 0) fn(q - RR);
    if (i < R - 1) fn(q + RR);
    if (j > 0) fn(q - R);
    if (j < R - 1) fn(q + R);
    if (k > 0) fn(q - 1);
    if (k < R - 1) fn(q + 1);
}

int newPart(std::vector<Rec>& recs, int kind, int sceneLabel = 0) {
    Rec r;
    r.kind = kind;
    r.sceneLabel = sceneLabel;
    recs.push_back(r);
    return static_cast<int>(recs.size());  // ids comecam em 1
}

// Espalha as pecas para os voxels ocupados ainda sem dona (camada por camada = vizinha mais proxima).
void fillUnassigned(const std::vector<uint8_t>& occ, int R, std::vector<int>& P) {
    std::vector<size_t> cur, nxt;
    const size_t N = occ.size();
    for (size_t q = 0; q < N; ++q)
        if (P[q] > 0) cur.push_back(q);
    while (!cur.empty()) {
        nxt.clear();
        for (size_t q : cur) {
            const int p = P[q];
            nb6(R, q, [&](size_t w) {
                if (occ[w] && P[w] == 0) {
                    P[w] = p;
                    nxt.push_back(w);
                }
            });
        }
        cur.swap(nxt);
    }
}

// ───────────── corpo de revolucao (eixo y) + apendices + segmentos de altura ─────────────

bool axialSplit(const std::vector<uint8_t>& C, int R, long long csize, std::vector<int>& P, std::vector<Rec>& recs) {
    const size_t N = C.size();
    int cu = R / 2, cv = R / 2;
    float ins = 0;
    if (!detail::footprintCenter(C, R, 1, cu, cv, ins)) return false;
    const int nR = static_cast<int>(std::sqrt(2.f) * R) + 3;
    std::vector<float> rad(static_cast<size_t>(R) * R);
    for (int i = 0; i < R; ++i)
        for (int k = 0; k < R; ++k) {
            const float du = static_cast<float>(i - cu), dv = static_cast<float>(k - cv);
            rad[static_cast<size_t>(i) * R + k] = std::sqrt(du * du + dv * dv);
        }
    auto bin = [&](int i, int j, int k) {
        return static_cast<size_t>(static_cast<int>(rad[static_cast<size_t>(i) * R + k] + 0.5f)) * R + j;
    };
    std::vector<int> tot(static_cast<size_t>(nR) * R, 0), oc(static_cast<size_t>(nR) * R, 0);
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const size_t b = bin(i, j, k);
                tot[b]++;
                oc[b] += C[at(R, i, j, k)];
            }
    long long inter = 0, uni = 0;
    for (size_t b = 0; b < tot.size(); ++b) {
        if (tot[b] == 0) continue;
        if (2 * oc[b] > tot[b]) {
            inter += oc[b];
            uni += tot[b];
        } else {
            uni += oc[b];
        }
    }
    const float rot = uni > 0 ? static_cast<float>(inter) / static_cast<float>(uni) : 0.f;
    std::vector<uint8_t> core(N, 0);
    long long ncore = 0;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const size_t q = at(R, i, j, k);
                if (!C[q]) continue;
                const size_t b = bin(i, j, k);
                if (2 * oc[b] >= tot[b]) {
                    core[q] = 1;
                    ++ncore;
                }
            }
    if (rot < 0.7f || ncore < 0.5 * csize) return false;

    std::vector<float> coreR(R, 0.f);
    std::vector<long long> coreCount(R, 0);
    int hlo = R, hhi = -1;
    float bodyR = 0;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                if (!core[at(R, i, j, k)]) continue;
                const float r = rad[static_cast<size_t>(i) * R + k];
                coreR[j] = std::max(coreR[j], r);
                coreCount[j]++;
                hlo = std::min(hlo, j);
                hhi = std::max(hhi, j);
                bodyR = std::max(bodyR, r);
            }
    if (hhi < hlo) return false;
    const int coreH = hhi - hlo + 1;

    // apendices: o que sobra fora do corpo redondo (alca, bico, pes)
    // (sem a camada colada no corpo: a borda do corpo as vezes fica abaixo de 50% e ligaria tudo)
    std::vector<uint8_t> rest(N, 0);
    {
        auto coreD = detail::dilate(core, R, 1);
        for (size_t q = 0; q < N; ++q) rest[q] = C[q] && !coreD[q];
    }
    std::vector<int> sizes;
    auto lab = detail::components(rest, R, sizes);
    const size_t nc = sizes.size();
    std::vector<float> cmax(nc, 0.f);
    std::vector<int> chmin(nc, R), chmax(nc, -1);
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const int c = lab[at(R, i, j, k)];
                if (c < 0) continue;
                cmax[c] = std::max(cmax[c], rad[static_cast<size_t>(i) * R + k]);
                chmin[c] = std::min(chmin[c], j);
                chmax[c] = std::max(chmax[c], j);
            }
    std::vector<int> accepted(nc, 0);
    // o que sai bem para fora do corpo (alca, bico) vale mesmo pequeno; o resto precisa ser maior
    const long long minOut = std::max<long long>(30, static_cast<long long>(0.008 * csize));
    const long long minPartial = std::max<long long>(40, static_cast<long long>(0.02 * csize));
    for (size_t c = 0; c < nc; ++c) {
        if (sizes[c] < minOut) continue;
        float localR = 0;
        for (int j = std::max(chmin[c], hlo); j <= std::min(chmax[c], hhi); ++j) localR = std::max(localR, coreR[j]);
        if (localR <= 0) localR = bodyR;
        const bool sticksOut = cmax[c] > 1.45f * localR + 1.5f;
        const bool partial = sizes[c] >= minPartial && (chmax[c] - chmin[c] + 1) < 0.75f * coreH &&
                             cmax[c] > 1.15f * localR + 1.f;
        if (sticksOut || partial) accepted[c] = newPart(recs, 1);
    }

    // segmentos de altura: corta onde o raio do corpo da um degrau (media de 3 fatias antes x depois).
    // Pontas arredondadas (esfera, fundo curvo) mudam de raio aos poucos e nao viram pecas.
    std::vector<std::pair<int, int>> ranges;
    {
        auto mean = [&](int a, int b) {
            double s = 0;
            int n = 0;
            for (int j = std::max(a, hlo); j <= std::min(b, hhi); ++j) {
                s += coreR[j];
                ++n;
            }
            return n > 0 ? static_cast<float>(s / n) : 0.f;
        };
        // cortes: degraus (raio muda de repente) e pescocos (raio bem menor que dos dois lados)
        std::vector<std::pair<int, bool>> cuts;  // (fatia, e degrau)
        int last = hlo;
        for (int j = hlo + 3; j <= hhi - 2; ++j) {
            if (j - last < 3) continue;
            const float A = std::max(mean(j - 3, j - 1), 0.5f), B = std::max(mean(j, j + 2), 0.5f);
            if (std::max(A, B) / std::min(A, B) > 1.7f && std::fabs(A - B) > 0.12f * bodyR) {
                cuts.push_back({j, true});
                last = j;
                continue;
            }
            const float rj = mean(j - 1, j + 1);
            bool localMin = true;
            for (int t = j - 3; t <= j + 3 && localMin; ++t)
                if (t != j && t >= hlo && t <= hhi && mean(t - 1, t + 1) < rj) localMin = false;
            if (!localMin) continue;
            float leftMax = 0, rightMax = 0;
            for (int t = hlo; t < j; ++t) leftMax = std::max(leftMax, coreR[t]);
            for (int t = j + 1; t <= hhi; ++t) rightMax = std::max(rightMax, coreR[t]);
            if (rj < 0.5f * std::min(leftMax, rightMax) && std::min(leftMax, rightMax) - rj > 0.12f * bodyR) {
                cuts.push_back({j, false});
                last = j;
            }
        }
        int start = hlo;
        std::vector<bool> stepCut;
        for (auto& c : cuts) {
            ranges.push_back({start, c.first - 1});
            stepCut.push_back(c.second);
            start = c.first;
        }
        ranges.push_back({start, hhi});
        // degrau de verdade: o raio dos dois lados do corte tem que ser bem diferente
        for (size_t s = 0; s + 1 < ranges.size();) {
            const int cut = ranges[s + 1].first;
            const float A = std::max(mean(cut - 2, cut - 1), 0.5f), B = std::max(mean(cut, cut + 1), 0.5f);
            if (stepCut[s] && std::max(A, B) / std::min(A, B) < 1.4f) {
                ranges[s].second = ranges[s + 1].second;
                ranges.erase(ranges.begin() + static_cast<long>(s) + 1);
                stepCut.erase(stepCut.begin() + static_cast<long>(s));
            } else {
                ++s;
            }
        }
    }
    struct Seg {
        int a, b;
        long long n;
        double r;
    };
    std::vector<Seg> segs;
    for (auto& rg : ranges) {
        Seg s{rg.first, rg.second, 0, 0};
        for (int j = s.a; j <= s.b; ++j) {
            s.n += coreCount[j];
            s.r += coreR[j];
        }
        s.r /= (s.b - s.a + 1);
        segs.push_back(s);
    }
    while (segs.size() > 1) {
        int worst = -1;
        for (size_t s = 0; s < segs.size(); ++s) {
            const bool small = segs[s].n < 0.02 * csize || segs[s].b - segs[s].a + 1 < 3;
            if (small && (worst < 0 || segs[s].n < segs[worst].n)) worst = static_cast<int>(s);
        }
        if (worst < 0) break;
        int nbIdx;
        if (worst == 0) nbIdx = 1;
        else if (worst == static_cast<int>(segs.size()) - 1) nbIdx = worst - 1;
        else {
            const double r = std::max(segs[worst].r, 0.5);
            const double a = std::fabs(std::log(r / std::max(segs[worst - 1].r, 0.5)));
            const double b = std::fabs(std::log(r / std::max(segs[worst + 1].r, 0.5)));
            nbIdx = a <= b ? worst - 1 : worst + 1;
        }
        Seg& t = segs[nbIdx];
        const Seg& w = segs[worst];
        const double nn = static_cast<double>(t.n + w.n);
        t.r = nn > 0 ? (t.r * t.n + w.r * w.n) / nn : t.r;
        t.n += w.n;
        t.a = std::min(t.a, w.a);
        t.b = std::max(t.b, w.b);
        segs.erase(segs.begin() + worst);
    }
    size_t mainSeg = 0;
    for (size_t s = 1; s < segs.size(); ++s)
        if (segs[s].n > segs[mainSeg].n) mainSeg = s;
    std::vector<int> segId(segs.size());
    for (size_t s = 0; s < segs.size(); ++s) segId[s] = newPart(recs, s == mainSeg ? 0 : 2);
    std::vector<int> idOfHeight(R, 0);
    for (size_t s = 0; s < segs.size(); ++s)
        for (int j = segs[s].a; j <= segs[s].b; ++j) idOfHeight[j] = segId[s];

    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const size_t q = at(R, i, j, k);
                if (core[q]) P[q] = idOfHeight[j];
                else if (lab[q] >= 0 && accepted[lab[q]] > 0) P[q] = accepted[lab[q]];
            }
    return true;
}

// ───────────── estreitamentos: nucleos grossos (abertura morfologica) + membros finos ─────────────

bool openingSplit(const std::vector<uint8_t>& C, int R, long long csize, std::vector<int>& P, std::vector<Rec>& recs) {
    const size_t N = C.size();
    std::vector<uint8_t> notC(N);
    for (size_t q = 0; q < N; ++q) notC[q] = !C[q];
    std::vector<float> d2;
    detail::sqEdt(notC, R, d2);
    float maxD2 = 0;
    for (size_t q = 0; q < N; ++q)
        if (C[q]) maxD2 = std::max(maxD2, d2[q]);
    const float maxD = std::sqrt(maxD2);
    if (maxD < 3.f) return false;  // fino demais em toda parte

    for (float fr : {0.5f, 0.38f}) {
        const float r0 = std::max(2.f, fr * maxD);
        std::vector<uint8_t> E(N, 0);
        long long nE = 0;
        for (size_t q = 0; q < N; ++q) {
            E[q] = C[q] && d2[q] > r0 * r0;
            nE += E[q];
        }
        if (nE == 0) continue;
        std::vector<float> dE;
        detail::sqEdt(E, R, dE);
        const float lim = (r0 + 0.5f) * (r0 + 0.5f);
        std::vector<uint8_t> T(N, 0);
        long long nT = 0;
        for (size_t q = 0; q < N; ++q) {
            T[q] = C[q] && dE[q] <= lim;
            nT += T[q];
        }
        if (nT > 0.93 * csize || nT < 0.08 * csize) continue;

        std::vector<int> tsz;
        auto tl = detail::components(T, R, tsz);
        std::vector<uint8_t> bigT(tsz.size(), 0);
        int nBigT = 0;
        int largestT = -1;
        for (size_t c = 0; c < tsz.size(); ++c)
            if (tsz[c] >= 0.04 * csize) {
                bigT[c] = 1;
                ++nBigT;
                if (largestT < 0 || tsz[c] > tsz[largestT]) largestT = static_cast<int>(c);
            }
        std::vector<uint8_t> big(N, 0), rest(N, 0);
        for (size_t q = 0; q < N; ++q) {
            big[q] = tl[q] >= 0 && bigT[tl[q]];
            rest[q] = C[q] && !big[q];
        }
        std::vector<int> rsz;
        auto rl = detail::components(rest, R, rsz);
        std::vector<long long> contact(rsz.size(), 0);
        for (size_t q = 0; q < N; ++q) {
            if (rl[q] < 0) continue;
            bool touch = false;
            nb6(R, q, [&](size_t w) {
                if (big[w]) touch = true;
            });
            if (touch) contact[rl[q]]++;
        }
        // membro de verdade: grande e preso por uma "raiz" pequena (uma casca fina encosta em tudo)
        std::vector<uint8_t> limb(rsz.size(), 0);
        int nLimb = 0;
        for (size_t c = 0; c < rsz.size(); ++c)
            if (rsz[c] >= 0.03 * csize && contact[c] <= 0.25 * rsz[c]) {
                limb[c] = 1;
                ++nLimb;
            }
        if (nBigT + nLimb < 2) continue;

        std::vector<int> tid(tsz.size(), 0), rid(rsz.size(), 0);
        for (size_t c = 0; c < tsz.size(); ++c)
            if (bigT[c]) tid[c] = newPart(recs, static_cast<int>(c) == largestT ? 0 : 5);
        for (size_t c = 0; c < rsz.size(); ++c)
            if (limb[c]) rid[c] = newPart(recs, 5);
        for (size_t q = 0; q < N; ++q) {
            if (big[q]) P[q] = tid[tl[q]];
            else if (rl[q] >= 0 && limb[rl[q]]) P[q] = rid[rl[q]];
        }
        return true;
    }
    return false;
}

// Junta pecas pequenas na vizinha com mais contato e limita a quantidade.
void mergeSmall(std::vector<int>& P, std::vector<Rec>& recs, int R, long long total) {
    const size_t N = P.size();
    std::vector<uint8_t> keep(recs.size() + 1, 0);  // pecas soltas medias: ficam como estao
    for (int iter = 0; iter < 96; ++iter) {
        const int K = static_cast<int>(recs.size());
        std::vector<long long> size(K + 1, 0);
        for (size_t q = 0; q < N; ++q)
            if (P[q] > 0) size[P[q]]++;
        int alive = 0;
        for (int p = 1; p <= K; ++p) {
            if (size[p] == 0) recs[p - 1].alive = false;
            if (recs[p - 1].alive) ++alive;
        }
        int s = -1;
        for (int p = 1; p <= K; ++p) {
            if (!recs[p - 1].alive || (keep[p] && alive <= MAX_PARTS)) continue;
            const bool tooSmall = size[p] < 0.008 * total;
            if ((tooSmall || alive > MAX_PARTS) && (s < 0 || size[p] < size[s])) s = p;
        }
        if (s < 0) break;
        std::vector<long long> cont(K + 1, 0);
        for (size_t q = 0; q < N; ++q) {
            if (P[q] != s) continue;
            nb6(R, q, [&](size_t w) {
                const int o = P[w];
                if (o > 0 && o != s) cont[o]++;
            });
        }
        int t = -1;
        for (int p = 1; p <= K; ++p)
            if (cont[p] > 0 && (t < 0 || cont[p] > cont[t])) t = p;
        if (t < 0) {
            // peca solta (nao encosta em nenhuma): minuscula some, media fica
            if (size[s] < 0.005 * total || alive > MAX_PARTS) {
                for (size_t q = 0; q < N; ++q)
                    if (P[q] == s) P[q] = 0;
                recs[s - 1].alive = false;
            } else {
                keep[s] = 1;
                recs[s - 1].kind = 3;
            }
            continue;
        }
        for (size_t q = 0; q < N; ++q)
            if (P[q] == s) P[q] = t;
        recs[s - 1].alive = false;
    }
}

std::vector<Rec> segmentCore(const float* f, const uint8_t* sl, int R, std::vector<int>& P) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<uint8_t> occ(N);
    long long total = 0;
    for (size_t q = 0; q < N; ++q) {
        occ[q] = f[q] > 0.f;
        total += occ[q];
    }
    P.assign(N, 0);
    std::vector<Rec> recs;
    if (total == 0) return recs;

    if (sl) {
        std::vector<long long> cnt(256, 0);
        for (size_t q = 0; q < N; ++q)
            if (occ[q]) cnt[sl[q]]++;
        const long long minCnt = std::max<long long>(20, static_cast<long long>(0.01 * total));
        int distinct = 0;
        for (int l = 1; l < 256; ++l)
            if (cnt[l] >= minCnt) ++distinct;
        if (distinct >= 2) {
            std::vector<int> map(256, 0);
            for (int l = 1; l < 256; ++l)
                if (cnt[l] >= minCnt) map[l] = newPart(recs, 4, l);
            for (size_t q = 0; q < N; ++q)
                if (occ[q]) P[q] = map[sl[q]];
            fillUnassigned(occ, R, P);
            mergeSmall(P, recs, R, total);
            return recs;
        }
    }

    std::vector<int> sizes;
    auto comp = detail::components(occ, R, sizes);
    int largest = 0;
    for (size_t c = 1; c < sizes.size(); ++c)
        if (sizes[c] > sizes[largest]) largest = static_cast<int>(c);
    for (size_t c = 0; c < sizes.size(); ++c) {
        if (sizes[c] < 0.02 * total) {
            if (sizes[c] >= 0.005 * total) {
                const int id = newPart(recs, 3);
                for (size_t q = 0; q < N; ++q)
                    if (comp[q] == static_cast<int>(c)) P[q] = id;
            }
            continue;
        }
        std::vector<uint8_t> C(N, 0);
        for (size_t q = 0; q < N; ++q) C[q] = comp[q] == static_cast<int>(c);
        const bool ok = axialSplit(C, R, sizes[c], P, recs) || openingSplit(C, R, sizes[c], P, recs);
        if (!ok) {
            const int id = newPart(recs, static_cast<int>(c) == largest ? 0 : 3);
            for (size_t q = 0; q < N; ++q)
                if (C[q]) P[q] = id;
        }
    }
    fillUnassigned(occ, R, P);
    mergeSmall(P, recs, R, total);
    return recs;
}

float trilinear(const float* f, int R, float x, float y, float z) {
    const int x0 = std::min(static_cast<int>(x), R - 2), y0 = std::min(static_cast<int>(y), R - 2),
              z0 = std::min(static_cast<int>(z), R - 2);
    const float tx = x - x0, ty = y - y0, tz = z - z0;
    auto S = [&](int a, int b, int c) { return f[at(R, x0 + a, y0 + b, z0 + c)]; };
    const float c00 = S(0, 0, 0) * (1 - tz) + S(0, 0, 1) * tz;
    const float c01 = S(0, 1, 0) * (1 - tz) + S(0, 1, 1) * tz;
    const float c10 = S(1, 0, 0) * (1 - tz) + S(1, 0, 1) * tz;
    const float c11 = S(1, 1, 0) * (1 - tz) + S(1, 1, 1) * tz;
    const float c0 = c00 * (1 - ty) + c01 * ty, c1 = c10 * (1 - ty) + c11 * ty;
    return c0 * (1 - tx) + c1 * tx;
}

}  // namespace

std::vector<float> segmentParts(const float* f, const uint8_t* sceneLabels, int R, std::vector<uint8_t>& out) {
    const size_t N = static_cast<size_t>(R) * R * R;
    out.assign(N, 0);
    std::vector<int> P;
    std::vector<Rec> recs;
    std::vector<uint8_t> occ(N);
    for (size_t q = 0; q < N; ++q) occ[q] = f[q] > 0.f;

    if (R > SEG_RES) {
        const int Rs = SEG_RES;
        const size_t Ns = static_cast<size_t>(Rs) * Rs * Rs;
        const float sc = static_cast<float>(R - 1) / (Rs - 1);
        std::vector<float> fs(Ns);
        std::vector<uint8_t> ls(sceneLabels ? Ns : 0);
        for (int i = 0; i < Rs; ++i)
            for (int j = 0; j < Rs; ++j)
                for (int k = 0; k < Rs; ++k) {
                    fs[at(Rs, i, j, k)] = trilinear(f, R, i * sc, j * sc, k * sc);
                    if (sceneLabels) {
                        const int a = std::min(R - 1, static_cast<int>(i * sc + 0.5f));
                        const int b = std::min(R - 1, static_cast<int>(j * sc + 0.5f));
                        const int c = std::min(R - 1, static_cast<int>(k * sc + 0.5f));
                        ls[at(Rs, i, j, k)] = sceneLabels[at(R, a, b, c)];
                    }
                }
        std::vector<int> Ps;
        recs = segmentCore(fs.data(), sceneLabels ? ls.data() : nullptr, Rs, Ps);
        P.assign(N, 0);
        for (int i = 0; i < R; ++i)
            for (int j = 0; j < R; ++j)
                for (int k = 0; k < R; ++k) {
                    const size_t q = at(R, i, j, k);
                    if (!occ[q]) continue;
                    const int a = std::min(Rs - 1, static_cast<int>(i / sc + 0.5f));
                    const int b = std::min(Rs - 1, static_cast<int>(j / sc + 0.5f));
                    const int c = std::min(Rs - 1, static_cast<int>(k / sc + 0.5f));
                    P[q] = Ps[at(Rs, a, b, c)];
                }
        fillUnassigned(occ, R, P);
    } else {
        recs = segmentCore(f, sceneLabels, R, P);
    }

    // ordena pelo tamanho: 1 = a maior
    const int K0 = static_cast<int>(recs.size());
    std::vector<long long> size(K0 + 1, 0);
    for (size_t q = 0; q < N; ++q)
        if (P[q] > 0) size[P[q]]++;
    std::vector<int> order;
    for (int p = 1; p <= K0; ++p)
        if (recs[p - 1].alive && size[p] > 0) order.push_back(p);
    std::sort(order.begin(), order.end(), [&](int a, int b) { return size[a] > size[b]; });
    if (order.size() > 255) order.resize(255);
    std::vector<int> newId(K0 + 1, 0);
    for (size_t r = 0; r < order.size(); ++r) newId[order[r]] = static_cast<int>(r) + 1;
    for (size_t q = 0; q < N; ++q) out[q] = static_cast<uint8_t>(P[q] > 0 ? newId[P[q]] : 0);
    const int K = static_cast<int>(order.size());

    std::vector<float> info(1 + static_cast<size_t>(K) * PART_INFO, 0.f);
    info[0] = static_cast<float>(K);
    if (K == 0) return info;
    const float h = 2.f / (R - 1);
    std::vector<double> sx(K + 1, 0), sy(K + 1, 0), sz(K + 1, 0);
    std::vector<long long> cnt(K + 1, 0), contactN(K + 1, 0);
    std::vector<int> lo(3 * (K + 1), R), hi(3 * (K + 1), -1);
    long long total = 0;
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k) {
                const int p = out[at(R, i, j, k)];
                if (p == 0) continue;
                ++total;
                cnt[p]++;
                sx[p] += i;
                sy[p] += j;
                sz[p] += k;
                const int c[3] = {i, j, k};
                for (int d = 0; d < 3; ++d) {
                    lo[3 * p + d] = std::min(lo[3 * p + d], c[d]);
                    hi[3 * p + d] = std::max(hi[3 * p + d], c[d]);
                }
            }
    // espessura (maior raio inscrito)
    std::vector<uint8_t> notOcc(N);
    for (size_t q = 0; q < N; ++q) notOcc[q] = out[q] == 0;
    std::vector<float> d2;
    detail::sqEdt(notOcc, R, d2);
    std::vector<float> thick(K + 1, 0.f);
    for (size_t q = 0; q < N; ++q)
        if (out[q]) thick[out[q]] = std::max(thick[out[q]], d2[q]);
    // contato com a peca principal: quantas regioes separadas (alca = 2)
    std::vector<uint8_t> contact(N, 0);
    for (size_t q = 0; q < N; ++q) {
        const int p = out[q];
        if (p <= 1) continue;
        bool touch = false;
        nb6(R, q, [&](size_t w) {
            if (out[w] == 1) touch = true;
        });
        if (touch) {
            contact[q] = 1;
            contactN[p]++;
        }
    }
    std::vector<int> regions(K + 1, 0);
    std::vector<uint8_t> seen(N, 0);
    std::vector<size_t> stack;
    for (size_t s = 0; s < N; ++s) {
        if (!contact[s] || seen[s]) continue;
        const int p = out[s];
        int n = 0;
        seen[s] = 1;
        stack.push_back(s);
        while (!stack.empty()) {
            const size_t q = stack.back();
            stack.pop_back();
            ++n;
            const int k = static_cast<int>(q % R);
            const int j = static_cast<int>((q / R) % R);
            const int i = static_cast<int>(q / (static_cast<size_t>(R) * R));
            for (int di = -1; di <= 1; ++di)
                for (int dj = -1; dj <= 1; ++dj)
                    for (int dk = -1; dk <= 1; ++dk) {
                        const int a = i + di, b = j + dj, c = k + dk;
                        if (a < 0 || b < 0 || c < 0 || a >= R || b >= R || c >= R) continue;
                        const size_t w = at(R, a, b, c);
                        if (contact[w] && !seen[w] && out[w] == p) {
                            seen[w] = 1;
                            stack.push_back(w);
                        }
                    }
        }
        if (n >= 3) regions[p]++;
    }
    for (int p = 1; p <= K; ++p) {
        float* o = info.data() + 1 + static_cast<size_t>(p - 1) * PART_INFO;
        const Rec& r = recs[order[p - 1] - 1];
        o[PI_SCENE_LABEL] = static_cast<float>(r.sceneLabel);
        o[PI_KIND] = static_cast<float>(p == 1 && r.kind == 5 ? 0 : r.kind);
        o[PI_FRACTION] = total > 0 ? static_cast<float>(cnt[p]) / total : 0.f;
        const double n = std::max<long long>(1, cnt[p]);
        o[PI_CENTER + 0] = -1.f + static_cast<float>(sx[p] / n) * h;
        o[PI_CENTER + 1] = -1.f + static_cast<float>(sy[p] / n) * h;
        o[PI_CENTER + 2] = -1.f + static_cast<float>(sz[p] / n) * h;
        for (int d = 0; d < 3; ++d) {
            o[PI_MIN + d] = -1.f + lo[3 * p + d] * h;
            o[PI_MAX + d] = -1.f + hi[3 * p + d] * h;
        }
        o[PI_CONTACTS] = static_cast<float>(regions[p]);
        o[PI_CONTACT_FRAC] = cnt[p] > 0 ? static_cast<float>(contactN[p]) / cnt[p] : 0.f;
        o[PI_THICKNESS] = std::sqrt(thick[p]) * h;
    }
    return info;
}

void partField(const float* f, const uint8_t* parts, int R, int L, std::vector<float>& out) {
    const size_t N = static_cast<size_t>(R) * R * R;
    out.assign(N, OUTV);
    int lo[3] = {R, R, R}, hi[3] = {-1, -1, -1};
    for (int i = 0; i < R; ++i)
        for (int j = 0; j < R; ++j)
            for (int k = 0; k < R; ++k)
                if (parts[at(R, i, j, k)] == L) {
                    const int c[3] = {i, j, k};
                    for (int d = 0; d < 3; ++d) {
                        lo[d] = std::min(lo[d], c[d]);
                        hi[d] = std::max(hi[d], c[d]);
                    }
                }
    if (hi[0] < 0) return;
    const int M = 4;
    for (int d = 0; d < 3; ++d) {
        lo[d] = std::max(0, lo[d] - M);
        hi[d] = std::min(R - 1, hi[d] + M);
    }
    const int nx = hi[0] - lo[0] + 1, ny = hi[1] - lo[1] + 1, nz = hi[2] - lo[2] + 1;
    auto li = [&](int x, int y, int z) { return (static_cast<size_t>(x) * ny + y) * nz + z; };
    // indicador: +1 nesta peca, -1 nas outras, 0 fora do objeto; borrado vira uma "distancia" suave do corte
    std::vector<float> d(static_cast<size_t>(nx) * ny * nz), t(d.size());
    for (int x = 0; x < nx; ++x)
        for (int y = 0; y < ny; ++y)
            for (int z = 0; z < nz; ++z) {
                const int p = parts[at(R, lo[0] + x, lo[1] + y, lo[2] + z)];
                d[li(x, y, z)] = p == L ? 1.f : (p != 0 ? -1.f : 0.f);
            }
    for (int pass = 0; pass < 2; ++pass) {
        for (int axis = 0; axis < 3; ++axis) {
            for (int x = 0; x < nx; ++x)
                for (int y = 0; y < ny; ++y)
                    for (int z = 0; z < nz; ++z) {
                        float s = 0;
                        int n = 0;
                        for (int o = -1; o <= 1; ++o) {
                            int a = x, b = y, c = z;
                            if (axis == 0) a += o;
                            else if (axis == 1) b += o;
                            else c += o;
                            if (a < 0 || b < 0 || c < 0 || a >= nx || b >= ny || c >= nz) continue;
                            s += d[li(a, b, c)];
                            ++n;
                        }
                        t[li(x, y, z)] = s / n;
                    }
            d.swap(t);
        }
    }
    for (int x = 0; x < nx; ++x)
        for (int y = 0; y < ny; ++y)
            for (int z = 0; z < nz; ++z) {
                const size_t q = at(R, lo[0] + x, lo[1] + y, lo[2] + z);
                out[q] = std::min(f[q], 2.f * d[li(x, y, z)]);
            }
}

void voxelizeMesh(const float* pos, int V, const int32_t* idx, int T, int R, std::vector<float>& out) {
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<uint8_t> votes(N, 0);
    const double h = 2.0 / (R - 1);
    std::vector<int> cnt, offs, list;
    std::vector<double> hits;
    for (int a = 0; a < 3; ++a) {
        const int u = a == 0 ? 1 : 0, v = a == 2 ? 1 : 2;
        cnt.assign(static_cast<size_t>(R) * R, 0);
        offs.assign(cnt.size() + 1, 0);
        auto cellRange = [&](double lo, double hi, int& c0, int& c1) {
            c0 = std::max(0, static_cast<int>(std::ceil((lo + 1.0) / h - 1e-6)));
            c1 = std::min(R - 1, static_cast<int>(std::floor((hi + 1.0) / h + 1e-6)));
        };
        for (int pass = 0; pass < 2; ++pass) {
            if (pass == 1) {
                for (size_t c = 0; c < cnt.size(); ++c) offs[c + 1] = offs[c] + cnt[c];
                list.assign(static_cast<size_t>(offs.back()), 0);
                std::fill(cnt.begin(), cnt.end(), 0);
            }
            for (int t = 0; t < T; ++t) {
                const int i0 = idx[3 * t], i1 = idx[3 * t + 1], i2 = idx[3 * t + 2];
                if (i0 < 0 || i1 < 0 || i2 < 0 || i0 >= V || i1 >= V || i2 >= V) continue;
                const double u0 = pos[3 * i0 + u], u1 = pos[3 * i1 + u], u2 = pos[3 * i2 + u];
                const double v0 = pos[3 * i0 + v], v1 = pos[3 * i1 + v], v2 = pos[3 * i2 + v];
                int cu0, cu1, cv0, cv1;
                cellRange(std::min(u0, std::min(u1, u2)), std::max(u0, std::max(u1, u2)), cu0, cu1);
                cellRange(std::min(v0, std::min(v1, v2)), std::max(v0, std::max(v1, v2)), cv0, cv1);
                for (int cu = cu0; cu <= cu1; ++cu)
                    for (int cv = cv0; cv <= cv1; ++cv) {
                        const size_t c = static_cast<size_t>(cu) * R + cv;
                        if (pass == 0) cnt[c]++;
                        else list[static_cast<size_t>(offs[c]) + cnt[c]++] = t;
                    }
            }
        }
        for (int cu = 0; cu < R; ++cu)
            for (int cv = 0; cv < R; ++cv) {
                const size_t c = static_cast<size_t>(cu) * R + cv;
                if (offs[c] == offs[c + 1]) continue;
                // raio levemente deslocado do centro do voxel: evita passar exatamente por vertices
                const double pu = -1.0 + cu * h + 1.37e-4 * h, pv = -1.0 + cv * h + 2.71e-4 * h;
                hits.clear();
                for (int s = offs[c]; s < offs[c + 1]; ++s) {
                    const int t = list[static_cast<size_t>(s)];
                    const int ia = idx[3 * t], ib = idx[3 * t + 1], ic = idx[3 * t + 2];
                    const double Au = pos[3 * ia + u], Av = pos[3 * ia + v], Aa = pos[3 * ia + a];
                    const double Bu = pos[3 * ib + u], Bv = pos[3 * ib + v], Ba = pos[3 * ib + a];
                    const double Cu = pos[3 * ic + u], Cv = pos[3 * ic + v], Ca = pos[3 * ic + a];
                    const double d1 = (Bu - Au) * (pv - Av) - (Bv - Av) * (pu - Au);
                    const double d2 = (Cu - Bu) * (pv - Bv) - (Cv - Bv) * (pu - Bu);
                    const double d3 = (Au - Cu) * (pv - Cv) - (Av - Cv) * (pu - Cu);
                    const bool inside = (d1 >= 0 && d2 >= 0 && d3 >= 0) || (d1 <= 0 && d2 <= 0 && d3 <= 0);
                    if (!inside) continue;
                    const double area = d1 + d2 + d3;
                    if (std::fabs(area) < 1e-18) continue;
                    hits.push_back((d2 * Aa + d3 * Ba + d1 * Ca) / area);
                }
                std::sort(hits.begin(), hits.end());
                for (size_t m = 0; m + 1 < hits.size(); m += 2) {
                    const int k0 = std::max(0, static_cast<int>(std::ceil((hits[m] + 1.0) / h)));
                    const int k1 = std::min(R - 1, static_cast<int>(std::floor((hits[m + 1] + 1.0) / h)));
                    for (int kk = k0; kk <= k1; ++kk) {
                        int co[3];
                        co[a] = kk;
                        co[u] = cu;
                        co[v] = cv;
                        votes[at(R, co[0], co[1], co[2])]++;
                    }
                }
            }
    }
    std::vector<float> occF(N);
    for (size_t q = 0; q < N; ++q) occF[q] = votes[q] >= 2 ? 1.f : -1.f;
    detail::sdfFromField(occF.data(), R, 0.f, out);
}

}  // namespace p3d
