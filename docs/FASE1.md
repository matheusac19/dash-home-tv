# Fase 1 — Player + live via Xtream

## O que entrou
- **Login Xtream** (`LoginActivity`): servidor, usuário e senha. Também aceita colar o link M3U do Xtream (`get.php?username=…&password=…`) no campo Servidor; usuário e senha são lidos dele.
- **Credenciais cifradas** (`CredentialStore`): AES-256-GCM com chave no Android Keystore. Se o Keystore falhar, o app pede login de novo; nunca guarda em texto puro.
- **Sincronização em streaming** (`XtreamClient` + `LiveRepository`):
  - O JSON de `get_live_streams` é lido token a token.
  - Os canais são gravados em lotes de 500 numa tabela temporária e trocados de uma vez no fim, para a lista nunca aparecer pela metade.
  - Canais sem categoria (ou com categoria inexistente) vão para "Outros".
- **URLs de stream** montadas só na hora de tocar (`/live/usuario/senha/<id>.ts`). Elas não ficam no banco nem nos logs.
- **Recuperação de erros na reprodução:**
  - Atrás da janela ao vivo (HLS): volta ao ponto ao vivo na mesma fonte.
  - Erro depois que a fonte já mostrou vídeo (engasgo de rede): tenta a mesma fonte de novo após 1 s e 3 s.
  - Erro antes do 1º quadro: passa para a próxima fonte (`.ts` → `.m3u8`, respeitando os formatos permitidos pela conta). Só quando todas falham aparece "Canal indisponível".
  - A troca automática de decoder já vinha da Fase 0.
- **Tela principal:** vídeo em tela cheia + fileira de categorias (compacta) + fileira de canais da categoria em foco. "Atualizar lista" e "Sair da conta" ficam no fim da fileira de categorias.
- **Troca de canal:** com o overlay escondido, ↑/↓ e CH+/CH- trocam dentro da categoria (com volta ao início/fim). Ao abrir, o app retoma o último canal.
- **Logs:** o log interno do Media3 passa pelo `UrlRedactor`. Nas builds release, só avisos e erros.
- **Painel de diagnóstico** (debug/medicao): ganhou a linha "1º frame: N ms" da última troca de canal.

## Desvios em relação a [ARQUITETURA.md](ARQUITETURA.md)
- **`compileSdk 36`** (era 35): o Media3 1.11 exige. `targetSdk` continua 35 e `minSdk` continua 24, então os aparelhos suportados não mudam. Como o AGP 8.9 só foi testado até a API 35, `gradle.properties` tem `android.suppressUnsupportedCompileSdk=36`. Atualizar o AGP é uma tarefa separada.
- **SharedPreferences** em vez de DataStore para a conta cifrada e as preferências: é um blob pequeno e evita mais uma dependência. Trocar se aparecer necessidade.
- **Sem paginação ainda:** a fileira de canais carrega até 2000 canais da categoria (cerca de 200 bytes cada). Paginação vem na Fase 2, com a Home de verdade.
- **Sem logos ainda:** imagens (Coil) entram na Fase 2.

## Como testar
1. Baixe o APK `dashhome-medicao-N` da execução mais recente em *Actions*. Na primeira abertura aparece a tela de login.
2. Entre com a sua conta Xtream. A mensagem "Baixando canais… N" mostra o progresso.
3. A Home abre tocando o primeiro canal. Navegue pelas categorias: a fileira de canais acompanha o foco.
4. Esconda o overlay (Voltar) e use ↑/↓ para trocar de canal.

## Critérios de aceite (medir no box)
| Critério | Como medir | Meta |
|---|---|---|
| Tempo até o 1º frame | Linha "1º frame" no painel, em 10 trocas | anotar mediana e pior caso |
| Estabilidade da troca | 50 trocas seguidas com ↑/↓ | sem crash, sem tela preta presa |
| Memória | PSS no painel após 50 trocas | ≤ 110 MB (orçamento provisório) |
| Sincronização | Tempo e PSS de pico durante "Baixando canais" | sem crash; pico dentro do orçamento |
| Fallback | Um canal que falhe em `.ts` | toca via `.m3u8` ou mostra "Canal indisponível" |

O smoke test do CI cobre só o básico (abrir sem conta e tocar um stream de teste), porque não tem conta Xtream.
