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
    /** v10: target = peças (0 automático, 1 única), mode 0 automático / 1 forma / 2 cor, minFrac = menor peça. */
    @JvmStatic external fun segmentParts(field: FloatArray, sceneLabels: ByteArray?, res: Int, out: ByteArray, target: Int, mode: Int,
                                         minFrac: Float, vpos: FloatArray?, vcol: FloatArray?): FloatArray?
    /** v10: suavização que preserva quinas; devolve [posições, normais] (mesmos vértices e índices). */
    @JvmStatic external fun smoothMesh(positions: FloatArray, indices: IntArray, normalIters: Int, vertexIters: Int, sigma: Float): Array<Any>?
    /** v10: cor (r, g, b) de cada ponto = a da superfície mais próxima (textura ou cor dos vértices). */
    @JvmStatic external fun sampleSurface(positions: FloatArray, indices: IntArray, uvs: FloatArray?, texture: IntArray?, texSize: Int,
                                          colors: FloatArray?, points: FloatArray): FloatArray?

    /** Campo de uma peça, com tampa onde ela encostava em outra (pronto para surfaceNets). */
    @JvmStatic external fun partField(field: FloatArray, parts: ByteArray, res: Int, label: Int, out: FloatArray)

    /** Voxeliza uma malha fechada em [-1, 1]: distância com sinal em voxels (> 0 dentro). */
    @JvmStatic external fun voxelize(positions: FloatArray, indices: IntArray, res: Int): FloatArray?

    /** Relatório de geometria (veja refine.h, GR_*). */
    @JvmStatic external fun geometryReport(field: FloatArray, labels: ByteArray?, res: Int, minThick: Float): FloatArray?

    /** Atlas de textura: [uv por canto, pontos 3D dos texels, índice de cada texel, (tamanho, célula)] ou null. */
    @JvmStatic external fun textureAtlas(positions: FloatArray, indices: IntArray, size: Int): Array<Any>?
}
