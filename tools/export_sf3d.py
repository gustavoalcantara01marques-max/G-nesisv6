#!/usr/bin/env python3
"""
Converte o SF3D (stabilityai/stable-fast-3d) em modelos ONNX para o app Gênesis.

  encoder_<precisao>.onnx : imagem -> triplano (a parte pesada, roda 1 vez por modelo)
  decoder.onnx            : triplano + pontos 3D -> densidade e cor (MLP pequeno, roda em lotes)

Precisões geradas (o app escolhe no modo manual ou automático):
  fp32 : referência, maior e mais lenta
  fp16 : metade do tamanho; contas em FP16 onde o ONNX Runtime tem suporte
  int8 : pesos das camadas lineares em 8 bits (rápido em ARM com dotprod/i8mm)
  int4 : pesos em 4 bits por blocos (o menor)

Cada uma é comparada com a FP32 (IoU da forma em imagens de exemplo) e o tempo é medido.

A atenção do SF3D cruza 27.648 tokens do triplano com ~3.000 latentes. Feita de uma vez,
a matriz de atenção ocuparia ~5,6 GB. Aqui ela é calculada em blocos (~400 MB cada).
"""
import argparse
import gc
import glob
import math
import os
import shutil
import sys
import time
import types
from dataclasses import dataclass

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

PART_SIZE = 1_900_000_000  # limite de 2 GiB por arquivo nas Releases do GitHub
GRID_EVAL = 96


# ───────────────────────── dependências que só servem no PC ─────────────────────────

def install_stubs():
    def mod(name, **attrs):
        m = types.ModuleType(name)
        for k, v in attrs.items():
            setattr(m, k, v)
        sys.modules[name] = m
        return m

    class _Dummy:
        def __init__(self, *a, **k):
            pass

    mod("texture_baker", TextureBaker=_Dummy)
    mod("uv_unwrapper", Unwrapper=_Dummy)
    mod("pynanoinstantmeshes")
    mod("gpytoolbox")
    mod("rembg", remove=lambda *a, **k: None, new_session=lambda *a, **k: None)
    tm = mod("trimesh", Trimesh=_Dummy)
    tm.visual = types.SimpleNamespace(material=types.SimpleNamespace(PBRMaterial=_Dummy),
                                      texture=types.SimpleNamespace(TextureVisuals=_Dummy))
    tm.transformations = types.SimpleNamespace(rotation_matrix=lambda *a, **k: None)
    mod("open_clip")


def load_sf3d(src, token):
    sys.path.insert(0, os.path.abspath(src))
    install_stubs()
    from huggingface_hub import hf_hub_download
    from omegaconf import OmegaConf
    from safetensors.torch import load_model

    import sf3d.models.tokenizers.dinov2 as dino
    from sf3d.models.utils import BaseModule

    # Estimadores de material/luz (CLIP) não são usados no app: viram módulos vazios
    class Dummy(BaseModule):
        @dataclass
        class Config(BaseModule.Config):
            pass

        def configure(self):
            pass

        def forward(self, *a, **k):
            return {}

    mod = types.ModuleType("genesis_dummy")
    mod.Dummy = Dummy
    sys.modules["genesis_dummy"] = mod

    # O DINOv2 recebe os pesos do próprio SF3D: não precisa baixar os originais
    @classmethod
    def from_config_only(cls, name, *a, **k):
        return cls(cls.config_class.from_pretrained(name))

    dino.Dinov2Model.from_pretrained = from_config_only

    from sf3d.system import SF3D

    repo = "stabilityai/stable-fast-3d"
    try:
        cfg_path = hf_hub_download(repo, "config.yaml", token=token)
        w_path = hf_hub_download(repo, "model.safetensors", token=token)
    except Exception as e:
        print("\nERRO: não consegui baixar o SF3D do Hugging Face.")
        print("1) Aceite a licença em https://huggingface.co/stabilityai/stable-fast-3d")
        print("2) Crie um token de leitura e salve como segredo HF_TOKEN no GitHub.\n")
        raise e
    cfg = OmegaConf.load(cfg_path)
    OmegaConf.resolve(cfg)
    cfg.image_estimator_cls = "genesis_dummy.Dummy"
    cfg.image_estimator = {}
    cfg.global_estimator_cls = "genesis_dummy.Dummy"
    cfg.global_estimator = {}
    model = SF3D(cfg)
    missing, unexpected = load_model(model, w_path, strict=False)
    missing = [k for k in missing if not k.startswith(("image_estimator", "global_estimator"))]
    unexpected = [k for k in unexpected if not k.startswith(("image_estimator", "global_estimator"))]
    if missing:
        raise RuntimeError(f"pesos faltando: {missing[:10]}")
    if unexpected:
        print("aviso: pesos não usados:", unexpected[:10])
    model.eval()
    n = sum(p.numel() for p in model.parameters()) / 1e6
    print(f"SF3D carregado: {n:.0f} M parâmetros, imagem {model.cfg.cond_image_size}px, "
          f"limiar {model.cfg.isosurface_threshold}, raio {model.cfg.radius}")
    return model


# ───────────────────────── otimizações de memória para o celular ─────────────────────────

SCORE_BUDGET = 96_000_000  # elementos por bloco da matriz de atenção (~384 MB em FP32)
FF_CHUNK = 4096


def patch_memory():
    import sf3d.models.transformers.backbone as bb

    def attn_forward(self, x_q, x_kv):
        B, Nq, C = x_q.shape
        Nkv = x_kv.shape[1]
        H = self.num_heads
        D = C // H
        k = self.wk(x_kv).reshape(B, Nkv, H, D).permute(0, 2, 3, 1)  # B H D Nkv
        v = self.wv(x_kv).reshape(B, Nkv, H, D).permute(0, 2, 1, 3)  # B H Nkv D
        step = max(64, SCORE_BUDGET // (H * Nkv))
        outs = []
        for s in range(0, Nq, step):
            q = self.wq(x_q[:, s:s + step])
            n = q.shape[1]
            q = q.reshape(B, n, H, D).permute(0, 2, 1, 3) * self.scale
            a = torch.softmax(torch.matmul(q, k), dim=-1)
            o = torch.matmul(a, v).permute(0, 2, 1, 3).reshape(B, n, C)
            outs.append(self.proj(o))
        return outs[0] if len(outs) == 1 else torch.cat(outs, dim=1)

    def ff_forward(self, x):
        def run(t):
            for m in self.net:
                t = m(t)
            return t

        if x.shape[1] <= FF_CHUNK:
            return run(x)
        return torch.cat([run(x[:, s:s + FF_CHUNK]) for s in range(0, x.shape[1], FF_CHUNK)], dim=1)

    bb.CrossAttention.forward = attn_forward
    bb.FeedForward.forward = ff_forward


def freeze_pos_encoding(model, size):
    """A interpolação bicúbica das posições do DINOv2 não exporta: vira constante."""
    emb = model.image_tokenizer.model.embeddings
    with torch.no_grad():
        dummy = torch.zeros(1, (size // emb.config.patch_size) ** 2 + 1, emb.config.hidden_size)
        const = emb.interpolate_pos_encoding(dummy, size, size).detach().clone()
    emb.register_buffer("genesis_pos", const)
    emb.interpolate_pos_encoding = lambda embeddings, h, w: emb.genesis_pos


# ───────────────────────── as duas partes exportadas ─────────────────────────

class Encoder(nn.Module):
    """Imagem (1,3,S,S) em [0,1], já sobre fundo cinza -> triplano (1,3,C,H,W)."""

    def __init__(self, m):
        super().__init__()
        self.m = m
        S = m.cfg.cond_image_size
        from sf3d.utils import create_intrinsic_from_fov_deg, default_cond_c2w

        c2w = default_cond_c2w(m.cfg.default_distance)
        intr, intr_n = create_intrinsic_from_fov_deg(m.cfg.default_fovy_deg, S, S)
        batch = {
            "rgb_cond": torch.zeros(1, 1, S, S, 3),
            "mask_cond": torch.zeros(1, 1, S, S, 1),
            "c2w_cond": c2w.view(1, 1, 4, 4),
            "intrinsic_cond": intr.view(1, 1, 3, 3),
            "intrinsic_normed_cond": intr_n.view(1, 1, 3, 3),
        }
        with torch.no_grad():
            cam = m.camera_embedder(**batch)  # a câmera é sempre a mesma: vira constante
        self.register_buffer("cam", cam.detach().clone())

    def forward(self, image):
        m = self.m
        tok = m.image_tokenizer(image[:, None], modulation_cond=self.cam)  # B Nv C Nt
        B, Nv, C, Nt = tok.shape
        tok = tok.permute(0, 1, 3, 2).reshape(B, Nv * Nt, C)
        tokens = m.tokenizer(1)
        tokens = m.backbone(tokens, encoder_hidden_states=tok, modulation_cond=None)
        return m.post_processor(m.tokenizer.detokenize(tokens))


def act(name, x):
    name = (name or "none").lower()
    if name in ("none", "linear", "identity"):
        return x
    if name in ("exp", "trunc_exp"):
        return torch.exp(x)
    if name in ("shifted_exp", "shifted_trunc_exp"):
        return torch.exp(x - 1.0)
    if name == "sigmoid":
        return torch.sigmoid(x)
    if name == "tanh":
        return torch.tanh(x)
    if name == "shifted_softplus":
        return F.softplus(x - 1.0)
    if name == "relu":
        return F.relu(x)
    if name == "softplus":
        return F.softplus(x)
    raise ValueError(f"ativação não suportada na exportação: {name}")


class Decoder(nn.Module):
    """triplano (1,3,C,H,W) + pontos (N,3) em [-1,1] -> densidade (N,1), cor (N,3)."""

    def __init__(self, m):
        super().__init__()
        self.heads = m.decoder.heads
        self.spec = {h.name: h for h in m.decoder.cfg.heads}
        for need in ("density", "features"):
            if need not in self.spec:
                raise RuntimeError(f"decoder sem a saída {need}: {list(self.spec)}")

    def head(self, name, x):
        h = self.spec[name]
        return act(h.output_activation, self.heads[name](x) + h.out_bias)

    def forward(self, triplane, points):
        tp = triplane[0]  # (3, C, H, W)
        uv = torch.stack((points[:, [0, 1]], points[:, [0, 2]], points[:, [1, 2]]), dim=0)  # (3,N,2)
        feat = F.grid_sample(tp, uv[:, None], align_corners=True, mode="bilinear")  # (3,C,1,N)
        feat = feat[:, :, 0, :].permute(2, 0, 1).reshape(points.shape[0], -1)  # (N, 3C)
        return self.head("density", feat), self.head("features", feat)


# ───────────────────────── imagens de exemplo ─────────────────────────

def load_examples(src, S, count=3):
    from PIL import Image

    files = sorted(glob.glob(os.path.join(src, "demo_files", "examples", "*.png")))
    out = []
    for f in files:
        im = Image.open(f)
        if im.mode != "RGBA":
            continue
        a = np.asarray(im)[:, :, 3]
        ys, xs = np.nonzero(a > 127)
        if len(xs) == 0:
            continue
        x0, x1, y0, y1 = xs.min(), xs.max(), ys.min(), ys.max()
        side = int(max(x1 - x0, y1 - y0) / 0.85)
        cx, cy = (x0 + x1) // 2, (y0 + y1) // 2
        canvas = Image.new("RGBA", (side, side), (0, 0, 0, 0))
        canvas.paste(im.crop((cx - side // 2, cy - side // 2, cx - side // 2 + side, cy - side // 2 + side)), (0, 0))
        arr = np.asarray(canvas.resize((S, S), Image.LANCZOS)).astype(np.float32) / 255.0
        rgb = arr[:, :, :3] * arr[:, :, 3:] + 0.5 * (1 - arr[:, :, 3:])
        out.append((os.path.basename(f), rgb.transpose(2, 0, 1)[None].copy()))
        if len(out) >= count:
            break
    if not out:
        raise RuntimeError("nenhuma imagem de exemplo RGBA encontrada")
    return out


def grid_points(res):
    lin = np.linspace(-1, 1, res, dtype=np.float32)
    g = np.stack(np.meshgrid(lin, lin, lin, indexing="ij"), -1).reshape(-1, 3)
    return g


# ───────────────────────── ONNX: salvar, dividir, quantizar ─────────────────────────

def save_external(model_proto, path):
    import onnx

    data = os.path.basename(path) + ".data"
    if os.path.exists(path + ".data"):
        os.remove(path + ".data")
    onnx.save_model(model_proto, path, save_as_external_data=True, all_tensors_to_one_file=True,
                    location=data, size_threshold=1024)


def export_encoder(enc, S, path, work):
    import onnx

    tmpdir = os.path.join(work, "enc_raw")
    os.makedirs(tmpdir, exist_ok=True)
    raw = os.path.join(tmpdir, "encoder.onnx")
    x = torch.rand(1, 3, S, S)
    t0 = time.time()
    with torch.no_grad():
        torch.onnx.export(enc, (x,), raw, input_names=["image"], output_names=["triplane"],
                          opset_version=17, do_constant_folding=True)
    print(f"encoder exportado em {time.time() - t0:.0f} s")
    m = onnx.load(raw, load_external_data=True)
    save_external(m, path)
    del m
    shutil.rmtree(tmpdir, ignore_errors=True)
    gc.collect()


def ort_session(path):
    import onnxruntime as ort

    o = ort.SessionOptions()
    o.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    o.intra_op_num_threads = os.cpu_count() or 4
    return ort.InferenceSession(path, o, providers=["CPUExecutionProvider"])


def make_fp16(src, dst):
    """FP16 com contas em meia precisão onde o ONNX Runtime (CPU) tem kernel; o resto fica em FP32."""
    import onnx
    from onnxconverter_common import float16

    block = set()
    for attempt in range(12):
        m = onnx.load(src, load_external_data=True)
        m16 = float16.convert_float_to_float16(m, keep_io_types=True, disable_shape_infer=True,
                                               op_block_list=sorted(block) if block else None)
        save_external(m16, dst)
        del m, m16
        gc.collect()
        try:
            s = ort_session(dst)
            del s
            print(f"FP16 ok; operações mantidas em FP32: {sorted(block) or 'nenhuma'}")
            return True
        except Exception as e:
            msg = str(e)
            op = None
            key = "implementation for "
            if key in msg:
                op = msg.split(key, 1)[1].split("(")[0].strip()
            if not op or op in block:
                print("FP16 falhou:", msg[:400])
                return False
            print(f"  sem kernel FP16 para {op}: mantendo em FP32")
            block.add(op)
    return False


def make_int8(src, dst):
    from onnxruntime.quantization import QuantType, quantize_dynamic

    quantize_dynamic(src, dst, weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul", "Gemm"],
                     per_channel=False, use_external_data_format=True)
    fix_external_name(dst)


def make_int4(src, dst):
    import onnx
    from onnxruntime.quantization.matmul_4bits_quantizer import MatMul4BitsQuantizer

    m = onnx.load(src, load_external_data=True)
    q = MatMul4BitsQuantizer(m, block_size=32, is_symmetric=True, accuracy_level=4)
    q.process()
    save_external(q.model.model, dst)


def fix_external_name(path):
    """Garante um único arquivo de dados chamado <modelo>.data."""
    import onnx

    m = onnx.load(path, load_external_data=True)
    for f in glob.glob(path + "*"):
        if f != path and not f.endswith(".onnx"):
            os.remove(f)
    save_external(m, path)


def files_of(path):
    out = [path]
    if os.path.exists(path + ".data"):
        out.append(path + ".data")
    return out


def split_for_release(path, outdir):
    """Copia para a pasta da release, dividindo arquivos > 1,9 GB. Retorna (nome, tamanho, partes)."""
    name = os.path.basename(path)
    size = os.path.getsize(path)
    if size <= PART_SIZE:
        shutil.move(path, os.path.join(outdir, name))
        return name, size, 0
    parts = 0
    with open(path, "rb") as f:
        while True:
            chunk = f.read(PART_SIZE)
            if not chunk:
                break
            with open(os.path.join(outdir, f"{name}.part{parts}"), "wb") as o:
                o.write(chunk)
            parts += 1
    os.remove(path)
    return name, size, parts


# ───────────────────────── avaliação ─────────────────────────

def triplane_of(sess, img):
    return sess.run(None, {sess.get_inputs()[0].name: img})[0]


def occupancy(dec_sess, tp, thr):
    pts = grid_points(GRID_EVAL)
    out = []
    for s in range(0, len(pts), 131072):
        d = dec_sess.run(["density"], {"triplane": tp, "points": pts[s:s + 131072]})[0]
        out.append(d[:, 0] > thr)
    return np.concatenate(out)


def iou(a, b):
    u = np.logical_or(a, b).sum()
    return float(np.logical_and(a, b).sum() / u) if u else 1.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sf3d", required=True, help="pasta com o código do stable-fast-3d")
    ap.add_argument("--out", required=True, help="arquivos da release (baixados pelo app)")
    ap.add_argument("--apk", required=True, help="arquivos que vão dentro do APK")
    ap.add_argument("--work", required=True)
    args = ap.parse_args()
    for d in (args.out, args.apk, args.work):
        os.makedirs(d, exist_ok=True)
    token = os.environ.get("HF_TOKEN") or None
    torch.set_num_threads(os.cpu_count() or 4)

    model = load_sf3d(args.sf3d, token)
    S = int(model.cfg.cond_image_size)
    thr = float(model.cfg.isosurface_threshold)
    radius = float(model.cfg.radius)
    patch_memory()
    freeze_pos_encoding(model, S)
    enc = Encoder(model).eval()
    dec = Decoder(model).eval()
    examples = load_examples(args.sf3d, S)

    # referência em PyTorch (para conferir a exportação)
    with torch.no_grad():
        t0 = time.time()
        ref_tp = enc(torch.from_numpy(examples[0][1])).numpy()
        print(f"PyTorch: triplano {ref_tp.shape} em {time.time() - t0:.0f} s")

    # decoder (pequeno, vai no APK)
    dec_path = os.path.join(args.apk, "decoder.onnx")
    with torch.no_grad():
        torch.onnx.export(dec, (torch.from_numpy(ref_tp), torch.rand(1000, 3) * 2 - 1), dec_path,
                          input_names=["triplane", "points"], output_names=["density", "color"],
                          dynamic_axes={"points": {0: "n"}, "density": {0: "n"}, "color": {0: "n"}},
                          opset_version=17)
    dec_sess = ort_session(dec_path)

    fp32 = os.path.join(args.work, "encoder_fp32.onnx")
    export_encoder(enc, S, fp32, args.work)
    del enc, model
    gc.collect()

    variants = [("fp32", fp32, None), ("fp16", os.path.join(args.work, "encoder_fp16.onnx"), make_fp16),
                ("int8", os.path.join(args.work, "encoder_int8.onnx"), make_int8),
                ("int4", os.path.join(args.work, "encoder_int4.onnx"), make_int4)]

    ref_occ = []
    results = []
    for name, path, maker in variants:
        print(f"\n── variante {name} ──")
        if maker is not None:
            try:
                ok = maker(fp32, path)
                if ok is False:
                    continue
            except Exception as e:
                print(f"variante {name} falhou: {e}")
                continue
        try:
            t0 = time.time()
            sess = ort_session(path)
            load_s = time.time() - t0
            ious, secs = [], []
            for i, (fname, img) in enumerate(examples):
                t0 = time.time()
                tp = triplane_of(sess, img)
                secs.append(time.time() - t0)
                if name == "fp32" and i == 0:
                    diff = float(np.abs(tp - ref_tp).max())
                    print(f"diferença máxima ONNX x PyTorch: {diff:.5f}")
                occ = occupancy(dec_sess, tp, thr)
                if name == "fp32":
                    ref_occ.append(occ)
                    ious.append(1.0)
                else:
                    ious.append(iou(occ, ref_occ[i]))
                print(f"  {fname}: {secs[-1]:.1f} s, IoU {ious[-1]:.4f}")
            del sess
            gc.collect()
            size = sum(os.path.getsize(f) for f in files_of(path))
            results.append((name, path, float(np.mean(ious)), float(np.mean(secs)), load_s, size))
        except Exception as e:
            print(f"variante {name} não rodou: {e}")

    print("\n══ qualidade de cada precisão (IoU da forma em relação à FP32) ══")
    for name, _, q, sec, load_s, size in results:
        print(f"  {name:5s}  IoU {q:.4f}   {sec:6.1f} s/imagem (PC)   carregar {load_s:5.1f} s   {size / 1e6:7.0f} MB")
    good = [r for r in results if r[2] >= 0.93]
    rec = min(good, key=lambda r: r[3])[0] if good else "fp32"
    print(f"RECOMENDADA: {rec}")

    # arquivos da release + manifesto
    lines = [f"img {S}", "fg_ratio 0.85", f"radius {radius}", f"threshold {thr}",
             "triplane " + " ".join(str(int(x)) for x in ref_tp.shape), f"partsize {PART_SIZE}", f"recommended {rec}"]
    for name, path, q, sec, load_s, size in results:
        names = []
        for f in files_of(path):
            fname, fsize, parts = split_for_release(f, args.out)
            names.append(fname)
            lines.append(f"file {fname} {fsize} {parts}")
        lines.append(f"variant {name} {q:.4f} {sec:.1f} " + " ".join(names))
    with open(os.path.join(args.out, "sf3d_manifest.txt"), "w") as f:
        f.write("\n".join(lines) + "\n")
    shutil.copy(os.path.join(args.out, "sf3d_manifest.txt"), os.path.join(args.apk, "sf3d_manifest.txt"))
    print("\n".join(lines))


if __name__ == "__main__":
    main()
