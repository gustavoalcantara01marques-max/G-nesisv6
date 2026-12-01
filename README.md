# Gênesis v6

Gera modelos 3D a partir de um texto ou de uma foto. A reconstrução 3D (SF3D) roda **no celular**;
a IA do Groq (na nuvem, opcional) escreve o prompt, inspeciona o resultado e planeja as correções.

## Pipeline

```
pedido ─► Groq: prompt detalhado + o que o objeto deve ser (oco? redondo? alça? peças?)
       ─► SDXS (1 passo) ─► imagem 512x512
       ─► U²-Net (remove fundo) ─► SF3D encoder (FP32 / FP16 / INT8 / INT4) ─► triplano
       ─► decoder (milhões de pontos, em lotes) ─► volume R³
       ─► reparo geométrico (C++) ─► Surface Nets ─► malha com cor
       ─► controle de qualidade ─► refinamento inteligente (Groq vê 4 vistas + métricas e
          planeja operações: revolução, oco/aberto, espelhar, formas, fechar furos...) ─► malha final
```

No fim, o volume é separado em peças (corpo, alça, base...) para a visão explodida; com o Groq, a IA dá nome a elas.

## Tela (v6)

- **HUD holográfico:** o modelo gira sobre um pedestal com anéis de luz. Em pé, o menu fica numa gaveta e os
  painéis embaixo; deitado, o menu fica à esquerda e a Criação Rápida e os Modelos Recentes à direita.
- **Animação de geração:** o pedestal acende, os anéis aceleram, um feixe varre o modelo e partículas sobem;
  o anel de progresso mostra a etapa (Prompt, Imagem, 3D, Ajuste, Peças) e o tempo.
- **Holograma:** malha em fio azul, brilho nas bordas, linhas de varredura e tremulação.
- **Visão explodida:** afasta as peças; toque numa peça (ou no nome dela) para destacá-la.
- **Pirâmide holográfica:** 4 vistas em cruz para uma pirâmide de acrílico sobre a tela.
- **Vídeo:** grava 8 s do modelo girando (ou da pirâmide) em MP4 e abre o compartilhamento.
- **Escaneamento 3D:** foto guiada pela câmera (quadro, nível e inclinação ideal de 30–45°).
- **Exportar:** GLB/OBJ do modelo inteiro ou com as peças como objetos separados.

Geração por partes: a IA divide o objeto em peças; as complexas são geradas pela rede e as simples
(pernas, hastes, furos) viram formas geométricas, tudo encaixado e unido no mesmo volume.

## Configuração (uma vez)

1. **Hugging Face (para converter o SF3D):** aceite a licença em
   huggingface.co/stabilityai/stable-fast-3d, crie um token de leitura e salve no GitHub em
   Settings → Secrets and variables → Actions → New repository secret, com o nome `HF_TOKEN`.
2. **Groq (opcional, recomendado):** crie uma chave em console.groq.com e cole no app em Menu → Nuvem.
   A chave fica só no celular.
3. O repositório precisa ser **público** para o app baixar os modelos das Releases.

## Estrutura

| Pasta | O que é |
|---|---|
| `tools/export_sf3d.py` | Converte o SF3D para ONNX (atenção em blocos para caber no celular) e gera FP32/FP16/INT8/INT4, medindo a qualidade de cada uma |
| `tools/export_sdxs.py` | Converte o SDXS (texto → imagem) |
| `app/src/main/cpp/volume.cpp` | Operações no volume: revolução, oco, espelhar, formas, fechar/abrir, composição de peças, estatísticas |
| `app/src/main/cpp/segment.cpp` | Separação em peças (corpo de revolução + apêndices, degraus e pescoços, estreitamentos), campo de cada peça com tampa e voxelização de malhas |
| `app/src/main/java/.../HoloRenderer.kt` | Cena em OpenGL ES 3: pedestal, anéis, feixe, partículas, holograma, visão explodida e pirâmide |
| `app/src/main/java/.../MainActivity.kt` | HUD: menu, Criação Rápida, Modelos Recentes, ferramentas do modelo |
| `app/src/main/java/.../ScanActivity.kt` | Escaneamento 3D por foto guiada (Camera2) |
| `app/src/main/cpp/render.cpp` | Renderizador em software (vistas para a IA), silhueta e métricas da malha |
| `app/src/main/java/.../Engine.kt` | Motor que roda em segundo plano, controle de qualidade e refinamento inteligente |
| `app/src/main/java/.../Groq.kt` | Cliente do Groq e os pedidos feitos à IA |
| `tests/native_test.cpp` | Teste do núcleo C++ (roda no GitHub antes de compilar) |
| `tests/segment_test.cpp` | Teste da separação em peças (caneca, luminária, boneco, esfera, cubo...) |
