#pragma once
#include <cstdint>
#include <string>
#include <vector>

// Operacoes num campo volumetrico R x R x R (f > 0 = dentro do objeto).
// Indexacao igual a surfaceNets: f[(i * R + j) * R + k], eixo x = i, y = j (para cima), z = k.
// Coordenadas da cena: x = -1 + 2 * i / (R - 1) (o mesmo para y e z).
// Depois de normalizeField, os valores ficam em "voxels de distancia" perto da superficie,
// o que permite misturar o campo da rede neural com formas geometricas e distancias.
namespace p3d {

// Codigos das operacoes (iguais aos do Kotlin, Scene.kt)
enum VolumeOp : int {
    OP_KEEP_LARGEST = 1,   // mantem so a maior peca
    OP_REMOVE_SMALL = 2,   // p0 = fracao minima do volume
    OP_FILL_VOIDS = 3,     // preenche bolhas internas fechadas
    OP_CLOSE = 4,          // p0 = raio (cena): fecha furinhos e rachaduras
    OP_OPEN = 5,           // p0 = raio (cena): remove pontas finas e ruido
    OP_SMOOTH = 6,         // p0 = iteracoes
    OP_REVOLVE = 7,        // p0 = eixo (0,1,2), p1 = manter detalhes (alca) 0/1
    OP_MIRROR = 8,         // p0 = eixo, p1 = posicao do plano (cena) ou NaN = automatico, p2 = 0 media / 1 uniao
    OP_HOLLOW = 9,         // p0 = espessura (cena), p1 = lado aberto: -1 nenhum, 0 +x, 1 -x, 2 +y, 3 -y, 4 +z, 5 -z
    OP_PRIMITIVE = 10,     // p0 forma, p1 operacao (0 uniao, 1 subtrair, 2 intersecao), p2..4 centro,
                           // p5..7 tamanho, p8..10 rotacao (graus, X Y Z), p11 rotulo
    OP_SCALE = 11,         // p0 = eixo, p1 = fator
};

enum Shape : int { SH_SPHERE = 0, SH_BOX = 1, SH_CYLINDER = 2, SH_CAPSULE = 3, SH_TORUS = 4, SH_CONE = 5, SH_ELLIPSOID = 6 };

// f -= iso e divide pela inclinacao media na superficie: valores ~ distancia em voxels.
void normalizeField(float* f, int R, float iso);

// Distancia com sinal (em voxels) da ocupacao f > 0: positiva dentro.
void signedDistance(const float* f, int R, std::vector<float>& sdf);

// Aplica uma operacao. labels (pode ser nulo) guarda a "dona" de cada voxel (peca/forma).
// Retorna um texto curto descrevendo o que foi feito.
std::string applyOp(float* f, uint8_t* labels, int R, int op, const float* p, int np);

// Copia um campo de outra grade (Rs^3) para a cena, passando por uma transformacao afim
// cena -> local (m: 3x4, linha a linha). valueScale converte as unidades de voxel.
// op: 0 uniao, 1 subtrair, 2 intersecao, 3 substituir.
void composeTransformed(float* dst, uint8_t* labels, int R, const float* src, int Rs, const float* m,
                        float valueScale, int op, int label);

// Estatisticas: [fracao de volume, bbox min xyz, bbox max xyz, centro xyz, pecas, fracao da maior,
//                bolhas internas, simetria espelhada x, y, z (IoU), simetria de rotacao em y (IoU)]
std::vector<float> volumeStats(const float* f, int R);

}  // namespace p3d
