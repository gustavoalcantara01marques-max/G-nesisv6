#pragma once
#include <cstdint>
#include <vector>

namespace p3d {

// Desenha a malha (projecao ortografica, luz simples) em varias vistas lado a lado.
// views: pares (giro em graus em torno de y, inclinacao em graus). Retorna pixels ARGB.
std::vector<uint32_t> renderViews(const float* pos, const float* nor, const float* col, int V, const int32_t* idx,
                                  int T, int tile, const float* views, int nViews, int cols);

// Compara a silhueta da malha vista pela camera da foto com a mascara da foto (IoU 0..1).
// mask: w x h, 1 = objeto. A camera do SF3D olha para +z, com a direita da imagem em -x.
float silhouetteIoU(const float* pos, int V, const int32_t* idx, int T, const uint8_t* mask, int w, int h);

// [vertices, triangulos, arestas de borda, arestas nao-manifold, pecas, caracteristica de Euler,
//  genero estimado, area, volume, triangulos degenerados]
std::vector<float> meshStats(const float* pos, int V, const int32_t* idx, int T);

}  // namespace p3d
