#pragma once
// v9: ferramentas de malha (inspecao, reparo, otimizacao, impressao 3D, textura projetada).
#include <cstdint>
#include <string>
#include <vector>

namespace p3d {

// Malha com cor por vertice (cores podem estar vazias).
struct CMesh {
    std::vector<float> pos, nor, col;
    std::vector<int32_t> idx;
    int V() const { return static_cast<int>(pos.size() / 3); }
    int T() const { return static_cast<int>(idx.size() / 3); }
};

// Junta vertices na mesma posicao (malhas com textura chegam como "sopa" de triangulos).
CMesh weld(const float* pos, const float* col, int V, const int32_t* idx, int T, float eps);

// Normais por vertice (media das faces, ponderada pela area).
void computeNormals(CMesh& m);

// Inspecao completa. Indices do resultado: veja INS_* abaixo.
enum {
    INS_TRIS, INS_VERTS, INS_BORDER_EDGES, INS_NONMANIFOLD_EDGES, INS_HOLES, INS_DEGENERATE, INS_DUP_VERTS,
    INS_DUP_FACES, INS_COMPONENTS, INS_FLIPPED_EDGES, INS_INVERTED_COMPONENTS, INS_INTERSECTIONS, INS_INTERSECT_CAPPED,
    INS_AREA, INS_VOLUME, INS_SIZE_X, INS_SIZE_Y, INS_SIZE_Z, INS_SMALL_COMPONENTS, INS_COUNT
};
std::vector<float> inspect(const float* pos, int V, const int32_t* idx, int T, long long maxPairs);

// Reparo (STL repair): junta vertices duplicados, tira faces degeneradas/duplicadas, orienta as
// faces de forma coerente, vira componentes do avesso e fecha buracos pequenos (ate maxHole arestas).
// Retorna um texto com o que foi feito.
std::string repair(CMesh& m, int maxHole, bool removeSmall);

// Simplificacao por erro quadratico (Garland-Heckbert), preservando bordas e sem criar arestas
// nao-manifold nem dobras. Para quando chegar a targetTris.
std::string decimate(CMesh& m, int targetTris);

// Impressao 3D: por vertice, 1 = faz parte de area suspensa (angulo com a vertical abaixo de maxDeg,
// longe da mesa). Retorna [area suspensa, area apoiada que precisa de suporte (projecao no XZ)].
std::vector<float> overhangs(const CMesh& m, float maxDeg, std::vector<float>& perVertex);

// Espessura (unidades da cena) em cada vertice: raio para dentro ate a parede oposta.
// Retorna [min, media, fracao abaixo de minThick].
std::vector<float> thickness(const CMesh& m, float minThick, std::vector<float>& perVertex);

// Textura projetada: cor da imagem de referencia (vista de frente) nos pontos pedidos.
// out = n * 4 (r, g, b em 0..1 e peso 0..1; peso 0 = ponto escondido ou de lado).
void projectImage(const float* pos, int V, const int32_t* idx, int T, const uint32_t* argb, const uint8_t* mask, int w,
                  int h, const float* pts, int n, std::vector<float>& out);

// Divide o volume para caber na mesa: campo da peca (ix,iy,iz) de uma grade nx*ny*nz de cortes,
// com pinos de encaixe nas faces de corte (raio pinR, folga tol, em unidades da cena; 0 = sem pinos).
void pieceField(const float* f, int R, const float* lo, const float* hi, int nx, int ny, int nz, int ix, int iy, int iz,
                float pinR, float tol, std::vector<float>& out);

// v9: escala o material dentro de uma caixa (centro, meia-medida) em torno do centro dela.
// Edicao por conversa: "rodas maiores", "cabeca menor". Retorna o texto para o registro.
std::string opScaleRegion(float* f, uint8_t* labels, int R, const float* p, int np);

}  // namespace p3d
