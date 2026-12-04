#pragma once
#include <cstdint>
#include <vector>

namespace p3d {

struct Mesh {
    std::vector<float> positions;   // xyz em [-1, 1]
    std::vector<float> normals;     // xyz normalizados, apontando para fora
    std::vector<int32_t> indices;   // triangulos
};

// Extrai a superficie {f = iso} de um campo escalar R x R x R.
// Indexacao: f[(i * R + j) * R + k], com o eixo x = i, y = j, z = k.
// "Dentro" do objeto = f > iso.
// v8: antes de extrair, desfaz as faces "xadrez" da grade (dois cantos dentro e dois fora, em
// diagonal), que geravam arestas nao-manifold. fixedCorners (opcional) recebe quantos cantos
// foram ajustados (sempre de fora para dentro, um nada acima de iso).
Mesh surfaceNets(const float* field, int R, float iso, int* fixedCorners = nullptr);

// Igual, numa grade mais grossa (1 ponto a cada "step", media dos vizinhos): malha mais leve e
// ainda fechada e manifold (substitui a simplificacao por agrupamento de vertices).
Mesh surfaceNetsLod(const float* field, int R, float iso, int step, int* fixedCorners = nullptr);

// Ajusta o campo (no lugar) para nao ter faces xadrez. Retorna quantos cantos mudaram.
int fixCheckerboards(float* field, int R, float iso);

}  // namespace p3d
