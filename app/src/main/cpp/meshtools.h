#pragma once
#include <cstdint>
#include <vector>

// v10: ferramentas de malha para os modelos da nuvem.
namespace p3d {

// Une vertices na mesma posicao (costuras de UV): weld[v] = id unido; devolve quantos ids.
int weldIds(const float* pos, int V, std::vector<int>& weld);

// Suavizacao que preserva quinas (filtro bilateral das normais das faces, depois os vertices
// seguem as normais). Move so as posicoes: UV e textura continuam validos. Costuras de UV ficam
// fechadas (vertices duplicados andam juntos). sigmaN ~0.3 (menor = quinas mais preservadas).
// normals (V*3) recebe as normais novas.
void smoothBilateral(float* pos, int V, const int32_t* idx, int T, int normalIters, int vertexIters, float sigmaN,
                     float* normals);

// Cor de cada ponto q (nq pontos) = cor no ponto mais proximo da superficie da malha: pela textura
// (uv + tex ARGB, linha 0 = v 0) se houver, senao interpolando as cores dos vertices.
void sampleSurface(const float* pos, int V, const int32_t* idx, int T, const float* uv, const int32_t* tex, int texSize,
                   const float* col, const float* q, int nq, float* out);

// Distancia ao quadrado do ponto p ao triangulo abc.
double pointTriangleDist2(const double* p, const float* a, const float* b, const float* c);

}  // namespace p3d
