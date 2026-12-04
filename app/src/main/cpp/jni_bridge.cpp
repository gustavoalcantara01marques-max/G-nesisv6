#include <jni.h>

#include <string>
#include <vector>

#include "meshclean.h"
#include "meshtools.h"
#include "refine.h"
#include "render.h"
#include "segment.h"
#include "surfacenets.h"
#include "volume.h"

namespace {
jobjectArray toJava(JNIEnv* env, const p3d::Mesh& m) {
    jfloatArray pos = env->NewFloatArray(static_cast<jsize>(m.positions.size()));
    jfloatArray nor = env->NewFloatArray(static_cast<jsize>(m.normals.size()));
    jintArray idx = env->NewIntArray(static_cast<jsize>(m.indices.size()));
    if (!pos || !nor || !idx) return nullptr;
    env->SetFloatArrayRegion(pos, 0, static_cast<jsize>(m.positions.size()), m.positions.data());
    env->SetFloatArrayRegion(nor, 0, static_cast<jsize>(m.normals.size()), m.normals.data());
    env->SetIntArrayRegion(idx, 0, static_cast<jsize>(m.indices.size()), m.indices.data());
    jobjectArray out = env->NewObjectArray(3, env->FindClass("java/lang/Object"), nullptr);
    env->SetObjectArrayElement(out, 0, pos);
    env->SetObjectArrayElement(out, 1, nor);
    env->SetObjectArrayElement(out, 2, idx);
    return out;
}

std::vector<float> floats(JNIEnv* env, jfloatArray a) {
    std::vector<float> v(a ? env->GetArrayLength(a) : 0);
    if (!v.empty()) env->GetFloatArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
    return v;
}

std::vector<int32_t> ints(JNIEnv* env, jintArray a) {
    std::vector<int32_t> v(a ? env->GetArrayLength(a) : 0);
    if (!v.empty()) env->GetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
    return v;
}

jfloatArray toJava(JNIEnv* env, const std::vector<float>& v) {
    jfloatArray a = env->NewFloatArray(static_cast<jsize>(v.size()));
    if (a) env->SetFloatArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
    return a;
}

bool cube(JNIEnv* env, jfloatArray f, int R) {
    return f && R >= 2 && static_cast<long long>(env->GetArrayLength(f)) >= static_cast<long long>(R) * R * R;
}
}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_cleanMesh(JNIEnv* env, jclass, jfloatArray pos, jfloatArray nor, jintArray idx,
                                           jboolean keepLargest, jint smoothIters, jint clusterRes) {
    p3d::Mesh in;
    in.positions = floats(env, pos);
    in.normals = floats(env, nor);
    in.indices = ints(env, idx);
    p3d::CleanOptions opt;
    opt.keepLargest = keepLargest;
    opt.smoothIters = smoothIters;
    opt.clusterRes = clusterRes;
    return toJava(env, p3d::cleanMesh(in, opt));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_surfaceNets(JNIEnv* env, jclass, jfloatArray field, jint R, jfloat iso) {
    if (!cube(env, field, R)) return nullptr;
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    p3d::Mesh m = p3d::surfaceNets(f, R, iso);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    return toJava(env, m);
}

// v8: malha numa grade mais grossa (simplificar sem perder a malha fechada e manifold)
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_surfaceNetsLod(JNIEnv* env, jclass, jfloatArray field, jint R, jfloat iso, jint step) {
    if (!cube(env, field, R)) return nullptr;
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    p3d::Mesh m = p3d::surfaceNetsLod(f, R, iso, step);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    return toJava(env, m);
}

extern "C" JNIEXPORT void JNICALL
Java_com_prompt3d_app_NativeMesh_normalizeField(JNIEnv* env, jclass, jfloatArray field, jint R, jfloat iso) {
    if (!cube(env, field, R)) return;
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    p3d::normalizeField(f, R, iso);
    env->ReleaseFloatArrayElements(field, f, 0);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_prompt3d_app_NativeMesh_volumeOp(JNIEnv* env, jclass, jfloatArray field, jbyteArray labels, jint R, jint op,
                                          jfloatArray params) {
    if (!cube(env, field, R)) return env->NewStringUTF("campo inválido");
    std::vector<float> p = floats(env, params);
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    jbyte* lab = labels ? env->GetByteArrayElements(labels, nullptr) : nullptr;
    std::string msg = p3d::applyOp(f, reinterpret_cast<uint8_t*>(lab), R, op, p.data(), static_cast<int>(p.size()));
    if (lab) env->ReleaseByteArrayElements(labels, lab, 0);
    env->ReleaseFloatArrayElements(field, f, 0);
    return env->NewStringUTF(msg.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_prompt3d_app_NativeMesh_compose(JNIEnv* env, jclass, jfloatArray dst, jbyteArray labels, jint R,
                                         jfloatArray src, jint Rs, jfloatArray matrix, jfloat valueScale, jint op,
                                         jint label) {
    if (!cube(env, dst, R) || !cube(env, src, Rs)) return;
    std::vector<float> m = floats(env, matrix);
    if (m.size() < 12) return;
    jfloat* d = env->GetFloatArrayElements(dst, nullptr);
    jfloat* s = env->GetFloatArrayElements(src, nullptr);
    jbyte* lab = labels ? env->GetByteArrayElements(labels, nullptr) : nullptr;
    p3d::composeTransformed(d, reinterpret_cast<uint8_t*>(lab), R, s, Rs, m.data(), valueScale, op, label);
    if (lab) env->ReleaseByteArrayElements(labels, lab, 0);
    env->ReleaseFloatArrayElements(src, s, JNI_ABORT);
    env->ReleaseFloatArrayElements(dst, d, 0);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_volumeStats(JNIEnv* env, jclass, jfloatArray field, jint R) {
    if (!cube(env, field, R)) return nullptr;
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    std::vector<float> s = p3d::volumeStats(f, R);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    return toJava(env, s);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_meshStats(JNIEnv* env, jclass, jfloatArray pos, jintArray idx) {
    std::vector<float> p = floats(env, pos);
    std::vector<int32_t> i = ints(env, idx);
    return toJava(env, p3d::meshStats(p.data(), static_cast<int>(p.size() / 3), i.data(), static_cast<int>(i.size() / 3)));
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_prompt3d_app_NativeMesh_renderViews(JNIEnv* env, jclass, jfloatArray pos, jfloatArray nor, jfloatArray col,
                                             jintArray idx, jint tile, jfloatArray views, jint cols) {
    std::vector<float> p = floats(env, pos), n = floats(env, nor), c = floats(env, col), v = floats(env, views);
    std::vector<int32_t> i = ints(env, idx);
    const int V = static_cast<int>(p.size() / 3);
    if (n.size() != p.size() || c.size() != p.size()) return nullptr;
    std::vector<uint32_t> img = p3d::renderViews(p.data(), n.data(), c.data(), V, i.data(), static_cast<int>(i.size() / 3),
                                                 tile, v.data(), static_cast<int>(v.size() / 2), cols);
    jintArray out = env->NewIntArray(static_cast<jsize>(img.size()));
    if (out) env->SetIntArrayRegion(out, 0, static_cast<jsize>(img.size()), reinterpret_cast<const jint*>(img.data()));
    return out;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_prompt3d_app_NativeMesh_silhouetteIoU(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jbyteArray mask,
                                               jint w, jint h) {
    std::vector<float> p = floats(env, pos);
    std::vector<int32_t> i = ints(env, idx);
    if (!mask || env->GetArrayLength(mask) < w * h) return 0.f;
    std::vector<uint8_t> m(static_cast<size_t>(w) * h);
    env->GetByteArrayRegion(mask, 0, w * h, reinterpret_cast<jbyte*>(m.data()));
    return p3d::silhouetteIoU(p.data(), static_cast<int>(p.size() / 3), i.data(), static_cast<int>(i.size() / 3), m.data(),
                              w, h);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_segmentParts(JNIEnv* env, jclass, jfloatArray field, jbyteArray sceneLabels, jint R,
                                              jbyteArray out, jint target, jint mode, jfloat minFrac, jfloatArray vpos,
                                              jfloatArray vcol) {
    if (!cube(env, field, R) || !out) return nullptr;
    const size_t N = static_cast<size_t>(R) * R * R;
    if (static_cast<size_t>(env->GetArrayLength(out)) < N) return nullptr;
    std::vector<uint8_t> sl;
    if (sceneLabels && static_cast<size_t>(env->GetArrayLength(sceneLabels)) >= N) {
        sl.resize(N);
        env->GetByteArrayRegion(sceneLabels, 0, static_cast<jsize>(N), reinterpret_cast<jbyte*>(sl.data()));
    }
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    std::vector<uint8_t> parts;
    std::vector<float> vp = floats(env, vpos), vc = floats(env, vcol);
    p3d::SegOptions opt;
    opt.target = target;
    opt.mode = mode;
    opt.minFrac = minFrac;
    if (!vp.empty() && vc.size() >= vp.size()) {
        opt.vpos = vp.data();
        opt.vcol = vc.data();
        opt.nv = static_cast<int>(vp.size() / 3);
    }
    std::vector<float> info = p3d::segmentParts(f, sl.empty() ? nullptr : sl.data(), R, parts, opt);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    env->SetByteArrayRegion(out, 0, static_cast<jsize>(N), reinterpret_cast<const jbyte*>(parts.data()));
    return toJava(env, info);
}

extern "C" JNIEXPORT void JNICALL
Java_com_prompt3d_app_NativeMesh_partField(JNIEnv* env, jclass, jfloatArray field, jbyteArray parts, jint R, jint label,
                                           jfloatArray out) {
    if (!cube(env, field, R) || !cube(env, out, R) || !parts) return;
    const size_t N = static_cast<size_t>(R) * R * R;
    if (static_cast<size_t>(env->GetArrayLength(parts)) < N) return;
    std::vector<uint8_t> lab(N);
    env->GetByteArrayRegion(parts, 0, static_cast<jsize>(N), reinterpret_cast<jbyte*>(lab.data()));
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    std::vector<float> pf;
    p3d::partField(f, lab.data(), R, label, pf);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    env->SetFloatArrayRegion(out, 0, static_cast<jsize>(N), pf.data());
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_voxelize(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jint R) {
    if (R < 8 || R > 256) return nullptr;
    std::vector<float> p = floats(env, pos);
    std::vector<int32_t> i = ints(env, idx);
    if (p.empty() || i.empty()) return nullptr;
    std::vector<float> f;
    p3d::voxelizeMesh(p.data(), static_cast<int>(p.size() / 3), i.data(), static_cast<int>(i.size() / 3), R, f);
    return toJava(env, f);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_geometryReport(JNIEnv* env, jclass, jfloatArray field, jbyteArray labels, jint R,
                                                jfloat minThick) {
    if (!cube(env, field, R)) return nullptr;
    const size_t N = static_cast<size_t>(R) * R * R;
    std::vector<uint8_t> lab;
    if (labels && static_cast<size_t>(env->GetArrayLength(labels)) >= N) {
        lab.resize(N);
        env->GetByteArrayRegion(labels, 0, static_cast<jsize>(N), reinterpret_cast<jbyte*>(lab.data()));
    }
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    std::vector<float> r = p3d::geometryReport(f, lab.empty() ? nullptr : lab.data(), R, minThick);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    return toJava(env, r);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_textureAtlas(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jint size) {
    std::vector<float> p = floats(env, pos);
    std::vector<int32_t> i = ints(env, idx);
    p3d::Atlas a;
    if (!p3d::textureAtlas(p.data(), static_cast<int>(p.size() / 3), i.data(), static_cast<int>(i.size() / 3), size, a))
        return nullptr;
    jfloatArray uv = toJava(env, a.uv);
    jfloatArray pts = toJava(env, a.points);
    jintArray px = env->NewIntArray(static_cast<jsize>(a.pixels.size()));
    jintArray info = env->NewIntArray(2);
    if (!uv || !pts || !px || !info) return nullptr;
    env->SetIntArrayRegion(px, 0, static_cast<jsize>(a.pixels.size()), a.pixels.data());
    const jint inf[2] = {a.size, a.cell};
    env->SetIntArrayRegion(info, 0, 2, inf);
    jobjectArray out = env->NewObjectArray(4, env->FindClass("java/lang/Object"), nullptr);
    env->SetObjectArrayElement(out, 0, uv);
    env->SetObjectArrayElement(out, 1, pts);
    env->SetObjectArrayElement(out, 2, px);
    env->SetObjectArrayElement(out, 3, info);
    return out;
}

// v10: suavizacao que preserva quinas. Devolve [posicoes, normais].
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_smoothMesh(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jint normalIters,
                                            jint vertexIters, jfloat sigma) {
    std::vector<float> p = floats(env, pos);
    std::vector<int32_t> i = ints(env, idx);
    if (p.empty() || i.size() < 3) return nullptr;
    const int V = static_cast<int>(p.size() / 3);
    for (int32_t v : i)
        if (v < 0 || v >= V) return nullptr;
    std::vector<float> n(p.size());
    p3d::smoothBilateral(p.data(), V, i.data(), static_cast<int>(i.size() / 3), normalIters, vertexIters, sigma, n.data());
    jfloatArray a = toJava(env, p), b = toJava(env, n);
    if (!a || !b) return nullptr;
    jobjectArray out = env->NewObjectArray(2, env->FindClass("java/lang/Object"), nullptr);
    env->SetObjectArrayElement(out, 0, a);
    env->SetObjectArrayElement(out, 1, b);
    return out;
}

// v10: cor no ponto mais proximo da superficie (textura ou cor dos vertices).
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_sampleSurface(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jfloatArray uv,
                                               jintArray tex, jint texSize, jfloatArray col, jfloatArray q) {
    std::vector<float> p = floats(env, pos), u = floats(env, uv), c = floats(env, col), pts = floats(env, q);
    std::vector<int32_t> i = ints(env, idx);
    const int V = static_cast<int>(p.size() / 3);
    for (int32_t v : i)
        if (v < 0 || v >= V) return nullptr;
    const bool hasTex = tex && texSize > 0 && static_cast<long long>(env->GetArrayLength(tex)) >= static_cast<long long>(texSize) * texSize &&
                        u.size() >= static_cast<size_t>(2 * V);
    jint* t = hasTex ? env->GetIntArrayElements(tex, nullptr) : nullptr;
    std::vector<float> out(pts.size());
    p3d::sampleSurface(p.data(), V, i.data(), static_cast<int>(i.size() / 3), hasTex ? u.data() : nullptr,
                       reinterpret_cast<const int32_t*>(t), hasTex ? texSize : 0, c.size() >= p.size() ? c.data() : nullptr,
                       pts.data(), static_cast<int>(pts.size() / 3), out.data());
    if (t) env->ReleaseIntArrayElements(tex, t, JNI_ABORT);
    return toJava(env, out);
}
