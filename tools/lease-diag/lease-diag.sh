#!/usr/bin/env bash
# Diagnóstico executável do VirtualDisplay Lease (WhatsApp único, uso alternado) via adb.
# Mesmo roteiro A→B→C→D do núcleo em app/.../shell/LeaseDiag.kt, sem enviar mensagem real.
#
# Uso:
#   tools/lease-diag/lease-diag.sh [--display N] [--package com.whatsapp] [--phone 55...]
#                                  [--reps 3] [--settle-ms 1000] [--dry-run]
#
# --display é a tela virtual do agente já criada pelo Manus (veja no diagnóstico do app /
# `adb shell dumpsys display | grep -i mika`). Sem --display, roda só o Teste A e lista as telas.
# --phone é opcional: sem ele o Teste C é pulado (abrir conversa pode marcar mensagens como
# lidas e mostrar "online"; use de preferência o número do próprio dono).
# --dry-run imprime os comandos sem executar nada no aparelho.
#
# Segurança: se o pacote estiver no topo visível da tela principal, aborta sem tocar.
# Toda saída tenta devolver a task para a tela principal.
set -u

DISPLAY_ID=""
PACKAGE="com.whatsapp"
PHONE=""
REPS=3
SETTLE_MS=1000
DRY_RUN=0
ADB="${ADB:-adb}"

while [ $# -gt 0 ]; do
  case "$1" in
    --display) DISPLAY_ID="$2"; shift 2 ;;
    --package) PACKAGE="$2"; shift 2 ;;
    --phone) PHONE="$2"; shift 2 ;;
    --reps) REPS="$2"; shift 2 ;;
    --settle-ms) SETTLE_MS="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    *) echo "argumento desconhecido: $1" >&2; exit 2 ;;
  esac
done

sh_() { # roda no aparelho (uid shell, o mesmo do ajudante); em dry-run só imprime
  if [ "$DRY_RUN" = 1 ]; then echo "+ adb shell $*" >&2; return 0; fi
  "$ADB" shell "$@"
}
now_ms() { date +%s%3N; }
sleep_ms() { sleep "$(awk "BEGIN{print $1/1000}")"; }

SAMPLES="$(mktemp)"
trap 'rm -f "$SAMPLES"' EXIT
sample() { echo "$1 $2" >> "$SAMPLES"; } # etapa ms

stats() { # p50/p95 nearest-rank por etapa
  sort "$SAMPLES" | awk '
    { v[$1]=v[$1]" "$2; n[$1]++ }
    END { for (s in n) { split(v[s],a," "); 
      # ordena simples (n pequeno)
      for(i=1;i<=n[s];i++) for(j=i+1;j<=n[s];j++) if(a[j]<a[i]){t=a[i];a[i]=a[j];a[j]=t}
      p50=a[int((50*n[s]+99)/100)]; p95=a[int((95*n[s]+99)/100)];
      printf "stats %s n=%d p50=%sms p95=%sms min=%sms max=%sms\n", s, n[s], p50, p95, a[1], a[n[s]] } }' | sort
}

echo "== Teste A — permissões do shell (uid 2000, mesma identidade do ajudante)"
sh_ id
for perm in INTERNAL_SYSTEM_WINDOW ADD_TRUSTED_DISPLAY REAL_GET_TASKS MANAGE_ACTIVITY_TASKS; do
  printf 'A permission %s=' "$perm"
  sh_ cmd package check-permission "android.permission.$perm" com.android.shell || echo "unknown"
done
echo "A displays (procure a tela do agente, ex. mika-agent):"
sh_ dumpsys display | grep -iE 'Display [0-9]+|mika|trusted' | head -30 || true

if [ -z "$DISPLAY_ID" ]; then
  echo "Sem --display: só o Teste A rodou. Passe a tela virtual do agente para B/C/D."
  exit 0
fi
case "$DISPLAY_ID" in 0|"") echo "display 0 é a tela do dono; recusado" >&2; exit 2 ;; esac

echo "== Estado inicial"
DUMP="$(sh_ dumpsys activity activities)"
TASK_ID="$(printf '%s\n' "$DUMP" | grep -i task | grep -F "$PACKAGE" | head -1 | sed -n 's/.*#\([0-9][0-9]*\).*/\1/p')"
MAIN_TOP="$(printf '%s\n' "$DUMP" | sed -n '/Display #0/,/Display #/p' | grep -oE '#[0-9]+' | head -1 | tr -d '#')"
echo "B taskId=${TASK_ID:-none} mainTopBefore=${MAIN_TOP:-unknown}"
if [ -z "$TASK_ID" ]; then
  echo "ABORT sem task existente de $PACKAGE (processo encerrado): lease de task morna não se aplica;"
  echo "abrir a frio é o caminho normal do Manus. Abra o WhatsApp uma vez, volte pra tela inicial e rode de novo."
  exit 0
fi
if [ "$TASK_ID" = "$MAIN_TOP" ]; then
  echo "ABORT dono usando $PACKAGE na tela principal agora; nada foi tocado (uso alternado)."
  exit 0
fi

return_task() { sh_ am display move-stack "$TASK_ID" 0 >/dev/null 2>&1 || true; }
trap 'return_task; rm -f "$SAMPLES"' EXIT

rep=1
while [ "$rep" -le "$REPS" ]; do
  echo "== Teste B — migração (rep $rep/$REPS)"
  t0=$(now_ms); sh_ am display move-stack "$TASK_ID" "$DISPLAY_ID"; rc=$?; t1=$(now_ms)
  sample B_move_to_agent $((t1-t0))
  sleep_ms "$SETTLE_MS"
  WHERE="$(sh_ dumpsys activity activities | grep -F "#$TASK_ID" | head -3)"
  echo "B rep=$rep move_rc=$rc taskLines:"; printf '%s\n' "$WHERE"
  echo "B confira: a task está no Display #$DISPLAY_ID e continua após ${SETTLE_MS}ms? (escape = voltou pro #0)"

  if [ "$rep" = 1 ] && [ -n "$PHONE" ]; then
    echo "== Teste C — deep link (só abre a conversa; nunca digita/envia)"
    for uri in "whatsapp://send?phone=$PHONE" "https://wa.me/$PHONE"; do
      t0=$(now_ms)
      sh_ am start --display "$DISPLAY_ID" -a android.intent.action.VIEW -d "$uri" -p "$PACKAGE"
      rc=$?; t1=$(now_ms); sample "C_$(echo "$uri" | cut -d: -f1)" $((t1-t0))
      sleep_ms "$SETTLE_MS"
      echo "C uri=$uri rc=$rc (confira: conversa na tela do agente? topo da principal intacto?)"
      sh_ input -d "$DISPLAY_ID" keyevent 4 || true # BACK, sem enviar nada
      sleep_ms $((SETTLE_MS/2))
    done
  elif [ "$rep" = 1 ]; then
    echo "C skipped (sem --phone; abrir conversa pode marcar mensagens como lidas)"
  fi

  echo "== Teste D — devolução (rep $rep/$REPS)"
  t0=$(now_ms); sh_ am display move-stack "$TASK_ID" 0; rc=$?; t1=$(now_ms)
  sample D_move_to_main $((t1-t0))
  sleep_ms "$SETTLE_MS"
  DUMP2="$(sh_ dumpsys activity activities)"
  MAIN_TOP2="$(printf '%s\n' "$DUMP2" | sed -n '/Display #0/,/Display #/p' | grep -oE '#[0-9]+' | head -1 | tr -d '#')"
  ALIVE="$(printf '%s\n' "$DUMP2" | grep -c "#$TASK_ID" || true)"
  echo "D rep=$rep move_rc=$rc mainTopAfter=${MAIN_TOP2:-unknown} intact=$([ "$MAIN_TOP2" = "$MAIN_TOP" ] && echo true || echo false) taskAliveLines=$ALIVE"
  rep=$((rep+1))
done

trap 'rm -f "$SAMPLES"' EXIT
stats
echo "verdict: julgue pelas linhas B/C/D acima — B fica na tela do agente? C abre sem mexer no topo"
echo "da principal? D devolve com topo intacto e task viva? Só então o lease é plausível neste POCO."
echo "Condições a repetir separadamente: aquecido (task dormindo), processo encerrado"
echo "(adb shell am force-stop $PACKAGE antes; o script aborta e registra), previamente aberto"
echo "(WhatsApp aberto e dono fora dele). Não misture os tempos entre condições."
