package com.prompt3d.app

/** Ponte para o núcleo em C++ (app/src/main/cpp). */
object NativeMesh {
    init {
        System.loadLibrary("prompt3d")
    }

    /** Superfície {f = iso} de um campo R x R x R (dentro = valor > iso): [posições, normais, índices]. */
    @JvmStatic external fun surfaceNets(field: FloatArray, res: Int, iso: Float): Array<Any>?

    /** v8: a mesma superfície numa grade "step" vezes mais grossa (malha leve, fechada e manifold). */
    @JvmStatic external fun surfaceNetsLod(field: FloatArray, res: Int, iso: Float, step: Int): Array<Any>?

    /** Remove pedaços soltos, suaviza (Taubin) e/ou simplifica. Mesmo formato de retorno. */
    @JvmStatic external fun cleanMesh(
        positions: FloatArray, normals: FloatArray, indices: IntArray,
        keepLargest: Boolean, smoothIters: Int, clusterRes: Int,
    ): Array<Any>?

    /** Subtrai iso e normaliza para "voxels de distância" (no lugar). */
    @JvmStatic external fun normalizeField(field: FloatArray, res: Int, iso: Float)

    /** Aplica uma operação de volume (códigos em VolumeOpCall). Retorna o que foi feito. */
    @JvmStatic external fun volumeOp(field: FloatArray, labels: ByteArray?, res: Int, op: Int, params: FloatArray): String

    /** Copia src (Rs^3) para dst (R^3) com a transformação cena->local (3x4). op: 0 união, 1 subtração, 2 interseção, 3 substituir. */
    @JvmStatic external fun compose(
        dst: FloatArray, labels: ByteArray?, res: Int, src: FloatArray, srcRes: Int,
        matrix: FloatArray, valueScale: Float, op: Int, label: Int,
    )

    /** Estatísticas do volume (veja volume.h). */
    @JvmStatic external fun volumeStats(field: FloatArray, res: Int): FloatArray

    /** Estatísticas da malha (veja render.h). */
    @JvmStatic external fun meshStats(positions: FloatArray, indices: IntArray): FloatArray

    /** Desenha vistas da malha lado a lado (ARGB). views = pares (giro, inclinação) em graus. */
    @JvmStatic external fun renderViews(
        positions: FloatArray, normals: FloatArray, colors: FloatArray, indices: IntArray,
        tile: Int, views: FloatArray, cols: Int,
    ): IntArray?

    /** IoU entre a silhueta da malha (vista da câmera da foto) e a máscara da foto. */
    @JvmStatic external fun silhouetteIoU(positions: FloatArray, indices: IntArray, mask: ByteArray, w: Int, h: Int): Float

    /**
     * Divide o objeto (campo > 0) em peças (veja segment.h). out recebe o rótulo de cada voxel
     * (0 = fora, 1 = a maior). Retorna [K, 16 valores por peça] ou null.
     */
    @JvmStatic external fun segmentParts(field: FloatArray, sceneLabels: ByteArray?, res: Int, out: ByteArray): FloatArray?

    /** Campo de uma peça, com tampa onde ela encostava em outra (pronto para surfaceNets). */
    @JvmStatic external fun partField(field: FloatArray, parts: ByteArray, res: Int, label: Int, out: FloatArray)

    /** Voxeliza uma malha fechada em [-1, 1]: distância com sinal em voxels (> 0 dentro). */
    @JvmStatic external fun voxelize(positions: FloatArray, indices: IntArray, res: Int): FloatArray?

    /** Relatório de geometria (veja refine.h, GR_*). */
    @JvmStatic external fun geometryReport(field: FloatArray, labels: ByteArray?, res: Int, minThick: Float): FloatArray?

    /** Atlas de textura: [uv por canto, pontos 3D dos texels, índice de cada texel, (tamanho, célula)] ou null. */
    @JvmStatic external fun textureAtlas(positions: FloatArray, indices: IntArray, size: Int): Array<Any>?

    // ── v9: ferramentas de malha (tools.cpp). Malhas: [posições, normais, cores, índices(, texto)] ──

    /** Junta vértices na mesma posição (malha com textura -> malha fechada para inspecionar). */
    @JvmStatic external fun weldMesh(positions: FloatArray, colors: FloatArray?, indices: IntArray): Array<Any>?

    /** Inspeção completa (veja Inspector.kt para os índices). */
    @JvmStatic external fun inspectMesh(positions: FloatArray, indices: IntArray, maxPairs: Long): FloatArray?

    /** Reparo: vértices duplicados, faces ruins, orientação, partes do avesso, buracos pequenos. */
    @JvmStatic external fun repairMesh(positions: FloatArray, colors: FloatArray?, indices: IntArray, maxHole: Int, removeSmall: Boolean): Array<Any>?

    /** Simplificação por erro quadrático (mantém a malha fechada e sem arestas não-manifold). */
    @JvmStatic external fun decimateMesh(positions: FloatArray, colors: FloatArray?, indices: IntArray, targetTris: Int): Array<Any>?

    /** Áreas suspensas: [por vértice (1 = suspenso), [área, área projetada]]. */
    @JvmStatic external fun overhangs(positions: FloatArray, indices: IntArray, maxDeg: Float): Array<Any>?

    /** Espessura por vértice: [por vértice (-1 = sem medida), [mín, média, fração fina]]. */
    @JvmStatic external fun thickness(positions: FloatArray, normals: FloatArray?, indices: IntArray, minThick: Float): Array<Any>?

    /** Cor da foto de referência nos pontos: n x (r, g, b, peso). */
    @JvmStatic external fun projectImage(positions: FloatArray, indices: IntArray, argb: IntArray, mask: ByteArray, w: Int, h: Int,
                                         points: FloatArray): FloatArray?

    /** Campo de uma das peças ao dividir o modelo para a mesa da impressora (com pinos de encaixe). */
    @JvmStatic external fun pieceField(field: FloatArray, res: Int, lo: FloatArray, hi: FloatArray, nx: Int, ny: Int, nz: Int,
                                       ix: Int, iy: Int, iz: Int, pinR: Float, tol: Float): FloatArray?
}
