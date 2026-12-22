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
- **versionCode:** padrão no `app/build.gradle.kts`, sobrescrevível com
  `-PmuseManusVersionCode=<n>` (o CI usa isso no check de compatibilidade de update).
  Nunca publicar versionCode menor ou igual ao já instalado.
- **Upstream primeiro:** correções genéricas vão para o upstream quando possível;
  aqui só fica o que é identidade Manus ou funcionalidade do fork (Gadget Link etc.).
- **Não renomear** pacotes, classes ou arquivos do upstream só por branding —
  cada rename é conflito futuro. Branding fica em `applicationId`, `app_name`,
  links de release e artefatos.
