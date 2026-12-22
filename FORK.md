# FORK.md — Manus (fork do Mika)

Este repositório é o fork **Manus** do upstream [wangzan101/Mika](https://github.com/wangzan101/Mika).
A base desta branch (`feat/migracao-upstream`) é o upstream em `25f8fe1`; o diff do fork
deve ficar mínimo e justificado para a próxima sincronização com o upstream ser barata.

## Identidade intocável (nunca renomear/mudar sem decisão explícita do dono)

Estes valores são a identidade instalada do Manus no aparelho e nos dados do usuário.
Mudar qualquer um quebra atualização por cima, pareamento ou dados salvos:

| Item | Valor |
|---|---|
| `applicationId` | `com.darlisonfarich.musemanus` |
| Pacotes de código-fonte | `com.wangzan101.mika` (mantidos do upstream de propósito — renomear não muda a identidade instalada e só gera conflito em todo merge) |
| Block Store (pareamento Gadget Link) | `muse_manus_gadget_link_v1` |
| Helper no aparelho | `/data/local/tmp/muse-manus` |
| Secrets de assinatura (CI) | `MUSE_MANUS_KEYSTORE_B64`, `MUSE_MANUS_KEYSTORE_PASSWORD`, `MUSE_MANUS_KEY_ALIAS`, `MUSE_MANUS_KEY_PASSWORD` (env de build: `MUSE_MANUS_KEYSTORE_FILE` + as três acima) |
| Artefatos de CI | `muse-manus-debug-apk`, `muse-manus-unsigned-universal`, `muse-manus-project-signed-release-apk` |
| Releases / update check | `darlisonfarich/manus` (GitHub Releases) |
| Nome exibido | `Manus` (debug lado a lado: `Manus Dev`) |

## Regras do fork

- **Assinatura:** release só é assinado com a chave do projeto quando os secrets
  `MUSE_MANUS_*` estão presentes (CI fora de PR). Sem secrets, o release sai
  `*-unsigned.apk` e o fluxo debug continua — PR de fork nunca recebe a chave.
- **versionCode:** padrão 97 no `app/build.gradle.kts`, sobrescrevível com
  `-PmuseManusVersionCode=<n>` apenas para `>= 97` (build recusa menor; a única
  exceção é o 96 sintético do check de update do CI, com
  `-PmuseManusUpdateCheckOlder=true`). `versionName` deriva do código (`0.1.<n>`).
  Quem publica incrementa o código a cada release; nunca reusar código já instalado.
- **Certificado pinado:** o check de compatibilidade de update exige o SHA-256
  `2606cffcbb001a8d63b0f64eaad713cc4f537ec6389de8cdd0a921838822f855` e
  `applicationId com.darlisonfarich.musemanus` nos dois APKs — chave errada nos
  secrets reprova no CI, não na instalação.
- **Backup:** `allowBackup=false` (como o fork era; decisão de privacidade do dono).
  Conversa/memória/pareamento não vão para backup/migração em claro.
- **Assinatura upstream desativada:** `signReleaseApks`/`mikaRelease*` removidos;
  se as propriedades aparecerem, o build falha alto. Só assina a chave do projeto
  (`MUSE_MANUS_*`, CI fora de PR e só no repo do fork).
- **AIDL do helper — faixa reservada 71–88:** as transações próprias do fork
  (renumeradas das antigas 51–68, que colidem com o upstream) vivem em **71–88**,
  faixa reservada do fork: merge com upstream nunca pode reusar/renumerar esses
  números nem ressuscitar número aposentado. **Handshake obrigatório antes do
  host:** antes de qualquer chamada ao helper residente, o app novo tem que provar
  o dialeto/protocolo do helper usando só transações idênticas nos dois dialetos;
  helper incompatível (velho sobrevivendo ao update por cima, ou novo num rollback)
  é recusado e substituído — nunca "falar mesmo assim" chamando 51–70, e se a
  troca falhar o comportamento é fail-closed (recusar o que depende do helper),
  nunca degradar chamando transação ambígua. Nenhum host/stream entra antes desse
  handshake provado nos dois sentidos (app novo × helper velho e o inverso).
- **Upstream primeiro:** correções genéricas vão para o upstream quando possível;
  aqui só fica o que é identidade Manus ou funcionalidade do fork (Gadget Link etc.).
- **Não renomear** pacotes, classes ou arquivos do upstream só por branding —
  cada rename é conflito futuro. Branding fica em `applicationId`, `app_name`,
  links de release e artefatos.
