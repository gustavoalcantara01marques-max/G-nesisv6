# Gênesis v8

## Novidades da v8

- **Assinatura fixa** (`app/genesis.jks`): da v8 em diante cada versão atualiza por cima da anterior, sem
  apagar modelos baixados e galeria. Não troque nem apague esse arquivo. O build confere a impressão digital.
- **Pesos por mmap**: o app lê os pesos do SF3D e do SDXS direto do arquivo (`OnnxProto.kt`, `ModelLoader.kt`).
  O SDXS tem os pesos dentro do `.onnx`: o app grava uma vez um `.grafo.onnx` só com o grafo. Se o mmap
  falhar, carrega do jeito normal; se o app fechar ao carregar, ele desliga o mmap sozinho.
- **Projetos**: cada modelo da galeria guarda o volume, o histórico, o plano das IAs e (opcional) o triplano
  em FP16. Reabrir e Refinar/Corrigir/Mais resolução continua de onde parou.
- **Desfazer, refazer e comparar**: cada edição vira um item da galeria; Desfazer volta ao anterior e
  Comparar mostra antes (esquerda) e depois (direita) com uma divisão deslizante.
- **Textura nas peças** (visão explodida e GLB das peças).
- **Malha sem arestas não-manifold**: o surface nets desfaz as faces "xadrez" da grade antes de extrair;
  "Simplificar" extrai numa grade 2x mais grossa (continua fechada). Testado em `tests/refine_test.cpp`.
- **Segundo plano**: a fila roda inteira com a tela apagada, notificação com Pausar/Continuar e Cancelar,
  aviso a cada modelo pronto.
- **Pausar e retomar**: Pausar no HUD; o calor pausa até esfriar (até 20 min). Cada etapa pronta (imagem,
  triplano, volume) fica salva: se o app fechar, "Retomar" continua dali.
- **Compartilhar** GLB, OBJ (+MTL+PNG) ou STL por WhatsApp, Drive etc.
- **APU/GPU (NNAPI)**: só FP32/FP16; sem a CPU de referência do NNAPI; confere o resultado (NaN) e volta
  para a CPU; se o app fechar na APU, ela é desligada para aquele modelo. Modo Automático testa e usa o
  mais rápido. O decoder pode rodar na APU com forma fixa, se o teste mostrar que é igual e mais rápido.
- Logo do topo com fundo transparente.


## Novidades da v7

- **Refinar com IAs** (botão Refinar ou Editar → Refinar com IAs), também em modelos da galeria:
  - **IA de geometria**: mede buracos, defeitos da malha, peças sobrepostas, paredes finas e partes
    soltas (núcleo em C++), corrige o que é seguro e pede ao Groq uma revisão das proporções.
  - **IA de detalhamento**: o Groq escolhe parafusos, pistões, painéis, ranhuras, cabos, relevo e
    encaixes por peça e região; o C++ esculpe cada um no volume (sobe para 192³ se houver RAM).
- **IA planejadora** (antes de gerar por texto): lista componentes, articulações, peças separadas,
  detalhes previstos e escolhe o motor (objeto inteiro ou por partes).
- **Texturas** opcionais (512/1024/2048 px): cor da rede por texel, no visualizador e no GLB/OBJ.
- **Núcleos 2/4/6/8** (manual), **limite por temperatura** (cai para 2 núcleos ou pausa) e ONNX
  Runtime sem espera ativa e sem a cópia "otimizada" do grafo (menos RAM e menos calor).
- **Diagnóstico** (RAM, temperatura, núcleos, precisão), **STL** em milímetros para impressão 3D,
  **checagem da foto**, **estimativa de tempo e bateria** e **fila de gerações**.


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

## Novidades da v9
- Vigia contra travamento (tempo, CPU parada, RAM baixa): se travar, tenta de novo numa precisão mais leve na CPU.
- Memória RAM: libera o decodificador antes do encoder, arena de memória menor, reação ao aviso de pouca memória do Android.
- Grade adaptativa (cerca de 5× menos pontos), prévia rápida, cache de imagens.
- ONNX Runtime 1.22.0 (para voltar: `ortVersion=1.19.2` em gradle.properties).
- IA: editar conversando, crítica com visão, análise da imagem, supervisor.
- Textura projetada da foto.
- Inspetor e reparo, otimizador (Leve/Equilibrado/Extremo), modo impressão 3D (suspensos, espessura, escala em mm, divisão com pinos), exportar glTF com validação.
- Modos Qualidade/Desempenho/Impressão/Auto e interface em 5 abas.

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
