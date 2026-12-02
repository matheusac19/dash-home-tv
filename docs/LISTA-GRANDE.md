# Lista grande de teste (sem conteúdo de terceiros)

Para medir a importação com milhares de canais sem depender de uma lista real, o repositório traz um gerador e duas listas compactadas. Tudo é inventado: nomes como "Canal 00001", logos e guia em domínio `.invalid` (que não existe, de propósito) e endereços ao vivo que apontam só para os 3 streams públicos de teste (Mux e Apple).

## Arquivos
| Arquivo | O que é |
|---|---|
| `ci/gerar_listas.py` | Gera a lista grande e compacta arquivos. Saída sempre igual para os mesmos parâmetros. |
| `ci/lista-grande.m3u.gz` | 20 000 canais + 10 000 filmes/séries (390 KB compactado, 7,8 MB descompactado). |
| `ci/lista-teste.m3u.gz` | A lista pequena de teste, compactada (para testar `.gz` rápido). |
| `ci/check_listas.sh` | No CI, confere se os `.gz` batem com o gerador e com a lista pequena. |

## O que a lista grande tem
- 20 000 canais em 200 grupos ("Grupo 001" a "Grupo 200"), 100 por grupo.
- De 4 em 4 canais há 3 versões (FHD, HD, SD) que o app junta num canal só. São 30 000 entradas ao vivo para 20 000 canais.
- 10 000 entradas de filmes e séries, misturadas pela lista. O app as conta e ignora, então o aviso deve dizer **10 000 filmes/séries**.
- Todos os canais tocam (cada um aponta para um dos 3 streams de teste). A cada 50 canais há um com cabeçalhos no estilo Kodi.
- Alguns canais têm vírgula dentro de um atributo, para exercitar o leitor.

## Como testar no celular ou no box
1. Instale o APK `dashhome-medicao-N` da execução mais recente (aba *Actions*).
2. Na tela de entrada, cole o link e deixe usuário e senha em branco:
   `https://raw.githubusercontent.com/matheusac19/dash-home-tv/main/ci/lista-grande.m3u.gz`
   Para a lista pequena compactada, troque o final por `lista-teste.m3u.gz`.
3. Espere terminar. Na tela principal, o painel de memória (canto superior direito) ganha uma linha:
   `Importação: 20000 canais em X s`
   `Pico na importação: PSS Y MB (Java a · Nativo b)`
   O pico é a maior leitura durante a importação; o PSS do topo do painel é o valor de agora.
4. Tire uma foto do painel. O tempo e o pico (com a divisão entre Java e nativo) são o que queremos medir.
   Tire outra uns 2 minutos depois, sem mexer: a memória do pico deve ser devolvida (o Nativo cai).
5. Troque de canal algumas vezes e tire outra foto, para ver o PSS com o vídeo tocando.

Em celular ou box com seletor de arquivos, também dá para baixar o `.gz` e usar "Escolher arquivo".

## Metas
- Sem crash e sem travar a tela durante a importação.
- Pico de PSS dentro do orçamento provisório de 110 MB.
- Tempo de importação: ainda sem meta. O emulador do CI é bem mais rápido que um box, então o número real vem do box e a meta sai dele.

## No CI
O smoke test importa a lista grande (servida compactada pelo runner) e confere:
- 20 000 canais e 10 000 filmes/séries contados;
- importação em até 120 s (aviso acima de 40 s);
- app vivo e sem crash depois, com um canal abrindo;
- aviso se o pico de PSS passar de 110 MB.

Os números saem como anotações na página do build ("Smoke: lista grande"). A medição só existe nas builds de diagnóstico (`medicao` e `debug`).

## Atualizando
Se mudar o gerador ou `ci/lista-teste.m3u`, o CI avisa que os `.gz` estão desatualizados. Para regerar:
```
python3 ci/gerar_listas.py grande 20000 ci/lista-grande.m3u.gz --vod 10000 --gz
python3 ci/gerar_listas.py gz ci/lista-teste.m3u ci/lista-teste.m3u.gz
```
