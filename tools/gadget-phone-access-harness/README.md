# Harness JVM do GadgetPhoneAccess

Prova executável, em JVM e sem Gradle, da lógica de produção dos interruptores do
Gadget Link (`GadgetPhoneAccessCore` + o objeto `GadgetPhoneAccess`), nos cenários
que a 2ª revisão (REVISAO-MAUSBOT, 2026-11-29) executou contra a versão anterior —
onde os cenários A, B e E **falhavam**.

## Como rodar

```bash
tools/gadget-phone-access-harness/run.sh            # repo = a raiz deste clone
tools/gadget-phone-access-harness/run.sh <repo> <out>
```

Usa a receita da casa (kotlinc 2.1.20 embeddable do cache do Gradle + JDK 17 em
`~/workspace/tools/jdk17`). Sai com código 1 se qualquer cenário falhar.

## O que roda

Nada aqui é modelo reescrito: o `run.sh` compila os arquivos de produção
`app/src/main/java/com/wangzan101/mika/gadget/GadgetPhoneAccessCore.kt` e
`GadgetPhoneAccess.kt` contra os stubs mínimos de Android (`stubs/`, com a
semântica documentada do SharedPreferences: `commit()` atualiza a memória e
devolve `false` se o disco falhar) e roda o `Main.kt`:

| Cenário | O que prova |
|---|---|
| A | Instalação limpa com MCP on/on **não** semeia: nasce `false/false` e o MCP nem é consultado (B1) |
| A2 | Atualização com MCP on/on semeia `true/true` e desacopla (mudar o MCP depois não anda a pref) |
| B | Migração falhando → dono toca Desativar (valor + marcador no mesmo commit) → MCP volta on/on e **não religa** (B2) |
| C | Desativar→Ativar mantém a escrita armada (D4, comportamento atual; R1 é decisão pendente do dono) |
| D | Migração quebrada: leituras seguem falha-fechado (o custo de repetição é o R5, fora do escopo) |
| E | Disco falha no commit da semeadura → marcador não persiste → após reinício, instalação nova **não** semeia do MCP atual (R4+B1) |
| R4-setter | Com o disco falhando, o setter devolve `false` — a UI não mostra toast de sucesso |
| S1–S3 | Os mesmos caminhos pelo **objeto** de produção, com a evidência de atualização vinda do PackageManager stubado |

Limite conhecido: os stubs imitam o SharedPreferences documentado; um teste
instrumentado no aparelho confirmaria B/E com o SharedPreferences real. Num
update com falha de disco **durante** a semeadura, a semeadura roda de novo no
próximo processo e copia o MCP daquele momento (é a semântica de "tentar de
novo" do desenho §3.2); na instalação nova, a nova tentativa grava `false/false`
sem consultar o MCP, então o cenário E está fechado nos dois mundos.
