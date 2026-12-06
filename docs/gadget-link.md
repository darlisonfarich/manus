# Muse Manus — celular como gadget Muse (gadget-link)

> Estado: **spike**. Meta: rodar o papel de *gadget* do Muse NO celular, como um
> comunicador — um daemon que ouve a palavra-chave "oi Muse" e abre a sessão de
> voz **realtime oficial** do SDK contra a VM arrendada da conta, para conversar
> com a Muse oficial sem tocar em nada e desligar pela voz ("tchau").
>
> Construído a partir do SDK aberto `facebookincubator/muse-gadget-sdk`
> (Apache-2.0), com token real de `gadgets.muse.ai` e pareamento confirmado no
> app. Nada aqui contorna controle: a palavra-chave falada é o gatilho/consentimento,
> e a voz realtime é capacidade que o próprio SDK entrega. **Fonte autoritativa: o
> SDK aberto, não o app revertido.**

## Mapa de portabilidade (módulo do SDK Linux → responsabilidade no Android)

| SDK (`linux/src/musegadget/`) | No celular (Kotlin) | Observação |
|---|---|---|
| identity.py | store de identidade (`homelink-xxxxxx`, nome BLE MuseGadgetXXXXXX) | persistir em `filesDir`; reaproveitar padrão DataStore do app |
| `config.py` | config + token (`mgst_…`) | token em EncryptedSharedPreferences; nunca em argv |
| pairing.py (v5: P-256 ECDH, HKDF-SHA256, AES-256-GCM, `confirm_app`) | cripto via `java.security`/`javax.crypto`/Conscrypt | **portar primeiro**; validar contra `tests/vectors/link_pairing_v5.json` em teste JVM |
| ble_framing.py (framing `0xFE`, index/total/payload) | framing sobre writes do GATT | respeitar MTU (`negotiatedMtu-3`; write ≤512; `ExchangeMTU=256`) |
| ble_setup.py (**sem dependência de BlueZ**) | camada de lógica de setup, dirigida pelos callbacks do GATT server | porta limpa |
| ble_server.py (GATT peripheral via BlueZ/D-Bus) | **ÚNICO módulo não portado**: reimplementar com BluetoothLeAdvertiser + BluetoothGattServer | advertir MuseGadgetXXXXXX (sem hífen); modelo `hatch_link` em `get_device_info` |
| provisionamento (`provision_v2`) | responder SSID (aparelho online → "rede atual"; ignorar campos Wi-Fi); usar `api_url_v2` ou `https://api.muse.ai` | — |
| tls.py | OkHttp com trust store do sistema | app já usa OkHttp |
| link_client.py (`/v1/noise`, Noise XX, `/link-control`, chat, TTS) | cliente Noise XX sobre OkHttp WebSocket → `wss://hatch.metaaivm.com/v1/noise?vm_id=…` | registrar `device_family: "homehub"`; **nunca** family `link` nem `device.ota` |
| muse_api.py (`fetch_vms`, refresh de token) | chamadas REST | bearer por-VM no upgrade |
| voice_call.py / voice_audio.py (lifecycle realtime; PCM16 24 kHz; half-duplex; barge-in; end_call_stop) | `AudioRecord` (24 kHz mono PCM16) + `AudioTrack`; portar máquina de turnos | reaproveitar disciplina half-duplex já existente |
| service.py (loop, reconexão, rotação de token, socket) | **foreground service** | reaproveitar esqueleto do VoiceWakeService |
| executor.py/fileops.py (comandos) | opcional | para comunicador puro, registrar DeviceDescription com poucos/nenhum comando |

## Reaproveitar do VoiceWakeService (PR #31) já pronto

- Esqueleto de FGS tipo `microphone`, notificação persistente e dispensável, fluxo de permissão.
- WakeStateMachine (gate half-duplex: detector pausado durante playback) → mapeia direto no requisito half-duplex do `voice-call`.
- VoiceStageRecorder (subir 16k→24k PCM16) e o padrão de playback (trocar MediaPlayer/MP3 por `AudioTrack` PCM contínuo do realtime).
- Detecção Vosk (WakeModelInstaller, gramática `["oi muse","[unk]"]`) inalterada.
- Garantia de **não enviar áudio antes do wake** (captura de rede) carrega para cá.

## Ordem de construção

1. **Portão do spike (este commit + voz de referência):**
   - (código) `BlePeripheralProbe` — o controlador do POCO X8 Pro consegue advertir como periférico? Se não, pareamento on-device sai de cena (ver bloqueios B1/B2).
   - (conta) rodar `musegadget voice-call --in-wav/--out-wav` contra um **gadget de referência Linux** (a VM da conta serve) para confirmar que a VM admite voz realtime ANTES de qualquer porte.
2. **Pairing v5 + framing** em Kotlin, validado contra os vetores publicados (teste JVM, sem Android). Trust-critical → primeiro.
   **FEITO (2026-11-10):** módulo JVM puro em `gadgetlink/` (port de pairing.py e ble_framing.py do SDK, commit 55cbf48). Bate byte a byte com os 3 vetores oficiais (transcript, HKDF, session id, registro client-finished) e porta toda a suíte test_pairing.py/test_ble_framing.py. Endurecido além do SDK: ponto P-256 validado à mão (não confia no provedor), UTF-8 estrito nos dois sentidos, contador sem repetição sob concorrência, chaves zeradas ao limpar, MTU 4..6 vira erro em vez de perder mensagem, handshakes com chaves aleatórias (coordenadas com byte zero). Os testes rodam no job core (JVM) do CI. Falta: provar no Android de verdade (Conscrypt) — vem junto do passo 3. Quando o app passar a depender do módulo (passo 3), registrar o muse-gadget-sdk (Apache-2.0) em licenses/THIRD_PARTY_NOTICES.md e na tela de licenças — o teste de licenças do app exige os dois; até lá o crédito está no cabeçalho de cada arquivo portado.
3. **Transporte BLE periférico** (advertiser + GATT server) ligando a lógica de `ble_setup`. Parear com o app Muse num **segundo dispositivo** (ver B2). Confirmar MuseGadgetXXXXXX, Wi-Fi, `pairing.json`. RESULTADO (2026-11-10, POCO real, replay do PC): a cadeia inteira funcionou no aparelho — advertise MuseGadget364AC1, conexão, MTU 517, subscribe, DEVICE_INFO, **HELLO_OK** (cripto v5 no Android/Conscrypt), **client-finished CONFIRMED** e WIFI_SCAN decifrado e respondido. FALTA UM DEFEITO: o registro cifrado seguinte ao wifi_scan chegou com contador inesperado (`DECRYPT_FAILED unexpected counter`) e a sessão caiu antes do provisionamento — nenhum `pairing.json` salvo. DIAGNÓSTICO FECHADO (2026-11-10, Claude + revisão do Muse no código): o contador inesperado foi um TESTE NEGATIVO deliberado do pc_central — reenviou um registro já usado (ataque de replay) e o gadget rejeitou certo. O defeito real é outro: após o erro de decifragem o gadget NÃO derrubou a conexão em ~0,3 s como o SDK faz; a queda só veio 7 s depois, quando o script encerrou. O SetupController chama transport.disconnect(0.3) corretamente; o problema está em GattTransport.disconnect(): um único cancelConnection dentro de runCatching (exceção engolida em silêncio), sem conferir se a conexão caiu nem escalar. Correção: registrar o resultado/erro do cancelConnection e, se a conexão seguir de pé após ~1 s, forçar a queda.
   **CORREÇÃO NO CÓDIGO (2026-11-10), falta o ensaio físico:** `DisconnectWatchdog` (gadgetlink, testado na JVM) — loga "disconnect scheduled/requested", manda `connect(…, false)` + `cancelConnection` (o cancel do servidor só age numa conexão que ele "conhece") e loga o envio ou o erro; se o MESMO cliente, na MESMA conexão, seguir de pé 600 ms depois, loga "still connected … forcing it off", fecha o servidor GATT, limpa a sessão como no onDisconnect ("client disconnected … (forced: GATT server closed)") e reabre serviço + anúncio se a janela ainda estiver aberta (se não reabrir, a fase vai para erro). Pior caso: ~0,9 s depois do DECRYPT_FAILED. **MEDIDO NO POCO (2026-11-11, build ca0bef2, reteste-ble.bat):** pareamento v5 inteiro ok no aparelho (GATT, MTU 517, handshake, criptografia dos dois lados, wifi_scan cifrado) e o registro repetido derrubou a conexão, mas em 3,04 s (limite 1,5 s). Achado no código: depois de confirmado, o decrypt zera as chaves antes de falhar, então nenhum status sai e a queda não precisava esperar os 0,3 s; ela agora é pedida na hora (só o status em texto puro, antes do hello, mantém a espera) e, quando há status a enviar, o pedido vem ANTES do envio (o notify espera até 2 s pela confirmação do Android). O Android ainda soma o tempo de ociosidade do GATT para derrubar o enlace, fora do nosso controle: o app passa a logar, em ms, o pedido da queda e o evento de desconexão do ACL (linha ACL link ... dropped N ms after the drop request na Diagnostics), para o próximo reteste dizer onde vai cada milissegundo em vez de supor. Cliente que caiu e voltou, ou outro que chegou no meio, não é derrubado. Ferramenta do ensaio: `gadgetlink/tools/pc_central.py` (central Python independente, bleak + cryptography; `--selftest` sem Bluetooth, `--replay` para o teste negativo). Critério: no próximo `--replay`, "client disconnected" até ~1 s depois do DECRYPT_FAILED e a etapa de replay `ok`.
   **CÓDIGO PRONTO (2026-11-10), falta o ensaio físico:** ble_setup.py portado para o módulo gadgetlink (todo o test_ble_setup.py portado), junto com identidade, estado e checagem do token na API do Muse; no app, servidor GATT + anúncio com os UUIDs do ble_server.py, serviço em primeiro plano (connectedDevice) e controles na Diagnostics. O estado fica no MESMO formato do SDK (identity.json, pairing.json, sdk_token em filesDir/gadgetlink/state), para o SDK oficial poder usá-lo direto.
   Diferenças do Android tratadas: o anúncio só leva o nome do adaptador, então o nome Bluetooth vira MuseGadgetXXXXXX durante o setup e volta depois (o original fica gravado antes e é devolvido até se o app morrer no meio); MTU real de onMtuChanged (23 até negociar); um notify por vez; writes longos remontados; um cliente por vez; janela de 10 min como o SDK.
   Ensaio: Bluetooth ligado → Sobre → Feedback → Copiar diagnóstico → "Colar token SDK" (opcional) → "Abrir pareamento" (pede "Dispositivos próximos" só aí) → no outro celular, app Muse → adicionar gadget → MuseGadgetXXXXXX. A seção "Gadget link (spike)" mostra a fase (waiting / hello / paired) e os últimos eventos; o pareamento completo termina com "paired and provisioned" e "link saved pairing: yes".
4. **Cliente Noise + `link.register`** como `homehub` → chegar a `registered with the Muse`.
   **EM ANDAMENTO (2026-11-11):** camada Noise pronta no módulo gadgetlink, só JVM, sem Android: handshake Noise XX (Noise_XX_25519_AESGCM_SHA256) no papel de iniciador e cifras de transporte, com conformidade byte a byte contra a implementação de referência do SDK (vetores gerados por ela com chaves fixas, em gadgetlink/tools/gen_noise_vectors.py), mais X25519 conferido contra o RFC 7748. Cifra envenenada após qualquer falha, nonce nunca reutilizado, ponto de ordem baixa recusado, chaves privadas zeradas. Limite conhecido: o X25519 do provedor só existe no Android 13+ (API 33); o app tem minSdk 30, então o recurso precisa checar isso antes de abrir o túnel. Framing também pronto e provado contra a referência: protobuf escrito à mão, fragmentação em frames de até 65489 bytes e remontagem com limite de 16 montagens pendentes, 256 fragmentos, descarte após 60 s e decoder envenenado após qualquer erro. Envelopes de serviço também prontos e provados contra a referência (pedido de serviço, quadro com stream, requisição e resposta, reset): último campo repetido vence, int32 com faixa, UTF-8 estrito, enum desconhecido recusado. Transporte que junta cifra, framing e envelopes também pronto e provado contra a referência, com chaves e ids de fragmento fixos (o que o cliente envia confere em bytes; o que ele recebe confere cenário a cenário: resposta, pedaços, reset, quadro sem tipo ignorado, pedido vindo do servidor e payload vazio recusados, transporte morto após qualquer erro). Cliente de link também pronto na JVM (máquina de estados dirigida por eventos do WebSocket, testada contra um Muse falso que fala o protocolo de verdade): handshake, stream de controle, registro como homehub SEM comandos (todo pedido de execução recebe unsupported command e nada roda), desfechos CLOSED, AUTH_REJECTED, FORBIDDEN, UNPAIRED e STOPPED, URL do Noise com o host validado como host:porta puro, mensagem de controle idêntica em bytes à da referência. Atenção: o SDK anuncia platform e model_id linux; ficam configuráveis, e é o primeiro ajuste se o Muse estranhar o celular. PASSO 4 INTEGRADO NO APP (2026-11-11): supervisor de reconexão (renova o token a cada 3 h, busca a VM, espera crescente de 2 a 60 s, piso de 15 s depois de recusa de auth), WebSocket real com OkHttp (bearer da VM no cabeçalho, ping de 20 s) testado contra um servidor WebSocket de verdade que fala o protocolo, armazenamento do pairing.json, serviço de primeiro plano GadgetConnectService e, na Diagnostics, o botão Conectar ao Muse com a linha link to Muse (estados: looking up your Muse, connecting, registered with the Muse, reconnecting). Limites: precisa de Android 13 ou mais novo (X25519 do provedor; senão a Diagnostics diz por quê), registra SEM comandos e só como comunicador. Falta o ensaio real: com o celular pareado, tocar em Conectar ao Muse e ver registered with the Muse (conta e VM reais, nada disso eu consigo exercitar fora do aparelho); "registered with the Muse" só se confirma no aparelho, com a conta e a VM reais.
5. **Voz realtime** (`AudioRecord`/`AudioTrack`, half-duplex, barge-in, end_call_stop). Paridade por WAV primeiro, depois ao vivo.
6. **Integração da wake:** o turno do VoiceWakeService deixa de abrir o A2 e passa a abrir o `voice-call` contra a VM arrendada; mantém gate half-duplex, notificação e a garantia de não-exfiltração pré-wake. "tchau" → `session_control/stop` → encerra a chamada.

## Bloqueios reais (camada → contorno)

- **B1 — periférico BLE no POCO** (controlador/HyperOS): BluetoothLeAdvertiser pode ser nulo em alguns aparelhos. *Gate deste spike.* Atenção: flags lidas com o Bluetooth DESLIGADO voltam false e não valem nada — foi o que gerou a primeira leitura "cannot advertise" (2026-11-10 de manhã). O veredito vem de um teste real na sonda (anúncio conectável de ~1 s + GATT server), que só roda com a permissão "Dispositivos próximos" concedida e o Bluetooth ligado. **RESULTADO (2026-11-10, POCO X8 Pro, build 1562fde): can advertise (tested); gatt server=opened — B1 FECHADO a favor; o pareamento on-device é a rota (o headless vira só reserva).** Se o teste der FEATURE_UNSUPPORTED: sem pareamento on-device → usar o padrão headless (gerar identidade no celular, parear numa caixa Linux com BLE, copiar `identity.json`+`pairing.json`+`sdk_token`). O `voice-call` é só rede, então isso **não** mata a meta de comunicador.
- **B2 — pareamento no MESMO aparelho** (stack BLE do Android): o app Muse e o app-gadget no mesmo celular não fazem loopback central↔peripheral confiável. Contorno: parear com o app Muse num **segundo dispositivo**, ou headless (B1).
- **B3 — identidade de plataforma** (admissão do servidor): registrar um gadget Android como `homehub`; verificar que o servidor admite o device e a voz. Verificar empiricamente.
- **B4 — admissão de voz realtime** (conta/servidor): a VM precisa admitir devices pareados em `/voice/realtime` e `/voice/end-call`; exige elegibilidade de voz na conta/VM. DECISÃO (2026-11-10, Darlison): rota B — o pareamento é construído no Manus e o B4 é testado a partir do build do próprio celular; nada de PC no caminho. Referência já preparada: o SDK oficial roda na VM do Muse com a identidade homelink-96821a criada e o token do SDK válido, mas o doctor do SDK confirma que o `voice-call` usa o paired store — sem pareamento salvo ele não testa a voz, então o gadget de referência fica como apoio de protocolo, não como atalho do B4.
- **B5 — Doze/energia OEM** (gestão de energia): FGS + WSS de vida longa sob HyperOS. Mitigar: FGS, pedido de isenção de otimização de bateria, keepalive. (Mesma preocupação já anotada para a wake.)
- **B6 — eco acústico:** half-duplex por padrão (reaproveitar o gate) ou AEC para full-duplex.

## Conta vs código

- **Conta:** token SDK (`gadgets.muse.ai`); Developer mode (feito); ≥1 VM arrendada via `fetch_vms` com voz realtime admitida; elegibilidade de voz na conta/VM. `--vm-id` é uma VM exata e nunca muda a VM padrão.
- **Código:** todo o resto — daemon, porte do pairing, cliente Noise, cliente de voz, integração com a wake.

## Onde nasce

Módulo autocontido no muse-manus (Apache-2.0, compatível com o fork Mika e com o
SDK), `:gadgetlink` (pacote `com.darlisonfarich.gadgetlink`; criado em 2026-11-10 com o pairing v5), sem
dependências específicas do Mika para poder ser extraído depois. Este spike começa
a sonda dentro do módulo `app` (compila já) e só vira módulo próprio quando o
portão do passo 1 passar.

## Rodada de revisão de código — 2026-11-10 (Muse, 5 frentes)

Revisão somente-leitura de todo o spike (cripto/sessão, SetupController+framing,
GattTransport, serviço/estado/API, testes) contra o SDK oficial. Cripto e sessão:
nenhum defeito alto/médio — contadores, nonces, HKDF, validação EC e ciclo de vida
batem com a referência. Corrigido nesta rodada (com testes):

- `BleFraming.feed`: pacote cru agora respeita `MAX_MESSAGE_BYTES` (long write
  remontado pelo transporte furava o teto) e descarta montagem parcial em vez de
  misturá-la com os chunks seguintes (desvio consciente do SDK, fixado em teste).
- `Pairing.parseCounter`: removida a rejeição de contadores ≥ 2⁶³ (o SDK aceita;
  o wrap nunca iguala o contador esperado e cai no erro de decifragem).
- `PairingSession.handleHello`: segredo ECDH zerado em `finally` (antes, uma
  falha na derivação deixava o segredo na heap).
- `MuseApi.isUsableApiUrl`: URL de API com userinfo (`https://api…@host/`) não
  é mais aceita — o bearer iria para o host errado; cai para a API oficial.
- `GadgetState.writeAtomic`: tmp único por gravação (o `@Synchronized` é por
  instância e cada `state(context)` cria uma nova sobre o mesmo diretório).
- `SetupController`: `start()` com guarda contra chamada dupla; `runProvision`
  só anuncia auth_ok/`onComplete` se a geração ainda é a atual; eventos de
  erro levam só o nome da classe (contrato "sem texto livre" da Diagnostics).
- `DisconnectWatchdog`: após uma força bem-sucedida a época avança — dois
  `request()` seguidos cancelam duas vezes (inofensivo) mas forçam uma só.
- `GattTransport`: status do notify agora é por pacote (nasce FALHA — acordar a
  trava por fechamento/desconexão não é entrega); timeout limpa o pendente;
  `notifyCharacteristicChanged` dentro de `runCatching` (revogação de permissão
  no meio da sessão não emudece os envios); `adopt()` só pelos canais do setup
  (RX ou CCCD do TX); chunk de prepared write fora de ordem é descartado, não
  remontado no lugar errado; `onExecuteWrite` só drena para o cliente; reconexão
  do mesmo cliente sem DISCONNECTED reseta MTU e parcial; trava única do buffer
  de prepared writes.
- `GadgetLinkService`: flag `destroyed` confere-se após criar o transporte
  (corrida `onDestroy` × `openSetup` podia deixar o rádio anunciando sem
  serviço) e o `catch` da abertura para o transporte criado.
- Testes: asserções dentro de threads de pool não morrem mais nelas
  (`concurrentSendersNeverReuseACounter`); total esperado fixo de 200 em
  `encryptedStatusesStayInCounterOrderUnderConcurrentSenders`; redirect 302 da
  API não é seguido (teste com dois servidores); chunk duplicado com semântica
  fixada; pacote cru acima do teto descartado.

Registrado, NÃO corrigido (decisão ou refatoração maior — fila do Claude):

- **Costura testável do GattTransport**: a fiação callback↔watchdog não tem
  nenhum teste (o teste do watchdog usa um FakeLink que chama
  `connectionChanged()` na mão). Refatoração para uma costura fakeável.
- **Harness por relógio real** em parte do `SetupControllerTest.kt`
  (`waitForStatus` com deadlines de 2–3 s): trocar por latch/executor injetável.
- **Flag `provisioning` através do disconnect** (`SetupController`): cliente
  que cai no meio do provisionamento segura a flag até a thread terminar; o
  impacto é limitado pelos timeouts de 15 s da MuseApi. Correção sugerida:
  limpar a flag por geração no `finally`.
- **`identity.json` corrompido**: o cabeçalho da classe promete "erro, não
  identidade nova", mas o teste `corruptIdentityIsReplaced` fixa regenerar.
  As duas semânticas não convivem — escolher uma (decisão de produto).
- **`pairing.json` velho** sobrevive a um reprovisionamento falho e a
  Diagnostics afirma pareamento. Apagar ao confirmar um novo pareamento tem o
  custo oposto: uma falha transitória apagaria um pareamento ainda válido.
  Escolher a semântica (decisão de produto).
- **auth_failed genérico**: rede fora/HTTP 500 viram auth_failed — mas é o
  comportamento do próprio SDK (o CLI dele distingue só no log). Sem mudança
  no fio; no máximo detalhar na Diagnostics um dia.
- **`forceOff` bloqueia a thread do watchdog** por até ~10 s na reabertura
  (addService + advertising): mover a reabertura para um executor próprio.
- **Endurecimento menor de testes**: transcript do `RandomKeysTest.kt` montado
  com as funções de produção (independência repousa no `PairingVectorsTest.kt`);
  escopo de sessão dos vetores community/official menor que o doc da suíte;
  `sendResponse` dos callbacks binder sem `runCatching` (mesma classe do
  notify, menor); `Mobile.open` não confronta a sequência de contadores —
  considerado e não adotado: `open()` também serve a releituras no harness, e
  a sequência exata já está fixada no nível do envelope por três testes.

## Etapa 2 — leitura do display virtual

O serviço conectado mantém uma sessão direta própria ao receber a confirmação de registro da VM. Usa a identidade do gadget, da conta e da VM no diário de ações. A sessão tem seu próprio slot, display virtual, referências e autorização por conexão. O serviço prepara a sessão mesmo que a ponte nunca tenha recebido um comando. O display é criado sob demanda ao abrir o primeiro app. Antes disso a árvore tem `hasWindow: false` e a captura retorna `unavailable`.

- `phone.get_tree` aceita `detail: "elements"` (padrão) ou `"full"`. Os dois modos aplicam a redação OTP. O serviço guarda a impressão digital da última árvore. Um comando de escrita com `ref` e `snapshotId` precisa reencontrar a mesma árvore e geração antes de usar o executor.
- `phone.get_screenshot` entrega `mimeType`, `data` em base64 e `sizeBytes`. O alvo é 170 KiB de imagem binária e o limite é 240 KiB para o resultado completo. Leituras e ações consultam as proteções de janela, senha e uso pelo dono.
- O encerramento do registro revoga a sessão. O próximo registro cria outra sessão e exige uma nova leitura da tela. Um resultado de escrita incerto é consultado com `phone.reconcile` e o mesmo identificador de pedido. Usar outro ID pode duplicar a ação.

## Controle direto e recuperação

O catálogo anuncia abrir app, tocar, digitar, rolar, deslizar, gestos, teclas, volume, mídia, voltar e lote. Também oferece estado, lista de apps, consulta ao diário e cancelamento. Os nomes e parâmetros seguem o catálogo `commands_v2`. Um lote recebe os mesmos nomes internos da ponte, por exemplo `phone_launch_app`. O acesso remoto e a escrita direta continuam sujeitos aos interruptores locais. Enquanto uma tarefa local roda, a sessão do gadget devolve o slot, o display e os apps reservados. Os comandos dele esperam na fila e a sessão é recriada quando a tarefa termina, o que exige uma nova leitura antes de ações por `ref`. Uma recusa por operação sensível exige intervenção local. Os resultados das escritas trazem apenas metadados. Uma escrita já executada nunca volta como indisponível: se o registro terminar durante ela, ou se parte de um lote já tiver rodado, o erro é de executor com a indicação de reconciliar pelo mesmo identificador de pedido. A ponte continua acessível pelos caminhos existentes e mantém seu próprio proprietário.

O APK contém o ajudante da sua própria versão, e o app mantém esse ajudante sozinho. A ordem das tentativas é esta:

1. **Autoatualização do ajudante, sem ADB, root nem depuração.** Depois de uma atualização, o app recusa o ajudante antigo (`HelperHandoff.Reject.StaleApk`). Um ajudante desta versão em diante ainda roda com UID shell e inicia o sucessor a partir do APK que o PackageManager informa. Ele usa os mesmos argumentos e o identificador de entrega que o app ainda não consumiu, porque a recusa por APK antigo acontece antes da conferência desse identificador. O sucessor passa pelas mesmas verificações de qualquer ajudante (UID shell, APK atual, identificador e impressão do certificado) e encerra o antigo. O app espera até 20 s por essa entrega antes de tentar outro caminho.
2. **Root já autorizado pelo dono**, se esse caminho estiver ligado. Nenhum pedido novo de root é feito.
3. **Conexão ADB própria e já pareada do app.** Com a permissão de configurações seguras já concedida, o app liga a depuração Wi-Fi só para iniciar o ajudante. Com o gadget pareado e ligado, ele a desliga logo após a entrega, preservando a configuração do dono. Se desligar a depuração derrubar o ajudante neste aparelho, o app aprende isso e passa a deixar a depuração ligada depois do relançamento. O diagnóstico registra `AutoOffOutcome.HelperStopped` ou `AutoOffOutcome.KeptOnStopsHelper`. Esse caminho exige Opções do desenvolvedor ligadas e Wi-Fi em rede já autorizada para depuração. Com as Opções do desenvolvedor desligadas, o app não tenta conexões em loop: mostra `helper_needs_developer_options`, devolve a depuração ao estado anterior e tenta de novo assim que elas forem ligadas. Se o relançamento falhar de vez, a depuração que o app ligou também é desligada.

O diagnóstico do link registra `ready`, `helper_upgrading`, `helper_starting`, `stale_helper`, `helper_needs_wifi`, `helper_wifi_not_allowed`, `helper_needs_wireless_debugging`, `helper_needs_developer_options`, `helper_needs_pairing`, `helper_not_set_up` ou `helper_unavailable`. Ele também registra o desfecho da depuração após cada relançamento: um dos valores de `AutoOffOutcome` (`Restored`, `Refused`, entre outros).

**Por que o ajudante morre com a depuração toda desligada.** O ajudante é um processo com UID shell criado pelo `adbd`. Com a depuração USB e a depuração Wi-Fi desligadas ao mesmo tempo, o Android para o `adbd`, e o `init` mata todos os processos do grupo dele, inclusive o ajudante (o `setsid` não muda isso). Nenhum componente do app (serviço em primeiro plano, receptor de boot, acessibilidade) consegue um UID shell, então sem root não há como sobreviver a isso. Para manter o controle sem Wi-Fi, sem Tailscale e sem depuração por Wi-Fi, deixe a **depuração USB ligada**, sem cabo: o `adbd` continua de pé e o ajudante sobrevive, inclusive às atualizações. Por isso, depois de relançar, o app só desliga a depuração Wi-Fi quando a USB está ligada; senão registra `AutoOffOutcome.KeptOnAdbWouldStop`. O registro copiado mostra a hora do último boot, o estado atual das depurações e, quando o ajudante morre com o app vivo, a hora e o estado das depurações naquele momento.

**Limites que continuam valendo.** O ajudante que roda hoje no POCO veio do PR #39 e não sabe se autoatualizar. Por isso, a **primeira** instalação deste PR depende do caminho 2 ou 3. As atualizações seguintes usam o caminho 1. Depois de reiniciar o aparelho não existe ajudante vivo, então só os caminhos 2 e 3 servem. Sem root, sem Wi-Fi autorizado ou sem o pareamento ADB do app, um APK comum não consegue um processo com UID shell, e o diagnóstico mostra o motivo.

### Validação no POCO com o Ship

1. Baixar da CI o artefato universal sem assinatura, conferir o commit e assinar com o certificado do APK instalado. Conferir o applicationId e um versionCode superior ao instalado. Instalar por atualização e verificar dados, pareamento, permissões e configurações.
2. Com Tailscale, USB e depuração Wi-Fi desligados, conectar o gadget já pareado sem fazer chamada pela ponte. Registrar se há root previamente autorizado, se o ajudante anterior sobreviveu e se o diagnóstico chegou a `ready`. Verificar a árvore vazia antes da primeira abertura.
3. Abrir app permitido no display virtual. Testar toque por ref e por coordenadas, texto, gestos, rolagem, teclas e lote. Conferir efeito único após queda de rede, consulta pelo mesmo ID, recusa de referência antiga e proteção do app na tela física. Repetir com escrita desabilitada, senha, OTP e janela segura. Medir bytes, MIME, latência e legibilidade das duas leituras.
4. Na primeira instalação deste PR, registrar qual caminho relançou o ajudante (root ou ADB próprio) e se a depuração Wi-Fi voltou a ficar desligada.
5. Com um ajudante **vivo** desta versão (`phone session ready` antes da troca), gerar outra build deste PR com versionCode maior e instalar por cima com Wi-Fi, Tailscale e depuração Wi-Fi desligados e a **depuração USB ligada sem cabo** (com ela desligada também, o ajudante morre junto com o `adbd` antes da troca). Sem ajudante vivo não há o que se autoatualizar, e o app cai nos caminhos 2 ou 3. O log deve mostrar a recusa por APK antigo seguida de `ready`, sem a depuração ligar. Esse é o teste da autoatualização.
6. Reiniciar o aparelho com depurações desligadas e registrar o desfecho (caminho 2 ou 3 e o estado da depuração). Exercitar a ponte como reserva, inclusive após desconectar o gadget.
7. Para recuperação por rollback-forward, o Ship recompila o código conhecido como bom com versionCode maior que o instalado, assina com o mesmo certificado e aplica por cima. Não desinstalar nem limpar dados.

## Correções de campo da build 44 (velocidade e operação remota)

Quatro defeitos provados ao vivo no POCO X8 Pro em 2026-11-21, pelo Gadget Link, sem Tailscale.

**Lote (`phone.run_batch`).** Os passos agora usam os mesmos nomes anunciados em `commands_v2` (`phone.open_app`, `phone.tap`, `phone.type_text`, …). A ponte traduz cada passo para o nome interno antes de repassar ao host, e faz o mesmo com os `commands` de um `phone.reconcile` de lote, porque o host guarda a impressão digital do lote já traduzido. Os nomes internos (`phone_launch_app`, `phone_tap`, …) continuam aceitos. O host valida o lote inteiro antes de executar qualquer passo: um nome desconhecido (ou `phone.run_batch` aninhado) devolve `invalid_commands` sem ter executado nada. Um erro interno sem mapeamento específico chega ao chamador como `executor_error` com o código no `detail` (por exemplo `invalid_commands`), desde que seja um código fixo; texto que possa ser conteúdo de tela continua omitido.

**Abrir app na tela principal.** `phone.open_app` aceita `target`: `virtual` (padrão, comportamento de sempre) ou `main` (tela principal do aparelho, na frente do dono). Vale também dentro de um lote. Na principal, a autorização local é a mesma: parada do app, acesso remoto e escrita desligados, app bloqueado em Acesso a aplicativos e o próprio app respondem `local_gate_denied` com o motivo no `detail` (`app_stopped`, `remote_access_disabled`, write_disabled, `app_blocked`, `own_app`, …); superfície protegida ou senha na tela virtual continuam respondendo `needs_user`; frame preto sem outro sinal responde `local_gate_denied` com `detail=display_capture_unavailable`. Abrir app na tela virtual sem o ajudante responde `helper_absent` antes de qualquer checagem da tela. O sucesso só é devolvido depois de confirmar que o app está visível na principal. Outros desfechos: `app_open_on_virtual_display` (o app tem tarefa em tela virtual do agente: o lançamento só traria essa tarefa à frente lá, então é recusado; encerrar a sessão com `phone.cancel` e repetir), `app_not_found`, `main_launch_failed`, `main_launch_not_visible`, `main_launch_unsupported` (ajudante anterior a esta versão) e `cold_on_main_unsupported`. A auditoria local registra o destino de cada abertura (`target=main|virtual`). Só o dono do Gadget Link abre na principal; a ponte MCP não aceita `target`.

**`stale_snapshot`.** Leituras (`phone.get_tree`, `phone.get_screenshot`) e a checagem que antecede as ações (toque por `ref`, `phone.media`, …) esperam a tela assentar e tentam de novo dentro do executor: até 5 tentativas e 8 s de espera no total, bem abaixo do `timeout_ms` de 30 s. Isso só ocorre antes de qualquer efeito (antes do marcador PENDING do diário), então não há risco de repetir uma ação. Esgotado o limite, o erro continua sendo `stale_snapshot` e o `detail` traz `retries_N`; a auditoria local registra `stale_retry` com o número de tentativas e o resultado, também quando deu certo. Um `ref` cujo `snapshotId` já foi substituído por outra leitura ou por mudança de janela não é repetido (não há o que esperar). Limite conhecido: um elemento que muda a cada segundo (barra de progresso de vídeo) pode impedir que um toque por `ref` volte a casar com a leitura anterior; para esse caso o caminho continua sendo ler de novo ou tocar por coordenada.

**Janela que não pode ser lida (Opções do desenvolvedor).** Quando o gerenciador de janelas mostra janelas na tela virtual, a acessibilidade enumera uma janela de aplicativo e nenhum conteúdo dela é legível, `phone.get_tree` e `phone.get_screenshot` já não devolvem uma árvore vazia com cara de sucesso: tentam de novo como acima e, persistindo, respondem `executor_error` com `detail` `window_unreadable`. Nesse momento o log (etiqueta MikaDirectPhone) e a auditoria local (`window_unreadable`) registram uma linha com o veredito do gerenciador de janelas (`wm=`), cada janela enumerada (tipo, camada, se a raiz é legível, pacote e número de filhos da raiz, ativa/focada) e o app do topo segundo o sistema. Toques por coordenada continuam permitidos nessa tela. **A causa da leitura vazia ainda não está provada**: não houve acesso ao aparelho para capturar essa linha. Hipóteses a confirmar com ela: raiz nula por janela fora do que o leitor enumera; conteúdo marcado como sensível à acessibilidade pelo sistema (Android 14+); janela de outro processo. Enquanto não houver essa evidência, o limite não está documentado como de plataforma.

### Prova física das correções

1. Receita 1 (música no Morphe) em **uma** invocação de `phone.run_batch` com nomes gadget (`phone.open_app`, `phone.tap`, `phone.type_text`); registrar resultado por passo e tempo. Repetir com um nome inválido no meio: o retorno deve ser `executor_error` com `detail` `invalid_commands` e nenhum passo executado.
2. `phone.open_app` com `target: "main"` para o WhatsApp: o dono confirma na tela dele. Sem `target`, a abertura continua na virtual. Com o app parado, `local_gate_denied` com `app_stopped`. Com o WhatsApp aberto na virtual, `app_open_on_virtual_display`.
3. Com vídeo tocando no Morphe (mini player ativo): `phone.get_tree` e `phone.media` (pausar) 3 vezes cada, sem repetição do chamador; se algum devolver `stale_snapshot`, conferir `stale_retry` na auditoria.
4. Opções do desenvolvedor: `phone.get_tree`. Se vier `window_unreadable`, copiar a linha `window_unreadable` do log/auditoria para o PR: é a evidência que falta para fechar a causa.

## Pareamento que não morre (build 58)

O estado do link (identidade `homelink-xxxxxx`, `pairing.json` com os tokens do aparelho, `sdk_token`) mora no diretório privado do app e some ao desinstalar. Duas camadas o trazem de volta, sem colar o token nem parear de novo:

- **Manter dados ao desinstalar** (`android:hasFragileUserData`): o desinstalador do sistema pergunta se mantém os dados; mantidos, a reinstalação com a mesma assinatura volta exatamente como estava. Não vale para `adb uninstall` sem `-k`.
- **Cópia de resgate na Block Store** (Google Play services, só no aparelho, sem nuvem): regravada a cada mudança do estado do link, inclusive a cada giro do refresh token (`GadgetState.onChange` → `PairingRescue.mirror`), apagada quando o estado é apagado. Na primeira abertura depois de reinstalar, antes de qualquer identidade nova, a cópia volta (`PairingRescue.onAppStart`, `GadgetStateSnapshot.restore`) e o link religa sozinho como depois de um boot. Nunca restaura por cima de estado local. Sem Google Play services, ou sem resposta em 5 s, nada é apagado e a próxima abertura tenta de novo.

Log do link: `link: rescue restored|no_copy|local_state|invalid|unavailable` (a tentativa de trazer de volta) e `link: rescue copy stored|cleared|too_big|unavailable` (o espelho, só quando o resultado muda).

Por que não as outras rotas: o porte do SDK não tem endpoint de "claim" (só `/fetch_vms` e `/device_token/refresh`), então re-claim sem o refresh token não existe aqui; o Auto Backup é periódico e voltaria com um refresh token já girado (401); um arquivo em armazenamento compartilhado exige escolher o arquivo de novo depois de reinstalar.

## Janelas do agente e tela principal (build 60)

O agente trabalha nas próprias janelas, invisível ao dono: até 5 telas virtuais (`AgentWindows`), como uma cópia do celular dentro do agente. A **principal** é a que ele usa agora (árvore, screenshot, toques e teclas vão para ela); as outras ficam atrás segurando os apps abertos. Abrir um app já guardado traz a janela dele para a frente, sem abrir de novo; um app novo ocupa a principal vazia ou uma janela nova; com as 5 ocupadas, a mais antiga do fundo é liberada (os apps dela fecham junto). Log: `link: windows principal=<app> fundo=<apps> (n/5)`.

Só a janela principal custa: as do fundo não copiam frames e, nas telas feitas pelo app, perdem a superfície (`VirtualDisplay.setSurface(null)`, o sistema para de compor a tela); os apps nelas continuam abertos. Ao voltar para a frente a superfície volta e a leitura espera o primeiro frame novo. A escolha da janela é provisória até a abertura acontecer (`settleOpen`): só uma abertura que aconteceu libera a janela mais antiga; uma recusada desfaz tudo, e uma resposta "não abriu" é conferida na própria janela antes (o app pode ter chegado depois da espera). Pacote que não abre (nome errado) é recusado (`app_not_found`) antes de qualquer janela mexer.

Tempos (build 60): a resposta de uma abertura sai em até 18 s (`LAUNCH_ANSWER_MS`; abrir numa janela nova inclui fazer a tela, o ajudante tomá-la, o app subir e desenhar), e o trabalho da abertura nunca segura a sessão por mais de 25 s (`LAUNCH_WORK_CAP_MS`). `phone.status` responde sem esperar o host.

O Android só deixa o shell abrir app de outro pacote numa tela virtual não confiável (`ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay`), então nas janelas do agente quem abre os apps é o ajudante (depuração USB + cabo + um comando depois de cada reboot); a acessibilidade lê, toca e digita. Tudo o que o agente abre nas janelas dele vai com `FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`: no Android 15 uma tarefa em tela virtual comum apareceria nos recentes do dono.

A tela do próprio telefone só entra quando a chamada pede `screen=main` (leituras e ações; `phone.open_app` também aceita o antigo `target=main`), e o Muse só pede isso por ordem do dono na conversa. Essa chamada vai para uma sessão gêmea na tela principal, só pela acessibilidade, sem ajudante, como descrito abaixo.

### A tela principal pela acessibilidade (build 59)

- **Ver**: árvore da acessibilidade da tela 0; imagem pela captura da acessibilidade, sob demanda e no ritmo que o sistema aceita (333 ms no Android 14+), então tela parada nunca fica com frame velho (`MainSurface`). Janela protegida é dita pelo próprio sistema (Android 14+) e recusa a leitura (`surface_protected`), sem guardar imagem dela.
- **Abrir**: app, link, compartilhamento e páginas do sistema com `startActivity` (o sistema liga o serviço de acessibilidade com `BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS`). No HyperOS, a permissão "exibir janelas pop-up em segundo plano" do Muse Manus precisa estar ligada.
- **Tocar e gestos**: gestos da acessibilidade na tela 0.
- **Digitar**: `ACTION_SET_TEXT`; onde ele não chega (campo web, campo sem nó editável), o editor de entrada do próprio serviço (Android 13+, `flagInputMethodEditor`): seleciona tudo e grava o texto no campo focado, sem área de transferência e sem ajudante. Só no campo com foco desta tela, nunca em senha.
- **Teclas**: VOLTAR, HOME, recentes, notificações, ajustes rápidos, bloquear e print pelas ações globais; ENTER pela ação do teclado no campo focado (`ACTION_IME_ENTER`); apagar, tab, espaço, esc, início/fim e página acima/abaixo pelo editor de entrada (Android 13+).
- **Tela apagada ou bloqueada**: a leitura responde `device_locked` ou `screen_off` para o Muse acordar ou desbloquear, em vez de ler a tela de bloqueio.

Diagnóstico: a primeira chamada com `screen=main` de uma sessão grava `link: hands principal display_mode=main (screen=main)`; o agente só deve chegar nela por ordem do dono.

Bancos: o modo principal tirava do caminho o que é do Muse Manus e banco costuma rejeitar (tela virtual visível a outros apps, depuração e opções do desenvolvedor ligadas); com as janelas do agente e o ajudante de volta (build 60), as duas voltam a existir. Um serviço de acessibilidade ativo de app instalado por fora continua visível para quem procura: o app não se disfarça de ferramenta de acessibilidade nem se esconde. Telas de banco com `FLAG_SECURE` não são lidas pelo agente; pagamento e senha continuam pedindo o dono.

## Link vivo com a tela apagada (build 61)

Queda observada: com o app fechado, o gadget ficou offline das 02:21 às 02:34 e só voltou quando o dono mexeu no celular. Causa, no código: nada segurava o processador. O Android o põe para dormir assim que nada o segura, e os temporizadores do link só contam o tempo acordado: a espera de reconexão (`ScheduledExecutorService`, relógio monotônico) e o ping de 20 s do OkHttp. Uma queda com a tela apagada ficava sem ser notada nem religada até outra coisa acordar o aparelho. Estar fora da otimização de bateria (o Diagnóstico mostrava `background battery unrestricted: yes`) libera alarmes, wake locks e rede no Doze, mas não impede o processador de dormir.

- **Trava do processador** (`LinkCpuHold`, wake lock parcial, sem tela): segurada em todo estado em que o link está de pé ou voltando (`LinkWake.needsCpu`: registrado, conectando, buscando a VM, girando o token, esperando para reconectar); solta quando não há o que manter (parado, sem pareamento, pareamento inutilizável). Com ela o ping de 20 s mantém a conexão viva e acusa uma conexão morta em até 40 s, e a reconexão sai na hora. Renovada a cada mudança de estado e a cada passagem do vigia; se ninguém renovar, solta sozinha em 10 min.
- **Vigia** (`LinkWatchdog`, alarme exato `setExactAndAllowWhileIdle` a cada 2 min, só enquanto a trava está de pé): renova a trava e cutuca o supervisor (`LinkSupervisor.nudge`): uma espera que passou do prazo em mais de 5 s (pelo relógio que conta o sono) roda na hora, e o temporizador parado vira nada quando enfim disparar, sem reconexão dupla. Com o processo morto sem o serviço ter parado, o vigia religa o link (`resumeLinkAfterBoot("watchdog")`). Com o link desligado pelo dono ou sem pareamento, o vigia acaba.
- **Prova da próxima queda**: cada fim de conexão grava `link: pings: sent N, pongs M, from server K` (se os nossos pings ainda eram respondidos e se o servidor também pinga o celular).

Log do link: `link: cpu awake on`, `link: cpu awake off after N min`, `link: watchdog armed (exact|inexact, every 2 min)`, `link: watchdog: wait N s late; running it now`. No registro de segundo plano (sobrevive ao processo): `cpu_awake_on`, `cpu_awake_off min=N`, `watchdog_nudge late_s=N`, `watchdog_resume`.

Custo: o processador não entra em sono profundo enquanto o link estiver ligado e pareado (ocioso, sem tela). É o preço de o link se manter vivo sozinho; se a bateria pesar, a alternativa é acordar por alarme em janelas (mais barato, mais lento para notar uma queda e mais frágil).

### Opções do desenvolvedor na janela do agente

Só essa página falha (`get_tree` e `get_screenshot` com `executor_error`, pelos três caminhos); as outras páginas das Configurações leem. Há dois caminhos que dão esse erro nas duas leituras, e o detalhe diz qual: `window_unreadable` (o gerenciador de janelas mostra a janela, a acessibilidade não devolve nada dela) ou, desde a build 61, `window_check_failed` (o veredito do gerenciador de janelas não saiu; antes era um `executor_error` sem detalhe). A hipótese principal é a primeira, por desenho do Android 14+: uma tela que usa `filterTouchesWhenObscured` (ou se marca `accessibilityDataSensitive`) só é lida e tocada por serviço declarado ferramenta de acessibilidade (`isAccessibilityTool`), justamente para malware não ligar a depuração USB. O app não se declara ferramenta de acessibilidade (ver "Bancos" acima). Para desligar "Mostrar toques" e "Localização do ponteiro" sem tocar na página, o dono decidiu pelo comando estreito `phone.touch_overlays` (no MCP direto, phone_touch_overlays): pelo ajudante, `settings put system show_touches|pointer_location 0|1`, depois `settings get` dos dois para responder o estado que o sistema tem. Sem argumentos, só lê. A tabela fixa (`TouchOverlays.KEYS`) tem só essas duas chaves; qualquer outra (a depuração USB e toda outra opção do desenvolvedor) ou valor que não seja booleano recusa a chamada inteira com `invalid_arguments` antes de qualquer comando chegar ao shell, e nenhum texto de quem chama vai para o shell. É uma escrita: interruptor "escrita" do link ligado; sem ajudante, `unavailable` com `helper_required`. Fora de lote (`phone.run_batch`) e sem token de aprovação. Log: `link: touch overlays show_touches=0,pointer_location=0 -> ok`. O dono não quis declarar o app ferramenta de acessibilidade, então a página continua fechada ao agente, por desenho.

## Macro dentro do app — `phone.macro` (uma viagem por tarefa)

Medido pelo dono: cada `phone.*` custa ~5–7 s de ida e volta, e "trocar a música por busca" levou 1:09 em 11 comandos. A regra é ≤10 s da mensagem ao efeito, então tarefa conhecida tem que caber em **uma** viagem. `phone.macro` recebe a sequência inteira e o app executa os passos localmente, sem voltar à VM entre eles.

Diferença para o `phone.run_batch`: o lote executa passos com `ref`/coordenada já conhecidos; a macro **acha o alvo na tela por texto** a cada passo (lê, procura, toca), então serve quando o resultado muda de uma vez para outra (lista de busca).

- Passos: `open_app{package,cold?,target?}`, `tap_text`/`tap_desc{text|any,match?,role?,index?,timeout_ms?}`, `type_text{text,field?,field_match?,enter?,timeout_ms?}`, `wait_text{text|any,match?,role?,timeout_ms?}`, `media{action: next|previous|play_pause}`, `key{key: back|home|enter}`, `wait_ms{ms ≤ 10000}`. `match`: `exact` (padrão), `contains` ou `prefix`, sem diferenciar maiúsculas; a primeira ocorrência é a mais alta da tela. `tap_desc` também casa pelo id de recurso legível. `{{nome}}` em qualquer texto vira `vars.nome`. Até 30 passos; campo desconhecido, op desconhecida ou variável faltando = `executor_error` `invalid_macro …` sem executar nada.
- Espera: cada passo lê a tela de 200 em 200 ms até ela assentar (`screenChangedDuringRead` falso) e o alvo aparecer, com prazo por passo (padrão 5 s, máx. 20 s). `type_text` sem `field` digita no primeiro campo editável da árvore (por `ref`, sem coordenada); se nenhum aparece em 1,5 s, digita no campo com foco de entrada.
- Travas: cada passo passa pelas **mesmas portas** dos comandos avulsos — a leitura passiva checada do `phone.get_tree` e a ação `phone.*` com request_id próprio (derivado do da macro: reenvio idêntico = mesmos ids no diário). Portão do despachante na entrada (é escrita), controle/escrita reconferidos pelo host a cada passo, guard de ações sem efeito, tela protegida, senha, frame preto e tela em uso pelo dono recusam o passo e **param a macro**. Toque que ficou velho (`stale_snapshot`) é relido e repetido dentro do prazo do passo.
- Falha: código da taxonomia do passo que parou e `detail` = `failed_step=N op=<op> completed=K/T reason=<código>` (ex.: `reason=text_not_found`, `field_not_found`, `screen_unsettled`, `guard_warning`, write_disabled, `macro_budget`). `completed > 0` = os passos anteriores tiveram efeito: conferir a tela antes de repetir.
- Sucesso: `completed`, `elapsed_ms`, `steps` (por passo: `ms`, e `tapped`/`found` com o texto do elemento), `tapped` + `tapped_row` (os textos da mesma linha do último toque — num resultado de busca, o título da faixa) e, com `report`, os textos que casaram numa leitura final (falta de relatório nunca vira falha: `report_missing`).
- Prazo: `timeout_ms` 60 s no despachante; o motor encerra em 55 s (`macro_budget`) para devolver o progresso.

Macro da música (aceite):

```json
{"request_id":"<uuid>","vars":{"query":"sex music"},"steps":[
  {"op":"open_app","package":"app.morphe.android.apps.youtube.music"},
  {"op":"tap_desc","text":"Pesquisar","timeout_ms":6000},
  {"op":"type_text","text":"{{query}}","enter":true,"timeout_ms":5000},
  {"op":"tap_text","any":["Música •","Song •"],"match":"prefix","timeout_ms":8000}]}
```

A confirmar no POCO: o texto exato do subtítulo das linhas de música no Morphe em pt-BR (`Música • Artista • 3:20` é o formato esperado; se vier diferente, só o `any` do passo 4 muda) e o tempo total da macro com o cronômetro do dono.

## Velocidade (depois da build 61)

Medido no Diagnóstico de 02/12: `phone.tap` 2,1 s, `phone.scroll` 2,3–2,5 s, `phone.get_tree` 0,3–0,4 s, cada um só no app; a viagem VM → nuvem → app → volta somava ~5–7 s por comando. Onde estava o tempo, e o que mudou:

- **Ação de tela (app):** a sessão do link reaproveitava o executor do agente local inteiro. Depois de cada toque ele esperava a tela assentar e relia a tela toda para anexar à resposta (`inlineScreen`), e julgava o efeito com uma olhada antes e outra depois (mais 700 ms e outra olhada quando nada parecia mudar). O link responde só `ok`, então tudo isso era jogado fora. A sessão do link agora é enxuta (`toolDispatcher(inlineScreen=false, adaptiveVision=true, reportEffects=false)`); o MCP direto, que lê a tela anexada, fica como era. Continua a espera da própria porta (`ChangeWait`: 400 ms sem eventos depois da mudança, teto de 2,5 s quando nada muda), que garante que a leitura seguinte já vê a tela nova.
- **Volume e mídia:** eram uma tecla por chamada numa tela do agente, atrás da fila de ações e com o celular desbloqueado; sem app aberto na janela do agente a mídia falhava. Agora `phone.volume` aceita `level` (0–100 % do volume de mídia) e põe o volume numa chamada, devolvendo o nível lido do aparelho (`level`, `index`, `max`, `muted`; `volume_not_applied` quando o sistema segura, como no limite de segurança do fone); `direction` ainda anda um passo. `phone.media` vai para o player ativo do celular. Os dois pelo AudioManager, sem sessão, sem fila de tela, com a tela apagada; mesmo contrato de request_id (id repetido = `delivery_unknown`).
- **Paralelo:** o despachante do link roda até 4 comandos ao mesmo tempo, mas as ações de tela passam por uma fila única por dono (uma tela, uma ação por vez), e cada chamada do link espera no máximo 8 s nessa fila (`GADGET_WAIT_MS`). Os 6 timeouts da rajada de 15 volumes eram essa espera, no app. Ações de tela vão uma por vez; volume e mídia não passam mais por essa fila.
- **Lote:** um passo com `ref` só executa se a tela ainda for a da última leitura. No `phone.run_batch`, quando um passo muda a tela, o seguinte com `ref` da leitura anterior é recusado e o lote volta `executor_error` com `detail=reconcile_request_id`. Proteção de propósito (nunca agir numa tela velha): o lote serve para passos na mesma tela, por coordenada, teclas, volume e mídia. Para tarefa que passa por várias telas, `phone.macro`, que acha o alvo por texto numa leitura nova a cada passo; ele ganhou o passo `volume{level}`.
- **request_id:** qualquer texto de 8 a 64 caracteres (letras, números, `_`, `-`), não precisa ser UUID; o Muse pode gerar os ids localmente, de uma vez.


## Build 63 — nada sem tela espera atrás da tela, e os tempos medidos

- **Vaga guardada no despachante:** o despachante do link roda até 4 comandos ao mesmo tempo (como o SDK), mas uma ação de tela que espera a fila da tela (até 8 s, acima) segura a vaga dela enquanto espera. Com 4 ações de tela esperando, um `phone.volume` ficava atrás delas na fila do próprio despachante, mesmo sem usar a tela. Agora os comandos imediatos (`CommandSpec.immediate`: `phone.volume`, `phone.media` e `phone.status`, sem tela e em milissegundos) têm uma das 4 vagas guardada para eles e passam à frente de quem espera; as ações de tela ficam com 3, o que não custa nada, porque elas já esperam uma pela outra. Nunca mais de 4 executando. Catálogo sem comando imediato: nada muda (4 vagas para todos).
- **Tempos no Diagnóstico:** a linha `link: invoke <comando> <desfecho> <total>ms` ganha `wait=<ms>` quando o comando esperou vaga por 20 ms ou mais; o resto do total é a execução. O `phone.macro` deixa uma linha por execução, no sucesso e na falha, com o tempo de cada passo, só operações e números (nunca texto da tela): `phone: phone.macro ok 3210ms [open_app 1800, tap_text 310, type_text 450]`. O registro do link guarda as últimas 100 linhas.
- **Porta adb local depois do boot (build 62, medido):** a porta 5555 não sobrevive ao reinício (as duas propriedades voltam vazias e o shell não pode gravá-las); depois de cada boot basta um `adb tcpip 5555` pelo cabo e o vigia sobe o ajudante sozinho.

## Build 64 — o Muse sabe tudo antes de abrir, toca sem tela e devolve a tela do dono

Prova de 03/12 (build 63, medida): volume em 59 ms, mídia em 22–29 ms, status em 3–6 ms, sem `wait=`. O lento era outro: pedido "tira esses funks", o Muse não sabia o que tocava, abriu o Spotify para descobrir; o Spotify estava deslogado, abriu na janela do agente e 0,9 s depois jogou o login na tela principal do dono (tarefa nova, Display #0). A vigia de telas que escapam não era ligada na abertura de app, o aviso nunca chegou ao Muse (o filtro das respostas e a leitura não levavam `opened`), a janela do agente ficou vazia e seis leituras deram `stale_snapshot` (1,6 s cada); o Muse concluiu que "o robô por adb tá fora do ar", com o ajudante de pé o tempo todo.

- **Retrato do aparelho no `phone.status` (`device`):** tela acesa/apagada e bloqueada, o app na frente do dono (`inFrontOfUser`), os apps das janelas do agente, cada player (`media`: app, `playing`/`paused`/`error`, título, artista, o erro do próprio player como "Faça login para usar o Spotify."; o primeiro recebe as teclas de mídia), volumes (mídia, toque, notificação, alarme, modo de toque, não perturbe), bateria, rede e o ajudante. As sessões de mídia de todos os apps só o shell lista (MEDIA_CONTENT_CONTROL): sem ajudante, `media` diz `needs_helper`. Sem conteúdo de tela nem notificações.
- **`phone.media play_search`:** `query` (e `package` opcional) toca direto na sessão de mídia do player pelo ajudante (`MediaController.playFromSearch`), sem tela nenhuma. Player: o pedido, senão o que toca, senão o primeiro que aceita busca, senão o padrão do celular. App fechado (sem sessão): abre só na janela do agente, que cria a sessão, e pede de novo. Depois lê as sessões até o player dizer o que toca: a resposta traz `playing`, app, título e artista, ou o erro do player (`playerError`), nunca um "enviado" cego. O diário guarda o pedido e o app, nunca o texto buscado.
- **A tela principal é do dono:** na sessão do Muse a abertura de app também arma a vigia; um login/senha/verificação que o app joga na tela do dono volta para a janela do agente, fica guardado lá e a abertura responde `local_gate_denied app_needs_user`; as leituras que falhariam por isso dizem o mesmo em vez de `stale_snapshot`. O Muse pergunta ao dono se pode abrir na tela dele; com o sim, `phone.open_app target=main` entrega aquela mesma tela (move a tarefa para a tela principal). `opened` agora chega ao Muse nas ações e na leitura.
- **Voltar para onde o dono estava:** trabalho do Muse na tela principal (abrir lá ou agir com `screen=main`) guarda o app que estava na frente; 25 s depois do último passo ele volta sozinho. Não volta com `stay=true`, com uma tela de login entregue ao dono, nem quando o dono já foi para outro app.

## Build 65 — instalou do zero, sai funcionando

Prova de 03/12 (build 64 instalada do zero às 13:20:14): o ajudante subiu sozinho em 22 s, mas o link voltou sem pareamento (identidade nova MuseGadgetC0B88C no lugar de MuseGadgetA435C4, nomes Bluetooth sem crase como os da seção do pareamento), sem token e com Bluetooth e notificações negados. A cópia de resgate da Block Store (build 58) não devolveu nada, e o porquê sumiu: o par "not paired" / "LINK NOT_PAIRED 30 s" a cada 30 s encheu as 100 linhas do registro em 25 minutos e empurrou para fora a linha `link: rescue …`.

- **Segunda cópia com o ajudante:** o ajudante (shell) guarda a cópia de resgate (identidade, pareamento, token) em `/data/local/tmp/muse-manus/link-rescue.json`, diretório 0700 e arquivo 0600 do shell, fora dos dados do app: desinstalar não apaga, nenhum app lê, só quem já tem adb no aparelho (`IMikaShell.saveLinkRescue/loadLinkRescue/clearLinkRescue`). Ela só guarda link **pareado** (a identidade nova e sem pareamento de uma reinstalação nunca a sobrescreve) e é apagada quando o pareamento some com o app aberto (o dono desfez, ou o Muse recusou), para um link desfeito não voltar. Quando o ajudante sobe: link pareado → a cópia é regravada (o refresh token pode ter girado com o ajudante fora); link sem pareamento e sem pareamento por Bluetooth em andamento → a cópia volta por cima da identidade nova (`GadgetStateSnapshot.restoreOverUnpaired`) e o link religa sozinho com o gadget que o Muse conhece. A Block Store segue como primeira tentativa, antes de o link criar identidade.
- **Permissões pelo ajudante:** quando ele sobe, concede por `pm grant` as permissões de execução que faltam ao app (`BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS`), uma vez por instalação; se o dono revogar depois, vale a escolha dele até a próxima instalação. O registro diz o que foi concedido.
- **Registro sem repetição:** uma linha igual a uma das 4 últimas não entra de novo, ganha `(xN, last HH:mm:ss)` no lugar da primeira; uma reconexão (mais de 4 linhas distintas) continua legível linha a linha. E o Diagnóstico ganha a linha fixa `link rescue: block store: … · helper: …`, que o registro não empurra.
- **Limite que fica:** a chave adb do app mora nos dados dele; uma instalação do zero gera outra e o Android pergunta "Permitir depuração?" uma vez antes de o ajudante subir. Sem essa aprovação o ajudante não sobe, e então nem a cópia dele nem as permissões chegam.

## Build 66 — volta sozinho: depois de reiniciar (Wi-Fi) e depois de reinstalar (sem toque)

Ordem do dono: desinstalar e instalar de novo volta ao normal sem nenhum toque e sem parear de novo; depois de reiniciar, o ajudante volta sozinho pelo Wi-Fi que o dono conectou, e o cabo continua valendo junto. Medido no aparelho: o Android guarda as chaves adb já aprovadas (inclusive as de instalações anteriores do app) e a lista de redes Wi-Fi marcadas "sempre permitir" para a depuração sem fio; o app já tem `WRITE_SECURE_SETTINGS`; `adb_allowed_connection_time` já é 0.

- **Reinstalação sem toque:** o ajudante (shell) não se encerra mais quando o app é desinstalado. Ele espera a reinstalação sem prazo (só um reinício o encerra), conferindo o gerenciador de pacotes. Quando o mesmo pacote volta, assinado com o mesmo certificado fixado, ele sobe o sucessor a partir do APK novo (como na atualização), e o app recém-instalado o adota uma única vez: só shell, só o APK atual, só numa instalação que nunca teve chave de entrega (uma marca durável impede adotar em qualquer outra). Na adoção o app recebe uma chave de sessão nova e, dali em diante, o caminho normal com prova vale. Com isso voltam sozinhos o pareamento (cópia da build 65), as permissões (build 65) e a chave adb antiga: o ajudante guarda a chave privada do app (e se ela estava pareada para a depuração sem fio) num arquivo só do shell, por pacote, e a instalação adotada a importa antes de qualquer conexão adb, então o Android, que já confia nela, não pergunta nada. Assinatura diferente: o ajudante não adota e sai.
- **Depois de reiniciar, pelo Wi-Fi:** depois de subir o ajudante, a depuração sem fio fica ligada (antes o app a desligava, e no HyperOS cada troca de modo USB reiniciava o adbd e matava o ajudante). O vigia não desiste: esgotadas as tentativas rápidas, continua a cada 60 s enquanto pareado e num Wi-Fi conectado. Uma recusa do sistema logo no boot (corrida com o Wi-Fi) não trava a sessão: há novas tentativas, e o bloqueio de "rede não permitida" expira. A restauração do boot espera o Wi-Fi em vez de escrever cedo demais. A permissão `WRITE_SECURE_SETTINGS` perdida é concedida de novo quando o ajudante sobe. O app nunca liga o rádio Wi-Fi; a porta local automática continua desligada por padrão.
- **Revisão em duas frentes (05/12, revisores A e B), o que mudou:**
  - "Em uso" agora também conta uso recente (o dono teve o app na frente nos últimos 2 min, `TaskInfo.lastActiveTime`), mídia tocando dessa cópia (música, navegação) e app que o agente entregou para a tela do dono nos últimos 5 min. Nesses casos o Muse ouve `app_in_use_by_user` e nada é fechado. Só fecha tarefa cujo app de base é o pedido (uma tarefa de outro app mostrando esse por cima fica).
  - Tarefa do fundo que não fecha é levada para a janela do agente; se nem isso, o app não abre (`app_stuck_on_main_screen`) em vez de vir para a frente na tela do dono.
  - A cópia: antes da segunda tentativa, uma tarefa da cópia que caiu na tela do dono vai para a janela do agente, telas novas de outros apps na janela do agente são fechadas, e uma pergunta "abrir com qual" que o sistema pôs na tela do dono é fechada, nunca tocada. Se nada chega: `copy_not_opened`, sem nada deixado na tela do dono. A espera pela pergunta vale 5 s, e o laço antigo que tocava as opções saiu.
  - O ajudante só conta como aberto o resultado 0 a 3 do sistema (100 e 102 são recusas).
  - Interruptor ligado: lista de cópias que não pôde ser lida não é mais lida como "sem cópia". Com ajudante: `copy_list_unreadable`; sem ajudante: só um app já visto com cópia volta `copy_needs_helper` (a calculadora abre como antes). Pedir a cópia do dono de um app sem cópia não é recusado.
  - A volta da build 67 também vale para a cópia; a única recuperação por app (e cópia) só é gasta quando a troca para a tela confiável aconteceu.
  - Janela do agente que morreu com o ajudante: a próxima ação diz uma vez `app_closed_helper_lost` (abrir de novo), em vez de ler uma janela nova vazia.
  - Registro do link: `link: open_app helper: PKG user U display D; main screen: closed background task N ok=true; copy_start path=direct|launcher|direct+moved|none`.
  - Fica de fora: a pergunta "abrir com qual" do HyperOS foi suposta como `com.miui.securitycore`, não confirmada no aparelho.
- **Prova pendente no aparelho:** reinstalação com o ajudante de pé (sem "Permitir depuração?" e sem parear), reinício no Wi-Fi do dono (o ajudante volta sem cabo), e troca de cabo/modo USB com o ajudante de pé (ele não cai).

## Build 67 — o app que foge da janela do agente volta para ele

Prova de 05/12 (build 66 no POCO, HyperOS/Android 16): o Muse abriu o WhatsApp com target virtual. A abertura foi aceita, mas o WhatsApp apareceu na tela principal do dono, fora dos recentes, e o dono ficou preso nele; o Muse não conseguia ler a própria janela (portão local) nem devolver o dono ao app. Calculadora e YouTube funcionavam na mesma sessão.

- **Causa:** desde a build 57 a janela do agente é criada pelo próprio app (`app_owned`), sem `FLAG_TRUSTED`, porque só o sistema ou o shell podem criar uma tela confiável. O ajudante abre a primeira tela do app nela (o shell pode). Mas a próxima tela, aberta pelo próprio app (no WhatsApp, a tela de entrada abre a seguinte; a atividade exata não foi vista no aparelho), só entra numa tela não confiável se a atividade tiver `allowEmbedded`; sem isso o Android recusa (`Not allow to launch ... on display N` no logcat) e leva a tarefa inteira para a tela principal (`RootWindowContainer.getOrCreateRootTask` → área padrão). Calculadora e YouTube não abrem uma segunda tela sozinhos, por isso funcionavam. A ponte antiga usava a tela do ajudante (`helper_owned`), confiável, onde isso nunca acontece.
- **Por que ninguém viu:** a vigia da tela do dono (build 64) só conta tarefas novas ou que já estavam na tela principal; uma tarefa vinda de outra tela do Mika é ignorada. A volta à tela do dono (build 64, `MainScreenReturn`) só cobre trabalho pedido na tela principal. A tarefa sai com `EXCLUDE_FROM_RECENTS`, então nem aparece nos recentes do dono.
- **Correção:** depois de cada abertura e de cada passo, `WindowEscape` confere se o app em que o agente trabalha saiu da janela dele e está em cima na tela do dono (a mesma tarefa, ou uma nova que não estava lá antes; nunca quando o dono tocou na tela dele no meio). Se saiu, a sessão passa para a tela confiável do ajudante (o mesmo recurso de `launch_refused`, com `cause=app_left_screen`), refaz a janela do agente nela e leva a mesma tarefa para lá, sem reabrir o app. Sem ajudante, ou numa segunda fuga do mesmo app, o app fica onde está e o Muse ouve `app_left_agent_window` (com a dica de parar e avisar o dono) em vez de ler uma janela vazia.
- **Registro:** `link: open_app <pacote> target=<virtual|main> stay=<true|false>` em toda abertura; `shell: display_mode helper_owned cause=app_left_screen` e `link: screen: <pacote> left_agent_window recovered=true from=main` quando a fuga é corrigida (`recovered=false` quando não). A sessão começa com `hands pendentes` enquanto a janela do agente ainda não foi criada (antes dizia `ausentes`, que parecia defeito).
- **Revisão em duas frentes (05/12, revisores A e B), o que mudou:**
  - "Em uso" agora também conta uso recente (o dono teve o app na frente nos últimos 2 min, `TaskInfo.lastActiveTime`), mídia tocando dessa cópia (música, navegação) e app que o agente entregou para a tela do dono nos últimos 5 min. Nesses casos o Muse ouve `app_in_use_by_user` e nada é fechado. Só fecha tarefa cujo app de base é o pedido (uma tarefa de outro app mostrando esse por cima fica).
  - Tarefa do fundo que não fecha é levada para a janela do agente; se nem isso, o app não abre (`app_stuck_on_main_screen`) em vez de vir para a frente na tela do dono.
  - A cópia: antes da segunda tentativa, uma tarefa da cópia que caiu na tela do dono vai para a janela do agente, telas novas de outros apps na janela do agente são fechadas, e uma pergunta "abrir com qual" que o sistema pôs na tela do dono é fechada, nunca tocada. Se nada chega: `copy_not_opened`, sem nada deixado na tela do dono. A espera pela pergunta vale 5 s, e o laço antigo que tocava as opções saiu.
  - O ajudante só conta como aberto o resultado 0 a 3 do sistema (100 e 102 são recusas).
  - Interruptor ligado: lista de cópias que não pôde ser lida não é mais lida como "sem cópia". Com ajudante: `copy_list_unreadable`; sem ajudante: só um app já visto com cópia volta `copy_needs_helper` (a calculadora abre como antes). Pedir a cópia do dono de um app sem cópia não é recusado.
  - A volta da build 67 também vale para a cópia; a única recuperação por app (e cópia) só é gasta quando a troca para a tela confiável aconteceu.
  - Janela do agente que morreu com o ajudante: a próxima ação diz uma vez `app_closed_helper_lost` (abrir de novo), em vez de ler uma janela nova vazia.
  - Registro do link: `link: open_app helper: PKG user U display D; main screen: closed background task N ok=true; copy_start path=direct|launcher|direct+moved|none`.
  - Fica de fora: a pergunta "abrir com qual" do HyperOS foi suposta como `com.miui.securitycore`, não confirmada no aparelho.
- **Prova pendente no aparelho:** pedir ao Muse para abrir o WhatsApp; ele deve ficar só na janela do agente, a tela do dono deve continuar onde estava, e a leitura da tela do WhatsApp deve funcionar.

## Build 68 — a janela do agente é sempre a tela confiável do ajudante

Escolha do dono em 05/12 ("sempre confiável"): com o ajudante de pé, a janela do agente é criada desde o começo como a tela do ajudante (`helper_owned`, confiável), como na ponte antiga, e não mais como a tela do próprio app (`app_owned`). Numa tela confiável o app abre as telas que quiser sem ir para a tela do dono, então o caso do WhatsApp (build 67) não acontece.

- **Sem ajudante:** a janela é a do app (`shell: display_mode app_owned cause=no_helper`), com a volta da build 67 (`WindowEscape`) como rede. Quando o ajudante volta, a janela é refeita na tela confiável (`display_mode_changed`) e os apps abertos na tela do app passam para ela (`link: app screen moved N apps to display_mode=helper_owned`); a tela do app sai depois. Uma janela de fundo é refeita no lugar, sem sair do conjunto.
- **Ajudante que não consegue criar a tela:** a janela fica na do app (`cause=helper_display_refused`) até outro ajudante aparecer, sem refazer em laço.
- **Custo:** a tela confiável morre com o ajudante, e os apps abertos nela fecham (a tela do app sobrevivia a ele). Numa janela de fundo o sistema continua compondo a tela confiável (o app só consegue tirar a superfície das telas que ele mesmo criou); só a cópia de quadros para.
- **Registro:** `shell: display_mode helper_owned cause=always_trusted trusted=yes|no|unknown` na criação da janela (`no` = o shell não tem a permissão de tela confiável e o sistema a criou sem a marca; `unknown` = ajudante antigo).
- **Correção da volta da build 67:** a pergunta "o que está em cima na tela do dono" ia para o próprio app, que não vê as tarefas da tela principal e respondia sempre -1. A conferência de fuga nunca via o WhatsApp lá, e a abertura voltava só `unavailable` (teste de 05/12 com a 67). Agora essa pergunta vai para o ajudante.
- **App em uso pelo dono x app só no fundo (regra do dono em 05/12):** antes de abrir um app na janela do agente, o ajudante lê as tarefas da tela do dono (`getTasks` do sistema, mais recente primeiro). "Em uso" = essa cópia do app tem uma tarefa visível na tela do dono (`TaskInfo.isVisible`), ou, em sistemas sem esse campo, é a tarefa de cima. Em uso: a tela do dono não é tocada e o Muse recebe `app_in_use_by_user` (o pedido com `target=main` continua abrindo na tela do dono, só quando pedido). Só no fundo (nos recentes, atrás do que o dono vê): essas tarefas são fechadas, como um deslizar nos recentes, e o app abre do zero na janela do agente. Vale para qualquer app, não só o WhatsApp. Registro no logcat do ajudante: `main screen: closed background task N of PKG before opening on display D ok=true`.
- **A outra cópia do app (Apps duplos, perfil de trabalho) pelo link:** o `phone.open_app` aceita `user`, o mesmo valor que o `phone.list_apps` já mostra na entrada da cópia (no POCO, a cópia de Apps duplos é o usuário 999). A cópia tem tarefa e conta próprias, então abre na janela do agente mesmo com o dono usando a cópia principal na tela dele; a checagem de "em uso" olha só a cópia pedida. Uma cópia que não está na lista volta `copy_not_found`; `user` com `target=main` volta `copy_on_main_unsupported`. Registro: `link: open_app PKG target=virtual stay=false user=999`.
- **Interruptor "Agente usa só a cópia de Apps duplos" (cartão Telefone, desligado por padrão):** ligado pelo dono, a escolha sai do Muse e fica no código. Um app com outra cópia abre na cópia mesmo sem `user` (`link: open_app PKG routed_to_user=999`); a cópia do dono nunca abre na janela do agente (`main_copy_reserved` se o Muse pedir `user` do dono; na tela do dono só com `target=main`). Sem ajudante, um app já visto com cópia volta `copy_needs_helper` em vez de abrir a cópia do dono; cópia vista antes e que sumiu da lista volta `copy_unavailable`; duas cópias pedem escolha (`copy_choice_required`). Desligado, vale a escolha do Muse com `user`. Como os outros interruptores do link, ele volta desligado depois de desinstalar.
- **Abertura da cópia pelo ajudante:** primeiro a chamada direta com o usuário da cópia (mantém fora dos recentes do dono e na tela do agente), depois o caminho do launcher; cada tentativa só vale se aparecer uma tarefa da cópia na tela do agente em até 2 s (logcat do ajudante: `copy_start PKG user 999 path=direct|launcher|none`). Se o sistema perguntar "abrir com qual", nada é tocado: a pergunta é fechada e o Muse ouve `copy_chooser_shown`.
- **Fuga só conta a mesma cópia:** a conferência da build 67 compara pacote e usuário, então o WhatsApp do dono na tela dele nunca é confundido com a cópia e nunca é puxado para a janela do agente.
- **Toque e deslize na tela do ajudante no HyperOS (aviso externo, não medido aqui):** outro projeto (DIYgod/pinky, issue 48) relata que MIUI/HyperOS descartam toques que o shell injeta numa tela de fundo. Toque já ia primeiro por acessibilidade (clique no nó, depois gesto), igual na tela do app. O deslize com ritmo ia primeiro pela injeção do ajudante; em aparelhos Xiaomi/Redmi/POCO agora vai primeiro pelo gesto de acessibilidade, com a injeção como reserva. Voltar, colar (Ctrl+V) e digitação por teclas continuam pela injeção do ajudante na tela dele: ficam como passos do teste no aparelho. Também registrado deles: no Android 17 a tela de fundo para com a tela do celular desligada (sem ação agora).
- **Revisão em duas frentes (05/12, revisores A e B), o que mudou:**
  - "Em uso" agora também conta uso recente (o dono teve o app na frente nos últimos 2 min, `TaskInfo.lastActiveTime`), mídia tocando dessa cópia (música, navegação) e app que o agente entregou para a tela do dono nos últimos 5 min. Nesses casos o Muse ouve `app_in_use_by_user` e nada é fechado. Só fecha tarefa cujo app de base é o pedido (uma tarefa de outro app mostrando esse por cima fica).
  - Tarefa do fundo que não fecha é levada para a janela do agente; se nem isso, o app não abre (`app_stuck_on_main_screen`) em vez de vir para a frente na tela do dono.
  - A cópia: antes da segunda tentativa, uma tarefa da cópia que caiu na tela do dono vai para a janela do agente, telas novas de outros apps na janela do agente são fechadas, e uma pergunta "abrir com qual" que o sistema pôs na tela do dono é fechada, nunca tocada. Se nada chega: `copy_not_opened`, sem nada deixado na tela do dono. A espera pela pergunta vale 5 s, e o laço antigo que tocava as opções saiu.
  - O ajudante só conta como aberto o resultado 0 a 3 do sistema (100 e 102 são recusas).
  - Interruptor ligado: lista de cópias que não pôde ser lida não é mais lida como "sem cópia". Com ajudante: `copy_list_unreadable`; sem ajudante: só um app já visto com cópia volta `copy_needs_helper` (a calculadora abre como antes). Pedir a cópia do dono de um app sem cópia não é recusado.
  - A volta da build 67 também vale para a cópia; a única recuperação por app (e cópia) só é gasta quando a troca para a tela confiável aconteceu.
  - Janela do agente que morreu com o ajudante: a próxima ação diz uma vez `app_closed_helper_lost` (abrir de novo), em vez de ler uma janela nova vazia.
  - Registro do link: `link: open_app helper: PKG user U display D; main screen: closed background task N ok=true; copy_start path=direct|launcher|direct+moved|none`.
  - Fica de fora: a pergunta "abrir com qual" do HyperOS foi suposta como `com.miui.securitycore`, não confirmada no aparelho.
- **Prova pendente no aparelho:** o primeiro `link: hands` da sessão diz `display_mode=helper_owned`; o WhatsApp abre e é lido na janela do agente; matar o ajudante e ver a janela voltar como `app_owned` e depois como `helper_owned` quando ele sobe.

**Diagnóstico da cópia (06/12).** No POCO, a Calculadora abriu e toda cópia de Apps duplos (WhatsApp, Chrome) voltou só "erro de execução". O motivo se perdia em três lugares, e agora fica registrado:

1. **Ajudante:** a nota de cada abertura (`link: open_app helper: …` no "Copiar registro do link") grava cada etapa da cópia: leitura dos usuários, busca da tela de abertura naquele usuário, início direto (resultado ou exceção), `am start` (código de saída e saída), início pelo jeito do launcher, e as tarefas que estavam na janela do agente quando a cópia não chegou. Toda exceção sai com tipo, mensagem e as três primeiras linhas da pilha, desembrulhada da reflexão.
2. **Erro que vai pro Muse:** um código que caía em `executor_error` sem explicação (`app_not_found`, `copy_not_found`, `copy_not_opened`, `copy_chooser_shown`, `app_stuck_on_main_screen`, `copy_list_unreadable`, `copy_needs_helper`, `copy_unavailable`, `copy_choice_required`, `main_copy_reserved`) agora sai como `código: explicação curta`. A explicação é texto fixo do app, nunca a dica do host (que pode trazer nome de app ou texto de tela).
3. **Exceção antes do host:** a exceção que escapa do comando (despachante do link), da criação da sessão ou da ação no host vai para o registro como `link: invoke <comando> threw …`, `link: <ferramenta> session_create_failed threw …` ou `link: <ferramenta> action_exception threw …`. No fio, o despachante continua mandando só o tipo da exceção, agora com "unexpected failure on the phone; the app's link log has the details".
