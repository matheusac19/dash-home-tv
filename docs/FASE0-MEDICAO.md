# Fase 0 — Como compilar e medir

## O que a Fase 0 entrega
- Projeto multi-módulo: `:app`, `:core:player`, `:core:ui`, `:core:security`.
- Uma tela: vídeo em tela cheia (`SurfaceView` + ExoPlayer único) com uma fileira de 30 cards por cima.
- Painel de memória (`MemoryProbe`) nas builds `debug` e `medicao`, no canto superior direito, atualizado a cada 5 s. Mostra o mesmo resumo do `dumpsys meminfo`, então dá para medir **sem adb**, por foto da tela.
- `UrlRedactor` com testes: os logs **do próprio app** não mostram URL completa. O log interno do Media3 ainda não passa pelo redator; isso fica para a Fase 1, antes de entrarem credenciais Xtream.
- Perfil de buffer: "memória apertada" = `isLowRamDevice` **ou** RAM total ≤ 1,5 GB, porque muitos boxes de 1 GB não ligam a flag `low_ram`.

## Compilar (GitHub Actions)
Esta máquina não tem JDK nem Android SDK, então o build roda no GitHub:
1. `git push` na branch `main` dispara o workflow [`.github/workflows/build.yml`](../.github/workflows/build.yml). Também dá para rodar manualmente em *Actions → Build Android → Run workflow*.
2. O workflow roda os testes do `UrlRedactor`, gera o APK `medicao` e depois roda o lint.
3. Ao terminar, o APK fica em *Actions →* (execução) *→ Artifacts → `dashhome-medicao-N`* (um `.zip` com o `.apk` dentro, guardado por 14 dias).
4. Se algo falhar, o log do passo mostra o erro, e os relatórios de teste e de lint ficam em `relatorios-N`.

O primeiro build também confirma o `minSdk 24`: se alguma biblioteca exigir mais, o manifest merger falha e mostra qual.

## Instalar no box (sem adb)
O APK é assinado com a chave de debug, então instala direto, mas o box precisa permitir **fontes desconhecidas** (em *Configurações → Segurança* ou na permissão "Instalar apps desconhecidos" do app usado para abrir o arquivo).
- **Pendrive:** extraia o `.apk` do `.zip`, copie para o pendrive e abra num gerenciador de arquivos do box.
- **Download na TV:** o link do artifact exige login no GitHub, o que é chato no controle remoto. Se preferir baixar direto na TV, dá para publicar o APK como *Release* (ajuste futuro no workflow).

## Stream de teste
Por padrão o app toca um stream público de teste (HLS, Big Buck Bunny). Para medir com um stream ao vivo típico das suas fontes (TS ou HLS 1080p), defina `spike.streamUrl` em `local.properties` **numa máquina com build local**. No CI, isso exigiria guardar a URL como *secret* do repositório. Não coloque URLs com credenciais no código. Para a Fase 0, o stream de teste basta como linha de base.

## Protocolo de medição (por foto)
Antes de cada foto, espere o painel atualizar (5 s) e enquadre o painel inteiro.

1. Anote o modelo do box e a versão do Android (*Configurações → Sobre*).
2. Abra o app e deixe o vídeo tocar **2 minutos** (o painel mostra `t=` desde a abertura).
3. Navegue pela fileira: 30 vezes para a direita e 30 para a esquerda.
4. **Foto A:** tocando, com a fileira visível.
5. Aperte Voltar (esconde a fileira) e espere 30 s. **Foto B:** tocando, sem fileira.
6. Para o **cenário C** (segundo plano), aperte Home, espere 30 s e volte ao app: a **primeira** atualização do painel ao voltar, antes de o vídeo encher o buffer, é a mais próxima do consumo em segundo plano. **Foto C** logo ao reabrir. *(É uma aproximação: o painel só roda com o app aberto.)*
7. Repare também no **pico** de PSS, que acumula desde a abertura.

## Resultados (preencher a partir das fotos)

| Cenário | PSS | Pico PSS | Java | Nativo | Código | Gráficos | Livre no sistema |
|---|---|---|---|---|---|---|---|
| A — tocando + fileira | | | | | | | |
| B — tocando, sem fileira | | | | | | | |
| C — logo ao reabrir | | | | | | | |

`memoryClass` = ___ MB · `lowRam` = ___ · RAM total = ___ MB · memória apertada = ___ · modelo = ___ · Android = ___

## Medições já feitas

### Celular (02/12/2026) — referência, NÃO é o aparelho-alvo
RAM total 11312 MB · `memoryClass` 256 MB · `lowRam` false · memória apertada **false** (perfil de buffer normal: 20 s / 12 MB) · tela 2712×1220 · stream de teste HLS 1080p.

| Momento | PSS | Pico | Java | Nativo | Código | Gráficos |
|---|---|---|---|---|---|---|
| t=0:15, com fileira | 87 | 90 | 5 | 11 | 10 | 37 |
| t=2:52, com fileira, após navegar até o canal 26 | 105 | 105 | 15 | 9 | 6 | 48 |
| t=3:22, sem fileira | 105 | 106 | 16 | 9 | 5 | 48 |

Leitura:
- A fileira de cards não custa memória mensurável (105 MB com e sem).
- Java 5 → 16 MB é o buffer do ExoPlayer (fica no heap Java), dentro do teto de 12 MB do perfil normal. No perfil "memória apertada" o teto é 6 MB.
- Gráficos (48 MB) é o maior item e escala com a resolução da tela: cada buffer de UI em 2712×1220 tem ~13 MB, contra ~8 MB em 1080p e ~3,7 MB em 720p (estimativa por cálculo, a confirmar no box).
- O pico estabiliza em ~106 MB: sem sinal de vazamento em 3 minutos.

### Emulador do CI (API 29, software) — só para detectar crash
PSS ~34 MB, Gráficos 0 (o emulador não contabiliza). Não serve para orçamento.

## Orçamento de memória (PROVISÓRIO até a medição no box)
| Item | Teto provisório | Origem |
|---|---|---|
| PSS total, live + Home, no box de 1 GB | **≤ 110 MB** | Celular mediu 105 MB com buffer e tela maiores; no box os dois diminuem |
| Heap Java | ≤ 32 MB | Buffer do live (6 MB) + UI + Room + cache de imagens |
| Cache de imagens em memória (Coil, Fase 2) | ≤ 8 MB | `RGB_565` com memória apertada |

Confirmar no box: o PSS do cenário A tem que ficar abaixo do teto, e a "memória livre no sistema" não pode ficar perto de zero durante a reprodução. Se ficar, o teto baixa.

## Como sai o orçamento de memória
Com a tabela preenchida, definimos juntos:
- **Orçamento da Home final** (Fase 2) = PSS do cenário A + uma folga para imagens e banco, decidida a partir do `memoryClass` e da memória livre no sistema.
- Se o cenário A já estiver alto para o aparelho, os primeiros ajustes são o buffer do live (`LoadControlProfiles`) e o tamanho dos cards.
- Se a memória livre do sistema ficar muito baixa durante a reprodução, o Android pode matar o app em segundo plano; isso entra no orçamento.

## Com adb (opcional, se um dia houver um PC com platform-tools)
```bash
adb shell dumpsys meminfo com.dashhome.tv     # resumo completo
adb logcat -d -s DashSpike DashPlayer          # linhas da sonda e do player
```
