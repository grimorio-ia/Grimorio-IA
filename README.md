<div align="center">
  <img src=".github/assets/grimorio-ia.png" alt="Mascote do Grimório IA, um gato com chapéu de mago lendo um livro" width="152">
  <h1>Grimório IA</h1>
  <p>Um leitor Android de código aberto para mangás, HQs e webtoons.</p>
  <p><a href="https://github.com/grimorio-ia/Grimorio-IA/releases/latest"><strong>Baixar para Android</strong></a> · <a href="#recursos">Recursos</a> · <a href="#créditos">Créditos</a></p>
</div>

O Grimório IA nasceu do Mihon e acrescenta ferramentas para quem lê no celular ou leva os quadrinhos para um e-reader. Dá para ampliar as páginas com IA, acompanhar diálogos balão por balão e enviar capítulos baixados para outro aparelho pela rede Wi-Fi.

## Recursos

- **Biblioteca e leitura offline.** Organize suas séries em categorias, escolha a direção de leitura e abra arquivos locais ou capítulos já baixados.
- **Ampliação por IA.** Aprimore a imagem enquanto lê com a GPU do celular ou do computador. Também dá para salvar capítulos aprimorados em CBZ, com páginas em JPG ou PNG, e guardar os originais.
- **Zoom dos Balões.** Amplie o diálogo na própria página, toque à direita para avançar e à esquerda para voltar. O recorte por IA está em beta. Em capítulos baixados, é possível preparar o zoom antes para ler offline.
- **Exportação para e-readers.** Exporte capítulos originais ou aprimorados mantendo a resolução das páginas ou ajustando-as para aparelhos Bigme, BOOX, Kobo, Kindle, PocketBook e XTEink. A exportação oferece níveis opcionais de nitidez.
- **Envio por Wi-Fi.** Envie capítulos, PDFs, fotos e outros arquivos entre aparelhos na mesma rede. Quem recebe pode escolher uma pasta ou importar os capítulos para a fonte local do app.

## Instalação e atualizações

- **Android** — baixe o APK da versão estável para aparelhos ARM64 com Android 8 ou superior. [Baixar o app](https://github.com/grimorio-ia/Grimorio-IA/releases/latest)
- **Windows** — o Companion permite usar a GPU do PC. Com o celular e o computador na mesma rede Wi-Fi, abra o Companion e selecione **PC remoto** no menu **IA** do leitor. [Baixar o Companion](https://github.com/grimorio-ia/Grimorio-IA/releases/download/v1.0.5/MihonAiCompanion-v1.0.0-windows.exe) · [Guia do Companion](./companion/reader-ai-server/README.md)

A partir da versão 1.0.5, é possível baixar atualizações pelo próprio app em **Mais → Configurações → Sobre**. O canal **Estável** recebe as versões finais. O **Nightly** é para quem quer experimentar as versões de teste. Ao voltar para o Estável, o Android instala a próxima versão estável que for mais recente que a versão instalada.

## Créditos

O Grimório IA é um projeto independente que parte do trabalho de Javier Tomás no Tachiyomi e da comunidade do Mihon. [Mihon 0.21.3](https://github.com/mihonapp/mihon/releases/tag/v0.21.3) · [Contribuidores do Mihon](https://github.com/mihonapp/mihon/graphs/contributors)

- A ampliação por IA e o Companion aproveitam o trabalho de Ranennder no Mihon AI e de versões anteriores do Grimório IA. O processamento usa Real-ESRGAN e NCNN. [Mihon AI](https://github.com/Ranennder/Mihon-AI) · [Versão anterior do Grimório IA](https://github.com/MarildoScopell/Mihon-AI) · [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) · [NCNN](https://github.com/Tencent/ncnn)
- A exportação para e-readers foi adaptada do MihonNooir, de Toshio e colaboradores, e inclui perfis baseados no MangaPoint. [MihonNooir](https://github.com/toshio2011/mihon-nooir/tree/v1.0.22) · [MangaPoint](https://github.com/W1seGit/MangaPoint) · [Licenças da integração de exportação](./app/src/main/assets/licenses/mihon-nooir.txt)
- O Zoom dos Balões usa o RF-DETR Medium treinado por forkger. O recorte opcional usa MobileSAM no Android e SAM 2.1 no Companion. [RF-DETR](https://huggingface.co/forkger/manga-panel-rfdetr) · [MobileSAM exportado por Moonbox](https://huggingface.co/moonbox-dev/MobileSAM-ONNX) · [SAM 2.1 da Meta exportado pela ONNX Community](https://huggingface.co/onnx-community/sam2.1-hiera-tiny-ONNX)

## Licença

O Grimório IA é distribuído sob a licença Apache 2.0. Consulte os projetos nos créditos para ver as licenças dos modelos e componentes que o app utiliza. [Licença Apache 2.0](./LICENSE)

© 2015 Javier Tomás · © 2024 Mihon Open Source Project

[Como contribuir](./CONTRIBUTING.md) · [Código de conduta](./CODE_OF_CONDUCT.md)
