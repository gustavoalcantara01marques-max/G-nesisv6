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
Mesh surfaceNets(const float* field, int R, float iso);

}  // namespace p3d
