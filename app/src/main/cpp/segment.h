#pragma once
#include <cstdint>
#include <vector>

// Separacao do objeto em pecas (para a visao explodida) e utilitarios ligados a isso.
// Mesma grade do volume.h: f[(i * R + j) * R + k], x = i, y = j (para cima), z = k, cena em [-1, 1].
namespace p3d {

// Campos de cada peca em segmentParts (PART_INFO floats por peca, depois do primeiro valor = K).
enum PartInfo : int {
    PI_SCENE_LABEL = 0,   // rotulo da cena (geracao por partes) ou 0
    PI_KIND = 1,          // 0 principal, 1 apendice lateral, 2 segmento de altura, 3 peca separada,
                          // 4 peca da cena, 5 parte (pelo estreitamento)
    PI_FRACTION = 2,      // fracao do volume total
    PI_CENTER = 3,        // centro de massa xyz (cena)
    PI_MIN = 6,           // caixa minima xyz
    PI_MAX = 9,           // caixa maxima xyz
    PI_CONTACTS = 12,     // regioes de contato com a peca principal (2 ou mais = alca)
    PI_CONTACT_FRAC = 13, // fracao dos voxels da peca encostados na principal
    PI_THICKNESS = 14,    // maior raio inscrito (cena)
    PI_RESERVED = 15,
    PART_INFO = 16,
};

// Divide o objeto (f > 0) em ate 16 pecas. sceneLabels (pode ser nulo) sao os rotulos da cena:
// se houver 2 ou mais pecas rotuladas, elas sao usadas direto. Senao a divisao e geometrica:
// corpo de revolucao + apendices (alca, bico) e mudancas bruscas de raio, ou estreitamentos.
// out: rotulo por voxel (0 = fora, 1..K, 1 = a maior). Retorna [K, PART_INFO floats por peca].
std::vector<float> segmentParts(const float* f, const uint8_t* sceneLabels, int R, std::vector<uint8_t>& out);

// v10: escolhas da visao explodida.
struct SegOptions {
    int target = 0;          // quantas pecas (0 = automatico, 1 = peca unica)
    int mode = 0;            // 0 automatico, 1 por forma, 2 por cor
    float minFrac = 0.008f;  // menor peca (fracao do volume); menores sao juntadas na vizinha
    const float* vpos = nullptr;  // vertices da malha (cena) e suas cores, para o corte por cor
    const float* vcol = nullptr;
    int nv = 0;
};
std::vector<float> segmentParts(const float* f, const uint8_t* sceneLabels, int R, std::vector<uint8_t>& out,
                                const SegOptions& opt);

// Campo da peca L pronto para o surfaceNets (R^3 valores, > 0 dentro). Onde a peca encostava
// em outra, a superficie e fechada por uma "tampa" suave, entao cada peca fica solida.
void partField(const float* f, const uint8_t* parts, int R, int L, std::vector<float>& out);

// Voxeliza uma malha fechada (coordenadas em [-1, 1]): distancia com sinal em voxels, + dentro.
void voxelizeMesh(const float* pos, int V, const int32_t* idx, int T, int R, std::vector<float>& out);

}  // namespace p3d
