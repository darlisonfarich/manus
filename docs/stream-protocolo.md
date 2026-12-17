# Stream Manus → VM — Protocolo (JPEG/WebSocket vs WebRTC/H.264)

> Objetivo: VM (agente/visão) ver a tela do POCO em tempo quase-real p/ apontar/agir,
> sem travar aparelho, sem vazar tela/senha. Fonte: MediaProjection (consentimento
> do usuário por sessão) ou VirtualDisplay do Manus, nunca captura silenciosa.

## 1. Decisão: começar JPEG/WebSocket, migrar WebRTC só se provado necessário

| Critério | JPEG reduzido / WebSocket (v1) | WebRTC / H.264 (v2) |
|---|---|---|
| Latência típica LAN/Tailscale | 80–250 ms (encode+rede+decode) | 50–150 ms |
| Banda 540p | 5 fps ≈ 0,4–1,2 Mbps; 10 fps ≈ 0,8–2,5 Mbps (q60–75) | 540p15 ≈ 0,6–1,5 Mbps; 540p30 ≈ 1–2,5 Mbps |
| CPU/bateria POCO | Encode JPEG hardware/software por frame; ok ≤10 fps | MediaCodec H.264 hardware, eficiente em fps alto |
| Complexidade | Baixa: 1 socket, sem ICE/DTLS/SRTP, sem STUN/TURN | Alta: signaling + ICE + DTLS-SRTP + SDP + libs nativas |
| Perda de pacote | Frame perdido = descarta, próximo é keyframe (todo frame é) | Precisa PLI/FIR p/ novo IDR; artefato até lá |
| Frame p/ visão/OCR | JPEG direto, cada frame autossuficiente, fácil arquivar | Precisa decodificar e extrair frame |
| Congestionamento | Controle nosso: drop-old, fps/qualidade adaptativos (§5) | GCC/TWCC pronto, mas caixa-preta |
| NAT | WSS sobre Tailscale/LAN; sem travessia especial | ICE resolve, mas TURN pode ser preciso fora da tailnet |

**Regra:** v1 = JPEG/WebSocket (suficiente p/ agente: 2–10 fps, não é vídeo p/ humano).
WebRTC só se métrica provar: latência p95 >300 ms sustentada, banda >3 Mbps, ou
necessidade real de ≥15 fps contínuos (ex.: modo ao vivo com voz). Não construir v2 por hipótese.

## 2. Transporte e segurança

- **Canal:** `wss://` (TLS) sempre fora de localhost; dentro da tailnet, TLS mesmo assim
  (defesa em profundidade) ou `ws://` só em loopback de teste, nunca LAN aberta.
- **Direção:** Manus (POCO) é o servidor de stream **ou** cliente que disca p/ VM?
  Preferido: **Manus disca p/ VM** (VM escuta porta fixa na tailnet) — sem abrir porta
  no celular, sem depender de IP do POCO, atravessa NAT da operadora/Wi-Fi.
  Fallback LAN: VM disca p/ Manus. O protocolo abaixo é idêntico nos dois sentidos;
  quem disca manda `hello` primeiro.
- **Senha/token:** segredo de pareamento ≥128 bits, gerado no pareamento, guardado em
  Android Keystore (POCO) e cofre/arquivo `0600` (VM). Nunca em log, URL, query string,
  memória do agente ou chat. Rotação: novo pareamento invalida o anterior.
- **Auth (challenge-response, senha nunca trafega):**
  1. Receptor → `{"t":"challenge","nonce":"<32B base64url, aleatório, uso único>","exp":<unix_ms+30s>}`
  2. Emissor → `{"t":"hello","v":1,"device":"<id estável, sem nome pessoal>","proof":"<base64url HMAC-SHA256(segredo, nonceBytesCrus32‖deviceUtf8‖\"1\"Utf8)>","caps":{...}}`
  3. Receptor confere em tempo constante, nonce não reusado e não expirado →
     `{"t":"welcome","session":"<id aleatório>","cfg":{...§4}}` ou fecha `4401`.
  - Alternativa aceitável: `Authorization: Bearer <token>` no upgrade WSS (TLS protege);
    challenge-response é preferido porque token vazado em log de proxy não existe.
  - Rate-limit: 5 falhas/min/IP → fecha e bloqueia 5 min. Sem oráculo: erro genérico.
- **Escopo:** token só autoriza stream desta sessão; não autoriza toque/texto/comando.
  Controle (input) é canal/protocolo separado, com auth própria — nunca multiplexar
  comando dentro do frame de vídeo.
- **Privacidade:** indicador visível no POCO enquanto streama; parar no aparelho mata a
  sessão na hora; tela de senha/PIN/banco → emissor manda frame `redacted` (§3) em vez
  de pixels quando detectar janela segura (`FLAG_SECURE` já sai preta no MediaProjection —
  tratar preto total como `redacted`, não como erro). Frames não são gravados por padrão;
  se gravar p/ debug, opt-in, TTL curto, fora de pasta sincronizada.

## 3. Formato das mensagens

Binário p/ frame (sem base64: +33% de banda à toa), texto JSON p/ controle.
Um frame = uma mensagem WebSocket binária (sem fragmentação manual; `permessage-deflate` OFF — JPEG já é comprimido).

### 3.1 Frame binário — cabeçalho fixo 32 bytes, big-endian

```
offset tam campo
0      2   magic "MJ" (0x4D4A)
2      1   versão = 1
3      1   tipo: 0=jpeg 1=redacted 2=keyframe-h264(reservado v2) 3=delta-h264(reservado)
4      4   seq        uint32, monotônico por sessão, começa 0, wrap = nova sessão
8      8   ts_capture uint64, ms epoch do instante de captura (relógio do POCO)
16     4   ts_mono    uint32, ms monotônico (SystemClock.elapsedRealtime) — p/ jitter sem salto de relógio
20     2   width      uint16 (pixels do JPEG)
22     2   height     uint16
24     1   quality    uint8 (qualidade JPEG usada, 1–100)
25     1   flags      bit0=primeiro após (re)conexão, bit1=tela mudou pouco (quase-duplicado), bit2=orientação retrato
26     2   reserved   = 0
28     4   payload_len uint32 (= tamanho da mensagem − 32)
32     ..  payload    bytes JPEG (vazio se redacted)
```

Validação no receptor: magic/versão/tipo conhecidos, `payload_len` bate, JPEG decodifica,
dimensões ≤ teto negociado, tamanho ≤ 512 KiB (540p q85 fica ≪ disso). Inválido → descarta
e conta; 10 inválidos seguidos → fecha `4400`.

### 3.2 Controle (JSON texto, ≤4 KiB)

```jsonc
// emissor → receptor
{"t":"hello","v":1,"device":"...","proof":"...","caps":{"max_w":960,"max_h":540,"codecs":["jpeg"],"fps_max":15}}
{"t":"stats","seq":1234,"sent":1200,"dropped_local":34,"encode_ms_p50":18,"batt":82,"thermal":0}
{"t":"bye","reason":"user_stop|screen_off|error"}
// receptor → emissor
{"t":"challenge","nonce":"...","exp":123}
{"t":"welcome","session":"...","cfg":{"w":960,"h":540,"fps":5,"q":70,"max_inflight":2}}
{"t":"cfg","fps":8,"q":65}              // ajuste adaptativo (§5), parcial
{"t":"ack","seq":1234,"recv_ms":123,"decode_ms":6}  // a cada N frames ou 500 ms
{"t":"want_frame","reason":"action_done"} // pede 1 frame imediato (pós-toque)
{"t":"stop","reason":"done"}
```

## 4. Captura e resize (540p)

- Capturar na resolução nativa via `ImageReader`/`VirtualDisplay`, **reduzir antes de
  encodar**: lado maior ≤960, lado menor ≤540 (540p), mantendo proporção, sem upscale.
  POCO retrato típico 1080×2400 → 243×540 (pequeno p/ OCR!) — por isso o teto é
  **área**, não só altura: alvo ≈ 960×540 = 0,52 Mpx; retrato → 540×1200 seria 0,65 Mpx.
  Negociar em `cfg`: `mode:"fit540"` (menor lado 540) p/ leitura, `mode:"area"` p/ banda.
  Padrão agente: menor lado 540, qualidade 70 — texto de UI legível, frame ~40–90 KiB.
- Resize com filtro bilinear (hardware se possível); nunca encodar nativo e reduzir depois.
- **Dedup:** hash perceptual/diferença média entre frames; tela parada → não enviar
  (ou 1 fps heartbeat com flag bit1). Pós-ação, `want_frame` fura o dedup.
- Rotação: enviar já rotacionado p/ orientação de leitura; `width/height` refletem o JPEG.

## 5. Backpressure: drop-old, nunca fila

Princípio: **frame velho não vale nada** — latência manda, completude não.

- Emissor: fila de saída de **1 frame** (o mais novo). Capturou e o anterior ainda não
  saiu → descarta o anterior (`dropped_local++`), fica o novo. Nunca acumular.
- `max_inflight` (padrão 2): emissor só manda novo frame se `seq − ultimo_ack_seq < max_inflight`
  ou se passou `2× intervalo` sem ack (não travar p/ sempre se ack se perder).
- Socket: checar `bufferedAmount`/fila do cliente WS antes de enviar; acima de
  256 KiB → pula o frame (não enfileira no kernel além disso).
- Receptor: decodifica só o frame mais novo; se chegarem 3 enquanto decodifica 1,
  descarta os 2 velhos sem decodificar. `seq` fora de ordem/duplicado → descarta.
- Lacuna de `seq` é normal e esperada (drop) — não é erro, não pede retransmissão.
  Retransmitir frame velho é proibido neste protocolo.

### FPS/qualidade adaptativos (receptor comanda via `cfg`)

Medir por janela de 2 s: RTT (ack), jitter (`ts_mono`), drops, `decode_ms`, banda.
Ajuste com histerese (sobe devagar, desce rápido; 1 ajuste/janela):

| Estado | fps | q | Gatilho |
|---|---|---|---|
| Parado (sem mudança) | 1 (heartbeat) | 70 | dedup ativo |
| Normal (agente observando) | 5 | 70 | padrão |
| Ação em curso / animação | 10 | 65 | `want_frame` frequente ou mudança alta |
| Congestionado | 3 → 2 → 1 | 60 → 50 | RTT >400 ms ou drop >20% ou buffered alto |
| Recuperação | +1 fps/janela até o alvo | +5 | RTT <200 ms por 3 janelas |

Teto duro: 15 fps, q85, 1,5 Mbps médios (token bucket no emissor; estourou → pula frame).
Bateria/thermal: `thermal≥2` ou bateria <20% sem carregador → teto 3 fps e avisa em `stats`.

## 6. Tempo e sincronia

- `ts_capture` (epoch POCO) + `ts_mono` permitem ao receptor estimar idade do frame e
  ordenar sem confiar no relógio. Offset de relógio estimado no `welcome` (troca de
  timestamps ida/volta, tipo NTP simplificado); idade exibida = chegada − (ts_capture+offset).
- Frame com idade >2 s ao chegar → descarta sem decodificar (já nasceu velho).
- Toda ação do agente referencia o `seq` que ele viu (`based_on_seq`) — se a tela já
  mudou muito desde então, o executor pode recusar/revalidar antes de tocar.

## 7. Reconexão e ciclo de vida

- Queda → backoff exponencial 0,5→1→2→5→10 s (teto), jitter ±20%; nova sessão =
  novo challenge, `seq` volta a 0, flag bit0 no 1º frame, `cfg` renegociado.
- Ping/pong WS a cada 10 s; 3 pongs perdidos → fecha e reconecta.
- Tela apagou / usuário parou / consentimento revogado → `bye` e para de capturar
  (não segurar MediaProjection à toa). VM manda `stop` → idem, sem reconectar.
- Códigos de fechamento: `4400` protocolo, `4401` auth, `4403` sem consentimento,
  `4429` rate-limit, `1000` normal.

## 8. v2 WebRTC/H.264 (só se §1 provar)

Mesmo signaling/autenticação (challenge-response sobre WSS), mídia vira MediaStreamTrack
H.264 (MediaCodec), RTCDataChannel carrega `cfg/ack/want_frame/stats` equivalentes e
metadados por frame via RTP header extension (seq/ts) ou datachannel sincronizado.
Ganha: fps alto, GCC, FEC/NACK. Custa: ICE/TURN, DTLS, dependência nativa, debug difícil.
JPEG v1 continua como fallback e como fonte de frame p/ OCR (snapshot sob demanda).

## 9. Critérios de aceite (medir, não achar)

1. LAN/tailnet, 540p q70, 5 fps: idade do frame p95 ≤300 ms, banda ≤1,5 Mbps.
2. Wi-Fi degradado (perda 5%, +200 ms): fps cai sozinho, idade p95 ≤800 ms, sem fila crescente.
3. Tela parada 60 s: ≤65 frames enviados (heartbeat+dedup), CPU do Manus <5%.
4. Pós-toque: `want_frame` → frame novo em ≤250 ms p95.
5. Auth: senha errada/nonce reusado/expirado → `4401`; segredo ausente de logs e do tráfego (captura conferida).
6. Parar no POCO encerra captura e socket em ≤1 s; indicador visível durante todo o stream.

## 10. Ligação no Manus (implementado)

- `phone.stream_start {url, secret_b64?, fps<=10, quality, lease_ms}` (writes=true) e
  `phone.stream_stop` (writes=false) via Gadget Link (extraCommands, modelo NowPlaying).
- Tap: superfície do agente (`AgentDisplay`, já ≤10fps), dedup por `lastFrameAt`,
  frame >2s ou janela segura = null (pula tick); posse do Bitmap passa ao emissor (recycle pós-encode).
- Watchdog: lease_ms (renovar chamando start de novo) + lease do link vivo; expirou = stop + LiveSession.stop.
- URL configurável por chamada: `wss://` qualquer destino; `ws://` só loopback/LAN privada
  até o rendezvous Oracle fornecer TLS (aí usar wss). Segredo HMAC >=16B fora de loopback, nunca logado.
- Coordenadas stream<->device: `StreamCoords` no core (testado).
