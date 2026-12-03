#include <jni.h>

#include <string>
#include <vector>

#include "meshclean.h"
#include "refine.h"
#include "render.h"
#include "segment.h"
#include "surfacenets.h"
#include "tools.h"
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
                                              jbyteArray out) {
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
    std::vector<float> info = p3d::segmentParts(f, sl.empty() ? nullptr : sl.data(), R, parts);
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

// ───────────────────────── v9: ferramentas de malha ─────────────────────────
namespace {
jobjectArray cmeshToJava(JNIEnv* env, const p3d::CMesh& m, const std::string* text) {
    jfloatArray pos = toJava(env, m.pos), nor = toJava(env, m.nor), col = toJava(env, m.col);
    jintArray idx = env->NewIntArray(static_cast<jsize>(m.idx.size()));
    if (!pos || !nor || !col || !idx) return nullptr;
    env->SetIntArrayRegion(idx, 0, static_cast<jsize>(m.idx.size()), m.idx.data());
    jobjectArray out = env->NewObjectArray(text ? 5 : 4, env->FindClass("java/lang/Object"), nullptr);
    env->SetObjectArrayElement(out, 0, pos);
    env->SetObjectArrayElement(out, 1, nor);
    env->SetObjectArrayElement(out, 2, col);
    env->SetObjectArrayElement(out, 3, idx);
    if (text) env->SetObjectArrayElement(out, 4, env->NewStringUTF(text->c_str()));
    return out;
}
p3d::CMesh cmeshFrom(JNIEnv* env, jfloatArray pos, jfloatArray col, jintArray idx) {
    p3d::CMesh m;
    m.pos = floats(env, pos);
    m.col = floats(env, col);
    if (m.col.size() != m.pos.size()) m.col.assign(m.pos.size(), 0.7f);
    m.idx = ints(env, idx);
    return m;
}
jobjectArray pairToJava(JNIEnv* env, const std::vector<float>& a, const std::vector<float>& b) {
    jobjectArray out = env->NewObjectArray(2, env->FindClass("java/lang/Object"), nullptr);
    env->SetObjectArrayElement(out, 0, toJava(env, a));
    env->SetObjectArrayElement(out, 1, toJava(env, b));
    return out;
}
}  // namespace

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_weldMesh(JNIEnv* env, jclass, jfloatArray pos, jfloatArray col, jintArray idx) {
    p3d::CMesh m = cmeshFrom(env, pos, col, idx);
    p3d::CMesh w = p3d::weld(m.pos.data(), m.col.data(), m.V(), m.idx.data(), m.T(), 1e-6f);
    return cmeshToJava(env, w, nullptr);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_inspectMesh(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jlong maxPairs) {
    std::vector<float> p = floats(env, pos);
    std::vector<int32_t> i = ints(env, idx);
    return toJava(env, p3d::inspect(p.data(), static_cast<int>(p.size() / 3), i.data(), static_cast<int>(i.size() / 3), maxPairs));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_repairMesh(JNIEnv* env, jclass, jfloatArray pos, jfloatArray col, jintArray idx, jint maxHole,
                                            jboolean removeSmall) {
    p3d::CMesh m = cmeshFrom(env, pos, col, idx);
    std::string log = p3d::repair(m, maxHole, removeSmall);
    return cmeshToJava(env, m, &log);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_decimateMesh(JNIEnv* env, jclass, jfloatArray pos, jfloatArray col, jintArray idx, jint target) {
    p3d::CMesh m = cmeshFrom(env, pos, col, idx);
    std::string log = p3d::decimate(m, target);
    return cmeshToJava(env, m, &log);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_overhangs(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jfloat maxDeg) {
    p3d::CMesh m = cmeshFrom(env, pos, nullptr, idx);
    std::vector<float> per;
    std::vector<float> s = p3d::overhangs(m, maxDeg, per);
    return pairToJava(env, per, s);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_prompt3d_app_NativeMesh_thickness(JNIEnv* env, jclass, jfloatArray pos, jfloatArray nor, jintArray idx, jfloat minThick) {
    p3d::CMesh m = cmeshFrom(env, pos, nullptr, idx);
    m.nor = floats(env, nor);
    if (m.nor.size() != m.pos.size()) p3d::computeNormals(m);
    std::vector<float> per;
    std::vector<float> s = p3d::thickness(m, minThick, per);
    return pairToJava(env, per, s);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_projectImage(JNIEnv* env, jclass, jfloatArray pos, jintArray idx, jintArray argb, jbyteArray mask,
                                              jint w, jint h, jfloatArray pts) {
    std::vector<float> p = floats(env, pos), q = floats(env, pts);
    std::vector<int32_t> i = ints(env, idx);
    std::vector<int32_t> img = ints(env, argb);
    if (static_cast<long long>(img.size()) < static_cast<long long>(w) * h || !mask || env->GetArrayLength(mask) < w * h) return nullptr;
    std::vector<uint8_t> m(static_cast<size_t>(w) * h);
    env->GetByteArrayRegion(mask, 0, w * h, reinterpret_cast<jbyte*>(m.data()));
    std::vector<float> out;
    p3d::projectImage(p.data(), static_cast<int>(p.size() / 3), i.data(), static_cast<int>(i.size() / 3),
                      reinterpret_cast<const uint32_t*>(img.data()), m.data(), w, h, q.data(), static_cast<int>(q.size() / 3), out);
    return toJava(env, out);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_prompt3d_app_NativeMesh_pieceField(JNIEnv* env, jclass, jfloatArray field, jint R, jfloatArray lo, jfloatArray hi, jint nx,
                                            jint ny, jint nz, jint ix, jint iy, jint iz, jfloat pinR, jfloat tol) {
    if (!cube(env, field, R)) return nullptr;
    std::vector<float> l = floats(env, lo), hh = floats(env, hi);
    if (l.size() < 3 || hh.size() < 3) return nullptr;
    jfloat* f = env->GetFloatArrayElements(field, nullptr);
    std::vector<float> out;
    p3d::pieceField(f, R, l.data(), hh.data(), nx, ny, nz, ix, iy, iz, pinR, tol, out);
    env->ReleaseFloatArrayElements(field, f, JNI_ABORT);
    return toJava(env, out);
}
