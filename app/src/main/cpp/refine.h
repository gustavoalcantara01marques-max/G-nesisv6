#pragma once
#include <cstdint>
#include <string>
#include <vector>

// Etapas do "Refinar" (v7): relatorio de geometria, engrossar paredes finas, detalhes mecanicos
// e o atlas de textura. Mesma grade do volume.h: f[(i * R + j) * R + k], x = i, y = j (cima), z = k.
namespace p3d {

// Continuam a numeracao das operacoes do volume.h
enum RefineOp : int {
    OP_THICKEN = 12,  // p0 = espessura minima (cena): engrossa so as paredes mais finas que isso
    OP_DETAIL = 13,   // p0 tipo, p1 regiao, p2 quantidade, p3 tamanho (cena), p4 semente,
                      // p5..7 centro da peca alvo (NaN = objeto todo)
    OP_SCALE_REGION = 14,  // v9: p0..2 centro, p3..5 meia-medida da caixa, p6..8 fator por eixo
};

enum DetailType : int {
    DT_SCREWS = 0,   // parafusos (cabeca abaulada com fenda)
    DT_PANELS = 1,   // paineis (moldura rebaixada + rebites nos cantos)
    DT_GROOVES = 2,  // ranhuras paralelas
    DT_PISTONS = 3,  // pistoes hidraulicos (cilindro + haste + suportes)
    DT_CABLES = 4,   // cabos sobre a superficie com conectores
    DT_RELIEF = 5,   // relevo (grade de calombos)
    DT_SOCKETS = 6,  // encaixes (cavidades retangulares)
};

// Regioes: 0 tudo, 1 topo (+y), 2 base (-y), 3 frente (-z), 4 tras (+z), 5 direita (-x), 6 esquerda (+x)
enum Region : int { RG_ALL = 0, RG_TOP, RG_BOTTOM, RG_FRONT, RG_BACK, RG_RIGHT, RG_LEFT };

std::string opThicken(float* f, int R, float minThickScene);
std::string opDetail(float* f, const uint8_t* labels, int R, const float* p, int np);

// Relatorio de geometria do volume
enum GeoReport : int {
    GR_INSIDE = 0,        // fracao do volume ocupada
    GR_PIECES = 1,        // pecas soltas
    GR_LARGEST = 2,       // fracao da maior peca
    GR_SMALL_PIECES = 3,  // pecas com menos de 1% do volume
    GR_THIN = 4,          // fracao do volume em paredes mais finas que o minimo
    GR_CRACKS = 5,        // rachaduras/furinhos (o que um fechamento de 1,5 voxel preencheria), fracao do volume
    GR_VOIDS = 6,         // bolhas internas
    GR_OVERLAP_PAIRS = 7, // pares de pecas da cena com caixas muito sobrepostas
    GR_MAX_OVERLAP = 8,   // maior sobreposicao (0..1)
    GR_SIZE = 9,          // tamanho da caixa xyz (cena), 3 valores
    GR_MIN_THICK = 12,    // espessura minima usada (cena)
    GR_COUNT = 13,
};
std::vector<float> geometryReport(const float* f, const uint8_t* labels, int R, float minThickScene);

// Atlas de textura: um par de triangulos por celula quadrada (cada texel usado pertence a um
// triangulo, entao nao ha bordas escuras). uv: 2 floats por canto (T * 6), em [0, 1], linha 0 = v 0.
// points: posicao 3D de cada texel usado; pixels: indice (y * size + x) de cada um.
struct Atlas {
    int size = 0;
    int cell = 0;
    std::vector<float> uv;
    std::vector<float> points;
    std::vector<int32_t> pixels;
};
bool textureAtlas(const float* pos, int V, const int32_t* idx, int T, int size, Atlas& out);

}  // namespace p3d
