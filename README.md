<div align="center">
  <img src=".github/assets/grimorio-ia.png" alt="Mascote do Grimório IA, um gato com chapéu de mago lendo um livro" width="152">
  <h1>Grimório IA</h1>
  <p>Leitor Android para mangás, HQs e webtoons, com ampliação de imagem, zoom nos balões e exportação para e-readers.</p>
  <p><a href="https://github.com/MarildoScopell/Grimorio-IA/releases/latest"><strong>Baixar a versão oficial</strong></a> · <a href="#recursos">Recursos</a> · <a href="#créditos">Créditos</a></p>
</div>

## Downloads

Na [página da versão oficial](https://github.com/MarildoScopell/Grimorio-IA/releases/latest), escolha o **APK** para Android 8.0 ou superior em aparelhos ARM64. Para usar a GPU do computador, baixe também o **Companion** para Windows de 64 bits. Os arquivos ficam disponíveis para contas com acesso a este repositório privado.

Abra o capítulo e toque em **IA** na barra do leitor para escolher **GPU local (Vulkan)** ou **PC remoto**. Para usar o PC, abra o Companion no Windows e conecte os dois aparelhos à mesma rede Wi-Fi. O Android pode encontrar o Companion automaticamente. Se precisar, informe o endereço exibido pelo Companion nas configurações de IA.

## Recursos

| Recurso | Como funciona |
| --- | --- |
| Biblioteca e leitura | Organize séries por categoria, leia arquivos locais e capítulos baixados e ajuste a direção de leitura. A base é o Mihon 0.21.3. |
| Ampliação de imagem durante a leitura | Use a GPU do celular ou do PC. Na GPU local, escolha adiantar 4, 8 ou 16 páginas, o capítulo inteiro ou usar fluxo contínuo. No PC, escolha o modelo e o modo de processamento do capítulo. |
| Downloads com IA | A varinha na lista de capítulos baixa um CBZ aprimorado. A GPU local usa ampliação de 2×. Escolha JPG ou PNG e decida se quer guardar também o original. No modo PC, a opção **Receber páginas enquanto o PC processa** permite receber os resultados à medida que ficam prontos. |
| Zoom dos Balões | Use o botão de balão no leitor para ativar a ampliação e ajustar o zoom. Toque à direita para avançar e à esquerda para voltar. O **Recorte aprimorado com IA** é beta. Para ler offline sem reanalisar, prepare o zoom pelo menu do capítulo já baixado. |
| Exportação para e-readers | Exporte capítulos originais ou aprimorados com perfis para aparelhos como Bigme, BOOX, Kobo, Kindle, PocketBook e XTEink. O perfil define os formatos e ajustes disponíveis. Você também pode salvar em uma pasta escolhida no Android. |

## Créditos

- **Tachiyomi e Mihon** — Javier Tomás, projeto de código aberto Mihon e seus colaboradores. O Grimório IA é um derivado independente do [Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3). [Colaboradores do Mihon](https://github.com/mihonapp/mihon/graphs/contributors)
- **Ampliação por IA e Companion** — recursos adaptados do [Mihon AI de Ranennder](https://github.com/Ranennder/Mihon-AI) e da [versão anterior do Grimório IA](https://github.com/MarildoScopell/Mihon-AI). A ampliação usa [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) e [NCNN](https://github.com/Tencent/ncnn).
- **Exportação para e-readers** — integração adaptada do [MihonNooir](https://github.com/toshio2011/mihon-nooir/tree/v1.0.22), de Toshio e colaboradores, com perfis baseados no [MangaPoint](https://github.com/W1seGit/MangaPoint).
- **Zoom dos Balões** — detecção com o [RF-DETR Medium treinado por forkger](https://huggingface.co/forkger/manga-panel-rfdetr). Recorte opcional com [MobileSAM exportado por Moonbox](https://huggingface.co/moonbox-dev/MobileSAM-ONNX) no Android e [SAM 2.1 da Meta exportado pela ONNX Community](https://huggingface.co/onnx-community/sam2.1-hiera-tiny-ONNX) no Companion.

## Licença

O código do projeto está sob a [licença Apache 2.0](./LICENSE). O código e os modelos de terceiros seguem suas respectivas licenças. O [aviso do MihonNooir](./app/src/main/assets/licenses/mihon-nooir.txt) acompanha a integração de exportação.

© 2015 Javier Tomás · © 2024 Mihon Open Source Project

O Grimório IA é um leitor. O projeto não hospeda obras e não tem vínculo com os provedores de conteúdo.

[Guia do Companion](./companion/reader-ai-server/README.md) · [Como contribuir](./CONTRIBUTING.md) · [Código de conduta](./CODE_OF_CONDUCT.md)
