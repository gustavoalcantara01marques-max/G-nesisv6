#pragma once
#include <cstdint>
#include <vector>

// Utilitarios internos do volume.cpp, compartilhados com segment.cpp.
namespace p3d {
namespace detail {
// Distancia ao quadrado (voxels) ate o conjunto "feature" (1 = pertence).
void sqEdt(const std::vector<uint8_t>& feature, int R, std::vector<float>& out);
// Componentes conexas (vizinhanca 6). Retorna rotulo por voxel (-1 = fora) e os tamanhos.
std::vector<int> components(const std::vector<uint8_t>& mask, int R, std::vector<int>& sizes);
// Centro do maior circulo inscrito na "pegada" vista ao longo do eixo a (u, v = outros eixos).
bool footprintCenter(const std::vector<uint8_t>& occ, int R, int a, int& cu, int& cv, float& inscribed);
// Voxels a ate "steps" passos (vizinhanca 6) da mascara.
std::vector<uint8_t> dilate(const std::vector<uint8_t>& m, int R, int steps);
// Distancia com sinal (voxels, + dentro) do conjunto f + offset > 0.
void sdfFromField(const float* f, int R, float offset, std::vector<float>& sdf);
}  // namespace detail
}  // namespace p3d
