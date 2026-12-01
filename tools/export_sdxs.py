#!/usr/bin/env python3
"""
Converte o SDXS-512-DreamShaper (texto -> imagem em 1 passo) para ONNX.

Divide em 3 modelos, carregados um de cada vez no celular:
  sd_text.onnx : ids do prompt (1,77) -> embeddings (1,77,768)     [CLIP ViT-L]
  sd_unet.onnx : ruido (1,4,64,64) + embeddings -> latente final    [UNet + passo do scheduler]
  sd_vae.onnx  : latente -> imagem (1,3,512,512) em [0,1]           [TAESD]

O passo unico do scheduler e "assado" dentro do sd_unet.onnx, entao o app nao
precisa implementar scheduler nenhum. Gera tambem os arquivos do tokenizer e
casos de teste para validar o tokenizer em Kotlin.
"""
import argparse
import copy
import gc
import os
import shutil
import time

import numpy as np
import torch
import torch.nn as nn

REPO = "IDKiro/sdxs-512-dreamshaper"
PROMPTS = [
    "a red ceramic coffee mug, single object, centered, isolated on plain white background",
    "a cute wooden toy robot, single object, centered, isolated on plain white background",
]
TOKENIZER_TESTS = [
    "a red ceramic coffee mug",
    "A  Cute   Wooden TOY robot!!",
    "pikachu, 3d render, 8k, (masterpiece:1.2)",
    "café com pão, açúcar e maçã",
    "it's a dog's life; they're here & we'll see",
    "1234 5.67 #hashtag @user e-mail user@test.com",
    "word " * 90,
]


class TextEncoder(nn.Module):
    def __init__(self, te):
        super().__init__()
        self.te = te

    def forward(self, input_ids):
        return self.te(input_ids)[0]


class UNetStep(nn.Module):
    """latente = a * (ruido * sigma) + b * unet(c * ruido * sigma, t, emb)"""

    def __init__(self, unet, t, sigma, a, b, c):
        super().__init__()
        self.unet = unet
        self.register_buffer("t", torch.tensor(t, dtype=torch.float32).reshape(1))
        self.sigma, self.a, self.b, self.c = float(sigma), float(a), float(b), float(c)

    def forward(self, noise, text_emb):
        lat = noise * self.sigma
        eps = self.unet(lat * self.c, self.t, encoder_hidden_states=text_emb).sample
        return self.a * lat + self.b * eps


class VaeDecoder(nn.Module):
    def __init__(self, vae):
        super().__init__()
        self.vae = vae
        self.sf = float(getattr(vae.config, "scaling_factor", 1.0))

    def forward(self, latents):
        img = self.vae.decode(latents / self.sf).sample
        return (img / 2 + 0.5).clamp(0, 1)


def size_mb(path):
    return os.path.getsize(path) / 1e6


def scheduler_coefficients(pipe):
    """Mede o passo unico do scheduler como combinacao linear e confere."""
    sch = copy.deepcopy(pipe.scheduler)
    sch.set_timesteps(1)
    t = sch.timesteps[0]
    sigma = float(sch.init_noise_sigma)
    shape = (1, 4, 64, 64)

    def step(lat, eps):
        s = copy.deepcopy(pipe.scheduler)
        s.set_timesteps(1)
        return s.step(eps, s.timesteps[0], lat).prev_sample

    def scale(lat):
        s = copy.deepcopy(pipe.scheduler)
        s.set_timesteps(1)
        return s.scale_model_input(lat, s.timesteps[0])

    one, zero = torch.ones(shape), torch.zeros(shape)
    a = step(one, zero).mean().item()
    b = step(zero, one).mean().item()
    c = scale(one).mean().item()
    lat, eps = torch.randn(shape), torch.randn(shape)
    err = (step(lat, eps) - (a * lat + b * eps)).abs().max().item()
    err_c = (scale(lat) - c * lat).abs().max().item()
    print(f">> scheduler {type(pipe.scheduler).__name__}: t={float(t)} sigma={sigma} "
          f"a={a:.6f} b={b:.6f} c={c:.6f} (erro {err:.1e}/{err_c:.1e})", flush=True)
    assert err < 1e-4 and err_c < 1e-4, "passo do scheduler nao e linear"
    return float(t), sigma, a, b, c


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="sdxs")
    ap.add_argument("--work", default="sdwork")
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    os.makedirs(args.work, exist_ok=True)

    from diffusers import StableDiffusionPipeline
    from diffusers.models.attention_processor import AttnProcessor

    torch.set_grad_enabled(False)
    print(f">> baixando {REPO}...", flush=True)
    pipe = StableDiffusionPipeline.from_pretrained(REPO, torch_dtype=torch.float32, safety_checker=None)
    pipe.unet.set_attn_processor(AttnProcessor())  # atencao "classica": exporta melhor
    tok = pipe.tokenizer
    for name, m in (("text_encoder", pipe.text_encoder), ("unet", pipe.unet), ("vae", pipe.vae)):
        print(f"   {name}: {sum(p.numel() for p in m.parameters()) / 1e6:.1f} M parametros", flush=True)

    # ── tokenizer: vocab em ordem de id + merges usados + casos de teste ──
    vocab = tok.get_vocab()
    inv = [None] * len(vocab)
    for k, v in vocab.items():
        inv[v] = k
    assert all(x is not None and "\n" not in x for x in inv)
    with open(os.path.join(args.out, "vocab.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(inv) + "\n")
    merges = [" ".join(pair) for pair, _ in sorted(tok.bpe_ranks.items(), key=lambda kv: kv[1])]
    with open(os.path.join(args.out, "merges.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(merges) + "\n")
    with open(os.path.join(args.out, "tokenizer_test.txt"), "w", encoding="utf-8") as f:
        for p in TOKENIZER_TESTS:
            ids = tok(p, padding="max_length", max_length=tok.model_max_length, truncation=True).input_ids
            f.write(p + "\t" + ",".join(map(str, ids)) + "\n")
    print(f">> tokenizer: {len(inv)} tokens, {len(merges)} merges, pad={tok.pad_token_id} "
          f"bos={tok.bos_token_id} eos={tok.eos_token_id}", flush=True)

    t, sigma, a, b, c = scheduler_coefficients(pipe)
    text = TextEncoder(pipe.text_encoder).eval()
    unet = UNetStep(pipe.unet, t, sigma, a, b, c).eval()
    vae = VaeDecoder(pipe.vae).eval()

    # ── confere a cadeia contra o pipeline oficial do diffusers ──
    gen = torch.Generator().manual_seed(0)
    noise = torch.randn((1, 4, 64, 64), generator=gen)
    ids = torch.tensor([tok(PROMPTS[0], padding="max_length", max_length=77, truncation=True).input_ids])
    mine = vae(unet(noise, text(ids)))[0].permute(1, 2, 0).numpy()
    ref = pipe(PROMPTS[0], num_inference_steps=1, guidance_scale=0, latents=noise.clone(),
               output_type="np").images[0]
    diff = np.abs(mine - ref).max()
    print(f">> cadeia separada vs pipeline oficial: diferenca maxima {diff:.2e}", flush=True)
    assert diff < 2e-2, "a cadeia exportada nao reproduz o pipeline"

    # Referencias PyTorch para medir as quantizacoes
    cases = []
    for i, p in enumerate(PROMPTS):
        g = torch.Generator().manual_seed(100 + i)
        n = torch.randn((1, 4, 64, 64), generator=g)
        pid = np.array([tok(p, padding="max_length", max_length=77, truncation=True).input_ids], np.int64)
        emb = text(torch.from_numpy(pid))
        img = vae(unet(n, emb)).numpy()
        cases.append((pid, n.numpy(), emb.numpy(), img))
        try:
            from PIL import Image
            Image.fromarray((img[0].transpose(1, 2, 0) * 255).astype(np.uint8)).save(
                os.path.join(args.work, f"ref_{i}.png"))
        except Exception:  # noqa: BLE001
            pass

    # ── exportacao ONNX ──
    f_text = os.path.join(args.work, "sd_text_fp32.onnx")
    f_unet = os.path.join(args.work, "sd_unet_fp32.onnx")
    f_vae = os.path.join(args.out, "sd_vae.onnx")
    print(">> exportando ONNX...", flush=True)
    torch.onnx.export(text, (ids,), f_text, input_names=["input_ids"], output_names=["text_emb"],
                      opset_version=17, do_constant_folding=True)
    torch.onnx.export(unet, (noise, text(ids)), f_unet, input_names=["noise", "text_emb"],
                      output_names=["latents"], opset_version=17, do_constant_folding=True)
    torch.onnx.export(vae, (noise,), f_vae, input_names=["latents"], output_names=["image"],
                      opset_version=17, do_constant_folding=True)
    for f in (f_text, f_unet, f_vae):
        print(f"   {os.path.basename(f)}: {size_mb(f):.0f} MB", flush=True)
    del pipe, text, unet, vae
    gc.collect()

    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic

    so = ort.SessionOptions()
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

    def sess(path):
        return ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])

    vae_s = sess(f_vae)

    def psnr(x, y):
        mse = float(np.mean((x - y) ** 2))
        return 99.0 if mse == 0 else 10 * np.log10(1.0 / mse)

    # ── text encoder: FP32 vs INT8 ──
    print(">> text encoder:", flush=True)
    text_cands = [("FP32", f_text)]
    q = os.path.join(args.work, "sd_text_int8.onnx")
    quantize_dynamic(f_text, q, weight_type=QuantType.QInt8, per_channel=True,
                     op_types_to_quantize=["MatMul", "Gemm"], extra_options={"MatMulConstBOnly": True})
    text_cands.append(("INT8 canal", q))
    best_text = None
    for name, path in text_cands:
        s = sess(path)
        cos = []
        for pid, _, emb, _ in cases:
            e = s.run(None, {"input_ids": pid})[0].reshape(-1)
            r = emb.reshape(-1)
            cos.append(float(np.dot(e, r) / (np.linalg.norm(e) * np.linalg.norm(r) + 1e-9)))
        del s
        ok = min(cos) > 0.995
        print(f"   {name:<12} {size_mb(path):6.0f} MB | similaridade {min(cos):.5f} {'ok' if ok else ''}", flush=True)
        if ok:
            best_text = (name, path)
    shutil.copy(best_text[1], os.path.join(args.out, "sd_text.onnx"))
    print(f"   ESCOLHIDO: {best_text[0]}", flush=True)

    # ── UNet: FP32 vs quantizacoes, medidas pela imagem final ──
    print(">> UNet (PSNR da imagem final contra o PyTorch; >= 24 dB e visualmente proximo):", flush=True)
    unet_cands = [("FP32", f_unet, {})]
    unet_cands.append(("INT8 MatMul", os.path.join(args.work, "u_mm.onnx"),
                       dict(weight_type=QuantType.QInt8, per_channel=True, op_types_to_quantize=["MatMul", "Gemm"])))
    unet_cands.append(("INT8 MatMul+Conv", os.path.join(args.work, "u_all.onnx"),
                       dict(weight_type=QuantType.QUInt8, per_channel=False,
                            op_types_to_quantize=["MatMul", "Gemm", "Conv"])))
    results = []
    for name, path, qargs in unet_cands:
        try:
            if qargs:
                quantize_dynamic(f_unet, path, extra_options={"MatMulConstBOnly": True}, **qargs)
            s = sess(path)
            ps, times = [], []
            for _, n, emb, img in cases:
                t0 = time.time()
                lat = s.run(None, {"noise": n, "text_emb": emb})[0]
                times.append(time.time() - t0)
                out = vae_s.run(None, {"latents": lat})[0]
                ps.append(psnr(out, img))
            del s
            gc.collect()
            r = dict(name=name, path=path, psnr=min(ps), mb=size_mb(path), t=float(np.mean(times)))
            results.append(r)
            print(f"   {name:<17} {r['mb']:6.0f} MB | PSNR {r['psnr']:5.1f} dB | {r['t']:.1f}s no CI", flush=True)
        except Exception as e:  # noqa: BLE001
            print(f"   {name}: falhou ({e})", flush=True)
    good = [r for r in results if r["psnr"] >= 24 or r["name"] == "FP32"]
    best = min(good, key=lambda r: r["mb"])
    shutil.copy(best["path"], os.path.join(args.out, "sd_unet.onnx"))
    print(f"   ESCOLHIDO: {best['name']}", flush=True)

    # Lista de arquivos que o app baixa e confere pelo tamanho
    with open(os.path.join(args.out, "sd_manifest.txt"), "w") as f:
        for name in ("sd_text.onnx", "sd_unet.onnx", "sd_vae.onnx"):
            f.write(f"{name} {os.path.getsize(os.path.join(args.out, name))}\n")
    print(">> pronto:", sorted(os.listdir(args.out)), flush=True)


if __name__ == "__main__":
    main()
