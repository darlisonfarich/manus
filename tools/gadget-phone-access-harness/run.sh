#!/usr/bin/env bash
# Compila e roda o harness JVM do GadgetPhoneAccess (módulo app) sem Gradle (o daemon
# trava nesta VM) — mesma receita do gadgetlink-test.sh: kotlinc 2.1.20 embeddable +
# jars do cache, JDK 17 da casa.
#
# Compila o código de PRODUÇÃO (GadgetPhoneAccessCore.kt + GadgetPhoneAccess.kt)
# contra os stubs de Android deste diretório e exercita os cenários A/B/C/E da 2ª
# revisão (REVISAO-MAUSBOT) + a prova de commit do setter (R4). Sai != 0 se falhar.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=${1:-$(cd "$HERE/../.." && pwd)}
OUT=${2:-/tmp/gadget-phone-access-harness}
C=$HOME/.gradle/caches/modules-2/files-2.1
J=$HOME/workspace/tools/jdk17/bin
jar() { find "$C/$1" -name '*.jar' ! -name '*sources*' | head -1; }
COMP="$(jar org.jetbrains.kotlin/kotlin-compiler-embeddable/2.1.20):$(jar org.jetbrains.kotlin/kotlin-stdlib/2.1.20):$(jar org.jetbrains.kotlin/kotlin-script-runtime/2.1.20):$(jar org.jetbrains.kotlin/kotlin-daemon-embeddable/2.1.20):$(jar org.jetbrains.intellij.deps/trove4j/1.0.20200330):$(jar org.jetbrains/annotations/13.0):$(jar org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.8.0)"
STD=$(jar org.jetbrains.kotlin/kotlin-stdlib/2.1.20)
GADGET=$REPO/app/src/main/java/com/wangzan101/mika/gadget
rm -rf "$OUT"; mkdir -p "$OUT"
echo "== kotlinc produção + stubs + harness"
"$J/java" -Xmx1200m -cp "$COMP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -language-version 2.1 \
    -cp "$STD" -d "$OUT" \
    "$GADGET/GadgetPhoneAccessCore.kt" \
    "$GADGET/GadgetPhoneAccess.kt" \
    "$HERE/stubs/Context.kt" \
    "$HERE/stubs/PackageManager.kt" \
    "$HERE/stubs/MikaApp.kt" \
    "$HERE/Main.kt"
echo "== rodando os cenários"
"$J/java" -cp "$STD:$OUT" MainKt
