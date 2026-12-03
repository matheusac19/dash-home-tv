# Fase 2 — Home de verdade

Aparelho de referência: Mi TV Stick 4K (2 GB de RAM). O CI continua com um emulador de 1 GB como teste de estresse.

## 0. Pico de memória da importação
Antes das funcionalidades, o pico da importação grande foi medido por etapa. Os números estão em [LISTA-GRANDE.md](LISTA-GRANDE.md).
- O pico só aparecia com o app recém-aberto (de 150 a 434 MB, no 1º segundo e meio). Com o app já aberto, ~90 MB.
- O banco quase não pesa.
- **Correção:** coleta de lixo pedida a cada 4 000 entradas durante a importação. Na 1ª rodada, o pico com o app recém-aberto caiu para 92 MB.
- O aviso do CI fica em 200 MB, para pegar regressão.
- Se o Stick ainda mostrar pico alto, o próximo passo é um *baseline profile*, que compila antes o código da leitura.

## 1. Tela
- **Três fileiras com altura fixa:** ações, categorias e canais. Antes as fileiras mediam a altura pelo conteúdo, e a de canais não aparecia nas fotos do celular.
- **Seleção no começo:** o cartão selecionado fica alinhado no começo da fileira, não no meio, para não sobrar pedaço de cartão cortado à esquerda.
- **↑/↓ fixos entre as fileiras:** ações ⇄ categorias ⇄ canais, sem depender da posição na tela.
- **Modo toque:** em celular e emulador, o 1º aperto do controle tira o app do modo toque. O Android consome essa tecla e punha o foco na fileira de ações. Agora o foco volta para a fileira onde estava. Uma TV sem tela de toque não começa nesse modo.
- **Linha de ações:** "Atualizar lista" e "Trocar de lista" saíram do fim das categorias para uma linha acima delas, com ↑. O controle do Mi Stick não tem tecla de menu.
- **Painel de diagnóstico:** menor, para não cobrir as fileiras. Só aparece nas builds de medição.

## 2. Logos
O carregador fica em `core:ui/LogoLoader`, sem biblioteca nova.
- **Download:** OkHttp do app, cache em disco próprio de 20 MB, guardado por uma semana mesmo se o servidor não mandar cabeçalho de cache.
- **Tamanho:** arquivos acima de 1 MB são recusados. A imagem é decodificada já reduzida ao espaço da logo no cartão, nunca inteira.
- **Memória:** cache de 6 MB. É liberado quando o sistema pede memória ou o app vai para segundo plano; as logos voltam do disco.
- **Falhas:** URL que falhou não é tentada de novo na sessão. Sem logo, o cartão mostra só o nome, em até 2 linhas.
- **Privacidade:** nenhuma URL de logo vai para log.

## 3. Paginação
- **Consulta leve:** a fileira de canais lê só id, nome, número, logo, posição e se é favorito.
- **Páginas por chave:** blocos de 200 (`position > última`), o próximo pedido quando a seleção chega a 30 do fim. É rápido em qualquer ponto da categoria.
- **Canal atual:** a 1ª página já chega até o canal que está tocando.
- **Sem teto:** o limite antigo de 2 000 canais por fileira saiu.

## 4. Favoritos e recentes
- **Banco v4:** tabelas `favorite` e `recent`, com **migração de verdade** da v3. A partir de agora o banco guarda dados do usuário, e só as versões 1 e 2 (que eram só cache) ainda são recriadas.
- **Atualizar lista:** mantém favoritos e recentes. O id do canal é estável. Um favorito cujo canal sumiu da lista fica guardado e volta se o canal voltar.
- **Trocar de lista:** apaga favoritos e recentes, por decisão do usuário. Os ids da próxima lista são outros.
- **Categoria "★ Favoritos":** aparece com o 1º favorito e some com o último. **Segurar OK** num canal marca ou desmarca, com ★ no cartão e uma mensagem.
- **Categoria "Recentes":** os últimos 20 canais tocados.
- **Troca de canal:** com ↑/↓ ou CH+/CH-, um canal aberto pelos Favoritos troca entre os favoritos. Nos outros casos, dentro da categoria do próprio canal.

## Testes
**Unitários (CI)**
- `LiveDaoTest` (Robolectric): páginas, contagem até o canal atual, favoritos (ordem, ★, sobrevivem à atualização, somem e voltam com o canal), "Trocar de lista", recentes (20, mais novo primeiro), troca entre favoritos e migração 3→4.
- `LogoLoaderTest`: redução da imagem, tamanho final e teto da lista de falhas.

**Smoke (emulador)**
- **Fileiras:** pela hierarquia de telas (`ci/ui_check.py`), as três precisam estar dentro da tela e com cartões.
- **Favorito:** segurar OK num canal precisa registrar `favorito canal=... agora=true`.
- **Logo:** a do canal de teste é baixada uma única vez.
- **Por enquanto são avisos, não erros:** viram erro depois de uma rodada verde, para separar defeito do app de limitação das ferramentas do emulador.

**No Stick**
- Importar a lista grande (agora com logos) e rolar uma categoria inteira.
- Favoritar, trocar de canal pelos favoritos, conferir os Recentes.
- Foto do painel de memória com logos na tela.

## Fora desta fase
Guia de programação (EPG), filmes e séries, busca e troca de canal pelo número.
