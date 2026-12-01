#pragma once
#include "surfacenets.h"

namespace p3d {

struct CleanOptions {
    bool keepLargest = true;   // remove pedacos soltos (mantem o maior componente)
    int smoothIters = 0;       // iteracoes de suavizacao Taubin (preserva o volume)
    int clusterRes = 0;        // >0: simplifica agrupando vertices numa grade NxNxN
};

// Limpa a malha e recalcula as normais pela geometria.
Mesh cleanMesh(const Mesh& in, const CleanOptions& opt);

}  // namespace p3d
