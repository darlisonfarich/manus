#!/usr/bin/env python3
"""Receptor VM do stream Manus->VM (docs/stream-protocolo.md).

WebSocket server stdlib (RFC6455 minimo: handshake, binario/texto, ping/pong,
close, fragmentacao, mascara cliente) -- sem dependencia; se `websockets`
existir nao e necessario. Valida cabecalho 32B, mantem latest frame
(drop-old: so o mais novo), mede idade do frame (chegada-ts_capture) p50/p95,
salva ultimo JPEG opcionalmente. Auth challenge-response opcional via
--secret-file (0600, HMAC-SHA256 nonce||device||v); sem segredo = so loopback.
Uso: stream_receiver.py [--host 127.0.0.1] [--port 8765] [--save latest.jpg]
     [--secret-file f] [--max-w 1920] [--max-h 1920] | --selftest
"""
import argparse, base64, hashlib, hmac, json, os, secrets, socket, struct, sys, threading, time
from collections import deque

HDR = struct.Struct(">2sBBIQIHHBBHI")  # 32B
assert HDR.size == 32
MAX_PAYLOAD = 512 * 1024
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

def now_ms(): return int(time.time() * 1000)

def pct(vals, p):
    if not vals: return None
    s = sorted(vals); return s[min(len(s) - 1, int(p / 100 * len(s)))]

class Frame:
    __slots__ = ("seq","ts_capture","ts_mono","w","h","q","flags","type","payload","recv_ms","age_ms")
    def __init__(s, **kw):
        for k, v in kw.items(): setattr(s, k, v)

class Receiver:
    """Estado + validacao, independente do transporte (testavel)."""
    def __init__(s, max_w=1920, max_h=1920, save_path=None):
        s.max_w, s.max_h, s.save_path = max_w, max_h, save_path
        s.latest = None; s.ages = deque(maxlen=1000)
        s.ok = s.invalid = s.consec_invalid = s.dropped_stale = s.bytes_ok = 0
        s.recv_times = deque(maxlen=1000); s.auth_fail = 0
        s.last_seq = -1; s.lock = threading.Lock()
    def reset_session(s):
        with s.lock: s.last_seq = -1; s.consec_invalid = 0
    def handle_binary(s, msg: bytes, recv_ms=None):
        """Retorna Frame aceito ou None (descartado). Levanta ValueError p/ fechar 4400."""
        recv_ms = recv_ms or now_ms()
        def bad(why):
            with s.lock: s.invalid += 1; s.consec_invalid += 1; c = s.consec_invalid
            if c >= 10: raise ValueError("10 invalidos seguidos: " + why)
            return None
        if len(msg) < 32: return bad("curto")
        magic, ver, typ, seq, ts_cap, ts_mono, w, h, q, flags, res, plen = HDR.unpack(msg[:32])
        if magic != b"MJ" or ver != 1 or typ not in (0, 1): return bad("magic/ver/tipo")
        if plen != len(msg) - 32 or plen > MAX_PAYLOAD: return bad("payload_len")
        if res != 0: return bad("reserved")
        payload = msg[32:]
        if typ == 0:
            if not (payload[:2] == b"\xff\xd8" and payload[-2:] == b"\xff\xd9"): return bad("jpeg SOI/EOI")
            if w == 0 or h == 0 or w > s.max_w or h > s.max_h or not 1 <= q <= 100: return bad("dim/q")
        elif payload: return bad("redacted com payload")
        age = recv_ms - ts_cap
        if age > 2000:  # nasceu velho (doc §6)
            with s.lock: s.dropped_stale += 1
            return None
        with s.lock:
            if seq <= s.last_seq: s.dropped_stale += 1; return None  # fora de ordem/dup
            s.last_seq = seq; s.ok += 1; s.bytes_ok += len(msg); s.recv_times.append(recv_ms); s.consec_invalid = 0
            if age >= 0: s.ages.append(age)  # relogio adiantado: nao polui metrica
            f = Frame(seq=seq, ts_capture=ts_cap, ts_mono=ts_mono, w=w, h=h, q=q,
                      flags=flags, type=typ, payload=payload, recv_ms=recv_ms, age_ms=age)
            s.latest = f
        if s.save_path and typ == 0:
            tmp = s.save_path + ".tmp"
            with open(tmp, "wb") as fh: fh.write(payload)
            os.replace(tmp, s.save_path)  # atomico p/ leitor concorrente
            meta = dict(seq=f.seq, ts_capture=f.ts_capture, recv_ms=f.recv_ms, age_ms=f.age_ms,
                        w=f.w, h=f.h, q=f.q, flags=f.flags, bytes=len(payload))
            with open(s.save_path + ".json.tmp", "w") as fh: json.dump(meta, fh)
            os.replace(s.save_path + ".json.tmp", s.save_path + ".json")
        return f
    def stats(s):
        with s.lock:
            a = list(s.ages)
            now = now_ms(); recent = [t for t in s.recv_times if now - t <= 2000]
            return dict(frames_ok=s.ok, invalid=s.invalid, dropped_stale=s.dropped_stale,
                        bytes_ok=s.bytes_ok, auth_fail=s.auth_fail,
                        latest_seq=s.latest.seq if s.latest else None,
                        latest_age_now_ms=(now - s.latest.ts_capture) if s.latest else None,
                        fps_2s=round(len(recent) / 2, 1),
                        age_ms_p50=pct(a, 50), age_ms_p95=pct(a, 95), samples=len(a))

# ---- WebSocket stdlib ----
def _recv_exact(conn, n, pending=None):
    buf = b""
    if pending:
        buf = bytes(pending[:n]); del pending[:n]
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk: raise ConnectionError("eof")
        buf += chunk
    return buf

def _xor_mask(data, mask):
    if not data: return data
    k = int.from_bytes((mask * (len(data)//4 + 1))[:len(data)], "big")
    return (int.from_bytes(data, "big") ^ k).to_bytes(len(data), "big")
def ws_send(conn, opcode, payload: bytes):
    n = len(payload); hdr = bytes([0x80 | opcode])
    hdr += bytes([n]) if n < 126 else (b"\x7e" + struct.pack(">H", n) if n < 65536 else b"\x7f" + struct.pack(">Q", n))
    conn.sendall(hdr + payload)

def ws_recv_msg(conn, pending=None):
    """Uma mensagem completa (reagrupa fragmentos). Retorna (opcode, payload)."""
    data, op0 = b"", None
    while True:
        b0, b1 = _recv_exact(conn, 2, pending)
        fin, op = b0 >> 7, b0 & 0x0F
        masked, ln = b1 >> 7, b1 & 0x7F
        if ln == 126: ln = struct.unpack(">H", _recv_exact(conn, 2, pending))[0]
        elif ln == 127: ln = struct.unpack(">Q", _recv_exact(conn, 8, pending))[0]
        if ln > MAX_PAYLOAD + 32 + 4096: raise ValueError("mensagem grande demais")
        mask = _recv_exact(conn, 4, pending) if masked else b""
        payload = _recv_exact(conn, ln, pending) if ln else b""
        if masked: payload = _xor_mask(payload, mask)
        if op == 0x9: ws_send(conn, 0xA, payload); continue
        if op == 0xA: continue
        if op == 0x8: return (0x8, payload)
        if op0 is None: op0 = op
        data += payload
        if fin: return (op0, data)

def handshake(conn):
    req = b""
    while b"\r\n\r\n" not in req:
        chunk = conn.recv(4096)
        if not chunk: raise ConnectionError("eof handshake")
        req += chunk
        if len(req) > 16384: raise ValueError("handshake grande")
    key = None
    for line in req.decode("latin1").split("\r\n"):
        if line.lower().startswith("sec-websocket-key:"): key = line.split(":", 1)[1].strip()
    if not key: raise ValueError("sem Sec-WebSocket-Key")
    accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
    leftover = bytearray(req.split(b"\r\n\r\n",1)[1])
    conn.sendall(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                  f"Connection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n").encode())
    return leftover

_auth_fails = deque(maxlen=64); _auth_lock = threading.Lock()
def _auth_blocked():
    now = time.time()
    with _auth_lock:
        while _auth_fails and now - _auth_fails[0] > 60: _auth_fails.popleft()
        return len(_auth_fails) >= 5
def serve_conn(conn, rx: Receiver, secret: bytes | None, cfg):
    try:
        pending = handshake(conn)
        if secret is not None and _auth_blocked():
            ws_send(conn, 0x8, struct.pack(">H", 4429)); conn.close(); return
        rx.reset_session()
        nonce_raw = secrets.token_bytes(32)  # 32B crus: HMAC sobre os bytes, nao sobre o b64 (doc §2)
        nonce = base64.urlsafe_b64encode(nonce_raw).decode().rstrip("=")
        exp = now_ms() + 30_000
        ws_send(conn, 0x1, json.dumps({"t": "challenge", "nonce": nonce, "exp": exp}).encode())
        authed = secret is None
        last_ack = 0
        while True:
            op, data = ws_recv_msg(conn, pending)
            if op == 0x8: break
            if op == 0x1:
                if len(data) > 4096: break
                try: m = json.loads(data)
                except Exception: continue
                if m.get("t") == "hello":
                    if secret is not None:
                        want = hmac.new(secret, nonce_raw + str(m.get("device","")).encode() + b"1", hashlib.sha256).digest()
                        got = m.get("proof", "")
                        try: got_b = base64.urlsafe_b64decode(got + "=" * (-len(got) % 4))
                        except Exception: got_b = b""
                        if now_ms() > exp or not hmac.compare_digest(want, got_b):
                            with _auth_lock: _auth_fails.append(time.time())
                            with rx.lock: rx.auth_fail += 1
                            ws_send(conn, 0x8, struct.pack(">H", 4401)); return
                    authed = True
                    ws_send(conn, 0x1, json.dumps({"t": "welcome", "session": secrets.token_hex(8),
                                                   "cfg": cfg}).encode())
                elif m.get("t") == "bye": break
            elif op == 0x2:
                if not authed: ws_send(conn, 0x8, struct.pack(">H", 4401)); return
                try: f = rx.handle_binary(data)
                except ValueError:
                    ws_send(conn, 0x8, struct.pack(">H", 4400)); return
                if f and now_ms() - last_ack >= 500:
                    last_ack = now_ms()
                    ws_send(conn, 0x1, json.dumps({"t": "ack", "seq": f.seq, "recv_ms": f.recv_ms}).encode())
    except (ConnectionError, ValueError, OSError):
        pass
    finally:
        try: conn.close()
        except OSError: pass

def serve(host, port, rx, secret=None, cfg=None):
    cfg = cfg or {"w": 960, "h": 540, "fps": 5, "q": 70, "max_inflight": 2}
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((host, port)); srv.listen(4)
    print(f"stream_receiver ws://{host}:{srv.getsockname()[1]} auth={'on' if secret else 'off(loopback)'}", flush=True)
    return srv, cfg

def run_server(host, port, rx, secret=None, stats_interval=5):
    if stats_interval:
        def _stats():
            while True:
                time.sleep(stats_interval); print(json.dumps({"stats": rx.stats()}), flush=True)
        threading.Thread(target=_stats, daemon=True).start()
    srv, cfg = serve(host, port, rx, secret)
    try:
        while True:
            conn, _ = srv.accept(); conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            threading.Thread(target=serve_conn, args=(conn, rx, secret, cfg), daemon=True).start()
    except KeyboardInterrupt:
        print(json.dumps(rx.stats()))

# ---- cliente sintetico (selftest) ----
def make_frame(seq, jpeg, ts=None, w=2, h=2, q=70, typ=0):
    ts = ts or now_ms()
    return HDR.pack(b"MJ", 1, typ, seq, ts, ts & 0xFFFFFFFF, w, h, q, 0, 0, len(jpeg)) + jpeg

# JPEG 2x2 minimo valido (SOI..EOI; receptor valida marcadores, nao decodifica)
JPEG = bytes.fromhex("ffd8ffe000104a46494600010100000100010000ffdb004300"
                     + "08" * 64 + "ffc00011080200020003012200021101031101ffc4001500010100000000000000000000000000000000000008"
                     "ffc40014100100000000000000000000000000000000000000ffda000c03010002110311003f00fbffd9")

def _nodelay(c): c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1); return c
def ws_client(port):
    c = socket.create_connection(("127.0.0.1", port)); c.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    key = base64.b64encode(secrets.token_bytes(16)).decode()
    c.sendall((f"GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
               f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
    resp = b""
    while b"\r\n\r\n" not in resp: resp += c.recv(4096)
    assert b"101" in resp.split(b"\r\n")[0], resp[:100]
    return c, bytearray(resp.split(b"\r\n\r\n",1)[1])

def ws_client_send(c, opcode, payload):
    mask = secrets.token_bytes(4); n = len(payload)
    hdr = bytes([0x80 | opcode]) + (bytes([0x80 | n]) if n < 126 else b"\xfe" + struct.pack(">H", n) if n < 65536 else b"\xff" + struct.pack(">Q", n))
    c.sendall(hdr + mask + _xor_mask(payload, mask))

def selftest():
    import tempfile
    save = os.path.join(tempfile.mkdtemp(), "latest.jpg")
    rx = Receiver(save_path=save)
    secret = b"selftest-secret-0123456789abcdef"
    srv, cfg = serve("127.0.0.1", 0, rx, secret)
    port = srv.getsockname()[1]
    threading.Thread(target=lambda: serve_conn(_nodelay(srv.accept()[0]), rx, secret, cfg), daemon=True).start()
    c, pend = ws_client(port)
    op, data = ws_recv_msg(c, pend); chal = json.loads(data); assert chal["t"] == "challenge"
    proof = base64.urlsafe_b64encode(hmac.new(secret, base64.urlsafe_b64decode(chal["nonce"]+"="*(-len(chal["nonce"])%4))+b"dev-test1", hashlib.sha256).digest()).decode().rstrip("=")
    ws_client_send(c, 0x1, json.dumps({"t": "hello", "v": 1, "device": "dev-test", "proof": proof}).encode())
    op, data = ws_recv_msg(c, pend); assert json.loads(data)["t"] == "welcome", data
    N = 200; t0 = time.perf_counter()
    for seq in range(N):
        ws_client_send(c, 0x2, make_frame(seq, JPEG))
        if seq == 50: ws_client_send(c, 0x2, b"XX" + b"\0" * 40)          # invalido
        if seq == 51: ws_client_send(c, 0x2, make_frame(10, JPEG))        # dup/fora de ordem
        if seq == 52: ws_client_send(c, 0x2, make_frame(999, b"", typ=1)) # redacted (seq alto quebra monotonicidade? nao: vem antes de 53 -> 53 descartado)
    # nota: redacted seq=999 faz seq 53.. serem stale; por isso N efetivo = 53
    deadline = time.time() + 5
    while rx.stats()["latest_seq"] != 999 and time.time() < deadline: time.sleep(0.005)
    elapsed = (time.perf_counter() - t0) * 1000
    st = rx.stats()
    assert st["latest_seq"] == 999 and st["invalid"] == 1 and st["frames_ok"] == 54, st
    assert open(save, "rb").read() == JPEG
    # latencia loopback limpa: 200 frames sequenciais nova sessao, idade p50/p95
    rx2 = Receiver(); srv2, cfg2 = serve("127.0.0.1", 0, rx2, None)
    threading.Thread(target=lambda: serve_conn(_nodelay(srv2.accept()[0]), rx2, None, cfg2), daemon=True).start()
    c2, pend2 = ws_client(srv2.getsockname()[1]); ws_recv_msg(c2, pend2)  # challenge
    ws_client_send(c2, 0x1, json.dumps({"t": "hello", "v": 1, "device": "d"}).encode()); ws_recv_msg(c2, pend2)
    t0 = time.perf_counter()
    for seq in range(N): ws_client_send(c2, 0x2, make_frame(seq, JPEG))
    deadline = time.time() + 5
    while rx2.stats()["frames_ok"] < N and time.time() < deadline: time.sleep(0.002)
    send_ms = (time.perf_counter() - t0) * 1000
    st2 = rx2.stats(); assert st2["frames_ok"] == N, st2
    assert json.load(open(save + ".json"))["seq"] == 52  # ultimo jpeg salvo (999=redacted nao salva)
    # frame realista ~60KiB (540p q70, doc §4): segmentos COM mantem JPEG decodificavel
    com = b"".join(b"\xff\xfe" + struct.pack(">H", 4002) + b"x" * 4000 for _ in range(15))
    big = JPEG[:2] + com + JPEG[2:]
    rx3 = Receiver(); srv3, cfg3 = serve("127.0.0.1", 0, rx3, secret)
    threading.Thread(target=lambda: serve_conn(_nodelay(srv3.accept()[0]), rx3, secret, cfg3), daemon=True).start()
    c3, pend3 = ws_client(srv3.getsockname()[1]); ws_recv_msg(c3, pend3)
    ws_client_send(c3, 0x1, json.dumps({"t":"hello","v":1,"device":"d","proof":"AAAA"}).encode())
    op, data = ws_recv_msg(c3, pend3)
    assert op == 0x8 and struct.unpack(">H", data[:2])[0] == 4401, (op, data)  # auth errada
    threading.Thread(target=lambda: serve_conn(_nodelay(srv3.accept()[0]), rx3, secret, cfg3), daemon=True).start()
    c3, pend3 = ws_client(srv3.getsockname()[1]); op, data = ws_recv_msg(c3, pend3); chal = json.loads(data)
    proof = base64.urlsafe_b64encode(hmac.new(secret, base64.urlsafe_b64decode(chal["nonce"]+"="*(-len(chal["nonce"])%4))+b"d1", hashlib.sha256).digest()).decode().rstrip("=")
    ws_client_send(c3, 0x1, json.dumps({"t":"hello","v":1,"device":"d","proof":proof}).encode()); ws_recv_msg(c3, pend3)
    t0 = time.perf_counter()
    for seq in range(100): ws_client_send(c3, 0x2, make_frame(seq, big, w=960, h=540))
    deadline = time.time() + 5
    while rx3.stats()["frames_ok"] < 100 and time.time() < deadline: time.sleep(0.002)
    big_ms = (time.perf_counter() - t0) * 1000; st3 = rx3.stats(); assert st3["frames_ok"] == 100, st3
    c.close(); c2.close(); c3.close(); srv.close(); srv2.close(); srv3.close()
    print(json.dumps({"selftest": "PASS", "auth+invalid+dup+redacted+save": st,
                      "loopback": {**st2, "frames": N, "wall_ms": round(send_ms, 1),
                                   "fps_wall": round(N / (send_ms / 1000))},
                      "big60k": {**st3, "frame_bytes": len(big), "wall_ms": round(big_ms, 1),
                                 "mbps_wall": round(len(big) * 100 * 8 / (big_ms / 1000) / 1e6, 1)}}, indent=1))
    return 0

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1"); ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--save"); ap.add_argument("--secret-file")
    ap.add_argument("--max-w", type=int, default=1920); ap.add_argument("--max-h", type=int, default=1920)
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--stats-interval", type=float, default=5, help="s entre linhas JSON de stats (0=off)")
    a = ap.parse_args()
    if a.selftest: return selftest()
    secret = None
    if a.secret_file:
        if os.stat(a.secret_file).st_mode & 0o077: sys.exit("recusado: --secret-file deve ser 0600 (doc §2)")
        secret = open(a.secret_file, "rb").read().strip()
        if len(secret) < 16: sys.exit("recusado: segredo <16 bytes (doc §2: >=128 bits)")
    if not secret and a.host not in ("127.0.0.1", "::1", "localhost"):
        sys.exit("recusado: sem --secret-file so loopback (doc §2)")
    run_server(a.host, a.port, Receiver(a.max_w, a.max_h, a.save), secret, a.stats_interval)

if __name__ == "__main__":
    sys.exit(main())
