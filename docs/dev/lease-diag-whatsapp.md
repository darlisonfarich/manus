# Diagnóstico do VirtualDisplay Lease — WhatsApp único, uso alternado

Objetivo do dono: **um único WhatsApp principal, sem clone**. Quando ele manda, o agente usa na
tela virtual e devolve; os dois nunca usam ao mesmo tempo. Desenho do Gemini ("empréstimo da
task") revisado pelo ChatGPT em 2026-12-11: plausível, **não comprovado no HyperOS**; o
bloqueador pode ser permissão de sistema e os tempos citados são estimativas.

Este diagnóstico existe para provar ou derrubar a ideia **neste POCO**, nesta ordem, parando no
primeiro bloqueador. Ele **nunca envia mensagem**: o Teste C só abre a conversa e volta.

## O que já existe no Manus (não reinventar)

- Ajudante como shell (uid 2000) com tela virtual própria (`helper_owned`), tentando flags
  confiáveis e caindo para sem-confiável quando o shell não tem `ADD_TRUSTED_DISPLAY`
  (`ShellService.createDisplay`, `displayTrusted` — build 68).
- `moveTask` = `IActivityTaskManager.moveRootTaskToDisplay` com fallback `am display move-stack`
  (verificado manualmente no Android 14, ida e volta).
- Devolução escondida para trás da tela principal (`finishDisplay`/`keepBehind`: esconder →
  mover → reorder → desesconder) e retomada da task guardada (`resumeKept`).
- Porta "dono usando na tela principal" (`MainScreenClaim`, `visibleOnMainScreen`) e detecção de
  fuga da janela do agente (`WindowEscape`, build 67 — a fuga era da tela **não confiável** do
  app, `app_owned`, quando o próprio WhatsApp abre a tela seguinte).

Ou seja: as peças do lease já estão no produto. O que falta é a prova no HyperOS do POCO com a
task **existente do WhatsApp principal**.

## Roteiro A→B→C→D

| Teste | Pergunta | Como |
|---|---|---|
| A — permissões | O shell tem `INTERNAL_SYSTEM_WINDOW`, `ADD_TRUSTED_DISPLAY`, `REAL_GET_TASKS`, `MANAGE_ACTIVITY_TASKS`? A tela do agente saiu confiável? | `cmd package check-permission … com.android.shell`, `displayTrusted` |
| B — migração | A task existente do `com.whatsapp` move para a tela do agente **e permanece**? | `moveTask`/`am display move-stack`, espera, relê taskId/displayId/topo |
| C — deep link | `whatsapp://send` vs `https://wa.me/` abrem a conversa na tela do agente sem mexer no topo da principal? | `startView`/`am start --display … -p com.whatsapp`, BACK depois |
| D — devolução | Volta sem piscar na frente do dono, topo da principal intacto, task viva para a próxima abertura manual? | mover de volta ou `finishDisplay(keep)`, relê topo e existência |

Medição com `SystemClock.elapsedRealtimeNanos()` (núcleo) / relógio monotônico do script,
repetições separadas por condição — **aquecido** (task dormindo), **processo encerrado**
(sem task: o lease não se aplica, abrir a frio é o caminho normal) e **previamente aberto**
(WhatsApp aberto, dono fora dele) — com p50/p95 por etapa. Não misturar condições.

Segurança: dono usando o WhatsApp na tela principal ⇒ aborta sem tocar. Toda saída tenta
devolver a task. Abrir conversa pode marcar mensagens como lidas e mostrar "online": por isso o
número do Teste C é opcional (sem ele, C é pulado) e o recomendado é o número do próprio dono.

## Como rodar

### Hoje, sem rebuild (adb, mesma identidade shell do ajudante)

```sh
bash tools/lease-diag/lease-diag.sh                 # só Teste A + lista as telas
bash tools/lease-diag/lease-diag.sh --display <id-da-tela-do-agente> --reps 5
bash tools/lease-diag/lease-diag.sh --display <id> --phone 55DDDNUMERO --reps 5   # inclui Teste C
bash tools/lease-diag/lease-diag.sh --dry-run --display <id>                        # só imprime
```

Pré-condição: WhatsApp aberto uma vez e dono fora dele (task dormindo), tela do agente criada
pelo Manus. O id da tela aparece no Teste A (`dumpsys display`, procure `mika-agent`).

### Dentro do app (núcleo + adaptador, sem AIDL novo)

`LeaseDiag.kt` é o núcleo puro (estatísticas, veredito, roteiro contra a interface
`LeaseShell`); `LeaseDiagShell.kt` adapta o `IMikaShell` existente:

```kotlin
val report = shell.leaseDiag(displayId, phone = null, repetitions = 5)
Log.i("LeaseDiag", report.render())
```

Falta só o gatilho de produto (self-check ou comando do link) — decisão separada, fora deste
diagnóstico. Testes JVM: `LeaseDiagTest` (roteiro completo contra ajudante falso, aborto com o
dono usando, fuga reportada, C pulado sem número, devolução pelo `finishDisplay`).

## Leitura do resultado

- `BLOCKED_B`: a task não fica na tela do agente (fuga ou movimento recusado) — lease inviável
  como desenhado neste HyperOS; próximo passo é investigar qual restrição barrou (permissão do
  Teste A, tela não confiável, `MiuiActivityStarter`), não otimizar latência.
- `BLOCKED_D`: devolução perturba a tela do dono ou mata a task — inviável sem a devolução
  escondida do `finishDisplay` provada.
- `LEASE_PARTIAL`: migração + devolução provadas; deep link não (pulado ou falhou).
- `LEASE_PLAUSIBLE`: A–D provados **neste aparelho**. Produção ainda exige: porta dono-usando
  sempre ligada, política de confirmação de leitura/"online", e o que fazer quando o dono abre
  o WhatsApp no meio do empréstimo.

Tempos de qualquer rodada são medição daquela rodada — não viram meta nem promessa sem p50/p95
por condição, como manda a revisão.
