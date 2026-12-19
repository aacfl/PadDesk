#!/usr/bin/env python3
"""PadDesk LAN Protocol v1 test peer.

模拟 PadDesk 的局域网对端（PC/手机/其他平板），用于在主机侧验证 PadDesk 的
局域网运行时（配对、两轮握手、RPC、流通道与背压、撤销）。

依赖：Python 3.8+ 与 cryptography（本机已安装）。
协议基线：docs/LAN_PROTOCOL.md

子命令：
  discover                     UDP 45892 发现 PadDesk 设备
  pair HOST PORT               以对端身份向 PadDesk 发起 PIN 配对（需 PadDesk 打开配对窗口）
  session HOST PORT            用已保存的 token 建立会话并进入交互命令行
  probe HOST PORT              尝试握手，打印结果/错误码（用于验证撤销、版本不兼容）
  test HOST PORT               脚本化自测：握手、RPC、幂等、流通道与背压、错误码
  mock-host [--port 45893]     模拟 PadDesk 主机（TLS 服务端），用于测试 PadDesk 主动配对/连接/RPC/流

常用选项：--state FILE（默认 ~/.paddesk_lan_peer.json）、--plain（兼容明文模式，仅测试用）。
"""
import argparse
import base64
import datetime
import hashlib
import hmac
import json
import os
import queue
import secrets
import socket
import ssl
import struct
import sys
import tempfile
import threading
import time

try:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
except Exception as e:  # pragma: no cover
    print("需要 cryptography 库: %s" % e, file=sys.stderr)
    sys.exit(2)

PROTO_VERSION = 1
DISCOVERY_PORT = 45892
MAX_FRAME = 65536
STREAM_MAGIC = 0x5044
STREAM_HEADER = 24
DEFAULT_STATE = os.path.expanduser("~/.paddesk_lan_peer.json")


# ---------------- crypto helpers ----------------

def b64(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def unb64(text: str) -> bytes:
    return base64.b64decode(text or "")


def sha256(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()


def hmac_sha256(key: bytes, msg: bytes) -> bytes:
    return hmac.new(key, msg, hashlib.sha256).digest()


def canonical(*parts: bytes) -> bytes:
    out = bytearray()
    for p in parts:
        out += struct.pack(">I", len(p)) + p
    return bytes(out)


def int_bytes(v: int) -> bytes:
    return struct.pack(">I", v & 0xFFFFFFFF)


def fingerprint(pub_der: bytes) -> str:
    digest = sha256(pub_der)[:16].hex().upper()
    return "-".join(digest[i:i + 4] for i in range(0, len(digest), 4))


def pub_der(key) -> bytes:
    return key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def new_identity(name: str, device_id: str = None) -> dict:
    key = ec.generate_private_key(ec.SECP256R1())
    device_id = device_id or ("pc-" + secrets.token_hex(8))
    now = datetime.datetime.utcnow()
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, device_id)])
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(x509.KeyUsage(digital_signature=True, content_commitment=False, key_encipherment=False,
                                     data_encipherment=False, key_agreement=False, key_cert_sign=False,
                                     crl_sign=False, encipher_only=False, decipher_only=False), critical=True)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH, ExtendedKeyUsageOID.CLIENT_AUTH]), critical=False)
        .sign(key, hashes.SHA256())
    )
    key_pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                serialization.NoEncryption()).decode("ascii")
    cert_pem = cert.public_bytes(serialization.Encoding.PEM).decode("ascii")
    return {
        "deviceId": device_id,
        "name": name,
        "keyPem": key_pem,
        "certPem": cert_pem,
        "caps": [{"id": "display.present", "version": "1.0.0"}, {"id": "input.inject", "version": "1.0.0"}],
    }


def identity_key(identity: dict):
    return serialization.load_pem_private_key(identity["keyPem"].encode("ascii"), password=None)


def identity_pub(identity: dict) -> bytes:
    return pub_der(identity_key(identity))


def identity_fp(identity: dict) -> str:
    return fingerprint(identity_pub(identity))


def load_state(path: str) -> dict:
    if os.path.exists(path):
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    return {}


def save_state(path: str, state: dict):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2)
    try:
        os.chmod(tmp, 0o600)
    except Exception:
        pass
    os.replace(tmp, path)


def ensure_identity(state: dict, name: str) -> dict:
    ident = state.get("identity")
    if not ident or "keyPem" not in ident:
        ident = new_identity(name)
        state["identity"] = ident
    elif name and name != ident.get("name"):
        ident["name"] = name
    return ident


# ---------------- wire helpers ----------------

def message(mtype: str, **fields) -> dict:
    msg = {"v": 1, "type": mtype, "ts": int(time.time() * 1000)}
    msg.update(fields)
    return msg


def write_json(sock, obj: dict):
    sock.sendall((json.dumps(obj, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8"))


class LineReader:
    """Read newline-delimited JSON from a socket."""

    def __init__(self, sock):
        self.sock = sock
        self.buf = b""

    def read(self, timeout=None):
        if timeout is not None:
            self.sock.settimeout(timeout)
        while b"\n" not in self.buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                return None
            self.buf += chunk
            if len(self.buf) > 1024 * 1024:
                raise IOError("line too long")
        line, self.buf = self.buf.split(b"\n", 1)
        return json.loads(line.decode("utf-8"))

    def read_exact(self, n: int):
        while len(self.buf) < n:
            chunk = self.sock.recv(max(4096, n - len(self.buf)))
            if not chunk:
                return None
            self.buf += chunk
        data, self.buf = self.buf[:n], self.buf[n:]
        return data


def tls_client_socket(identity: dict, host: str, port: int, timeout=8.0):
    tmpdir = tempfile.mkdtemp(prefix="paddesk-peer-")
    cert_path = os.path.join(tmpdir, "cert.pem")
    key_path = os.path.join(tmpdir, "key.pem")
    with open(cert_path, "w", encoding="ascii") as f:
        f.write(identity["certPem"])
    with open(key_path, "w", encoding="ascii") as f:
        f.write(identity["keyPem"])
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.maximum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(cert_path, key_path)
    raw = socket.create_connection((host, port), timeout=timeout)
    sock = ctx.wrap_socket(raw, server_hostname=host)
    for p in (cert_path, key_path):
        try:
            os.unlink(p)
        except Exception:
            pass
    try:
        os.rmdir(tmpdir)
    except Exception:
        pass
    return sock


def tls_server_context(identity: dict):
    tmpdir = tempfile.mkdtemp(prefix="paddesk-host-")
    cert_path = os.path.join(tmpdir, "cert.pem")
    key_path = os.path.join(tmpdir, "key.pem")
    with open(cert_path, "w", encoding="ascii") as f:
        f.write(identity["certPem"])
    with open(key_path, "w", encoding="ascii") as f:
        f.write(identity["keyPem"])
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.maximum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(cert_path, key_path)
    return ctx, (cert_path, key_path, tmpdir)


def peer_cert_pub_der(ssl_sock) -> bytes:
    der = ssl_sock.getpeercert(binary_form=True)
    if not der:
        return None
    cert = x509.load_der_x509_certificate(der)
    return cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def open_socket(identity: dict, host: str, port: int, plain: bool, timeout=8.0):
    if plain:
        return socket.create_connection((host, port), timeout=timeout)
    return tls_client_socket(identity, host, port, timeout=timeout)


# ---------------- discovery ----------------

def cmd_discover(args):
    targets = set(["255.255.255.255"])
    if args.broadcast:
        targets.add(args.broadcast)
    try:
        import fcntl
        import ipaddress
        for name in os.listdir("/sys/class/net"):
            if name == "lo":
                continue
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                ifreq = struct.pack("256s", name.encode()[:15])
                res = fcntl.ioctl(s.fileno(), 0x8919, ifreq)  # SIOCGIFBRDADDR
                s.close()
                targets.add(socket.inet_ntoa(res[20:24]))
            except Exception:
                pass
    except Exception:
        pass
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.settimeout(0.5)
    probe = json.dumps({"v": 1, "type": "discover", "proto": PROTO_VERSION}).encode("utf-8")
    for addr in sorted(targets):
        try:
            sock.sendto(probe, (addr, DISCOVERY_PORT))
        except Exception:
            pass
    deadline = time.time() + args.timeout
    seen = {}
    while time.time() < deadline:
        try:
            data, src = sock.recvfrom(2048)
        except socket.timeout:
            continue
        try:
            pkt = json.loads(data.decode("utf-8"))
        except Exception:
            continue
        if pkt.get("type") != "announce":
            continue
        dev = pkt.get("deviceId", "")
        if not dev:
            continue
        seen[dev] = pkt
        print("发现 %s  name=%s  addr=%s:%s  pairing=%s  caps=%s  fp=%s" % (
            dev, pkt.get("name"), src[0], pkt.get("port"), pkt.get("pairing"),
            pkt.get("caps", ""), fingerprint(unb64(pkt.get("publicKey", ""))) if pkt.get("publicKey") else "-"))
    if not seen:
        print("未发现设备（确认 PadDesk 已开启局域网且处于同一局域网/同一网段）")
    return 0


# ---------------- pairing (peer -> PadDesk host) ----------------

def do_pair(identity: dict, host: str, port: int, pin: str, plain: bool, state: dict, state_path: str) -> dict:
    sock = open_socket(identity, host, port, plain, timeout=8.0)
    try:
        if not plain:
            cert_pub = peer_cert_pub_der(sock)
            if cert_pub:
                print("主机 TLS 证书指纹: %s" % fingerprint(cert_pub))
        lr = LineReader(sock)
        pair_id = "pair-" + secrets.token_hex(6)
        nonce_p = secrets.token_bytes(32)
        peer_pub = identity_pub(identity)
        req = message("pair.request", protoVersion=PROTO_VERSION, pairId=pair_id,
                      deviceId=identity["deviceId"], name=identity.get("name", "TestPeer"),
                      role=["peer", "display", "input"], capabilities=identity.get("caps", []),
                      publicKey=b64(peer_pub), nonce=b64(nonce_p), method="pin")
        write_json(sock, req)
        ch = lr.read(timeout=10)
        if ch is None:
            raise IOError("连接被关闭")
        if ch.get("type") != "pair.challenge":
            err = ch.get("error") or {}
            raise RuntimeError("配对被拒绝: %s %s" % (err.get("code", "PAD-NET-003"), err.get("message", "")))
        if ch.get("protoVersion", 0) != PROTO_VERSION:
            raise RuntimeError("协议版本不兼容: %s" % ch.get("protoVersion"))
        host_pub = unb64(ch.get("hostPublicKey", ""))
        host_fp = fingerprint(host_pub)
        nonce_h = unb64(ch.get("nonce", ""))
        print("主机: %s (%s) 指纹: %s" % (ch.get("hostName"), ch.get("hostDeviceId"), host_fp))
        if not plain:
            cert_pub = peer_cert_pub_der(sock)
            if cert_pub and cert_pub != host_pub:
                raise RuntimeError("主机证书公钥与配对公钥不一致")
        if not pin:
            pin = input("请输入 PadDesk 屏幕上的 6 位配对码: ").strip()
        if len(pin) != 6 or not pin.isdigit():
            raise RuntimeError("配对码必须是 6 位数字")
        proof = hmac_sha256(pin.encode("utf-8"), canonical(
            identity["deviceId"].encode("utf-8"), ch.get("hostDeviceId", "").encode("utf-8"),
            nonce_p, nonce_h, peer_pub, host_pub))
        write_json(sock, message("pair.prove", pairId=pair_id, deviceId=identity["deviceId"], proof=b64(proof)))
        print("已发送配对证明，等待 PadDesk 界面点击“允许”...")
        resp = lr.read(timeout=125)
        if resp is None:
            raise IOError("连接被关闭")
        if resp.get("type") != "pair.response":
            raise RuntimeError("意外响应: %s" % resp.get("type"))
        if not resp.get("ok"):
            err = resp.get("error") or {}
            raise RuntimeError("配对失败: %s %s" % (err.get("code", "PAD-NET-003"), err.get("message", "")))
        token = unb64(resp.get("token", ""))
        if len(token) != 32:
            raise RuntimeError("token 长度异常")
        host_id = resp.get("hostDeviceId") or ch.get("hostDeviceId")
        session_info = resp.get("session") or {}
        state.setdefault("peers", {})[host_id] = {
            "token": b64(token),
            "fingerprint": host_fp,
            "host": host,
            "port": session_info.get("controlPort") or port,
            "name": ch.get("hostName", "PadDesk"),
            "pairedAt": int(time.time() * 1000),
        }
        save_state(state_path, state)
        print("配对成功: host=%s fingerprint=%s controlPort=%s tls=%s token=%s..." % (
            host_id, host_fp, session_info.get("controlPort"), session_info.get("tls"), b64(token)[:8]))
        return state["peers"][host_id]
    finally:
        try:
            sock.close()
        except Exception:
            pass


# ---------------- session client ----------------

class SessionConn:
    def __init__(self, sock, host_id: str, session_id: str = None):
        self.sock = sock
        self.host_id = host_id
        self.session_id = session_id
        self.lr = LineReader(sock)
        self.inbox = []
        self.cond = threading.Condition()
        self.closed = False
        self.reader = threading.Thread(target=self._read_loop, daemon=True)
        self.reader.start()

    def _read_loop(self):
        try:
            while True:
                msg = self.lr.read()
                if msg is None:
                    break
                if msg.get("type") == "ping":
                    self.send(message("pong", id=msg.get("id", ""), sessionId=self.session_id))
                    continue
                if msg.get("type") == "rpc.request":
                    self._answer_rpc(msg)
                    continue
                with self.cond:
                    self.inbox.append(msg)
                    self.cond.notify_all()
        except Exception:
            pass
        finally:
            with self.cond:
                self.closed = True
                self.cond.notify_all()

    def send(self, obj: dict):
        write_json(self.sock, obj)

    def _answer_rpc(self, msg):
        mid = msg.get("id", "")
        method = msg.get("method", "")
        payload = msg.get("payload") or {}
        if method == "net.echo":
            self.send(message("rpc.response", id=mid, sessionId=self.session_id, ok=True,
                              result={"echo": payload, "peerId": "lan-test-peer"}))
        elif method == "device.info":
            self.send(message("rpc.response", id=mid, sessionId=self.session_id, ok=True,
                              result={"deviceId": "lan-test-peer", "name": "TestPeer", "version": "0.1.0",
                                      "capabilities": [{"id": "net.echo", "version": "1.0.0"}]}))
        else:
            self.send(message("rpc.error", id=mid, sessionId=self.session_id, ok=False,
                              error={"code": "PAD-CAP-001", "message": "capability not available: " + method,
                                     "retryable": False}))

    def wait(self, mtype=None, msg_id=None, timeout=10.0, predicate=None):
        deadline = time.time() + timeout
        with self.cond:
            while True:
                for i, m in enumerate(self.inbox):
                    if mtype is not None and m.get("type") != mtype:
                        continue
                    if msg_id is not None and m.get("id") != msg_id:
                        continue
                    if predicate is not None and not predicate(m):
                        continue
                    return self.inbox.pop(i)
                remaining = deadline - time.time()
                if remaining <= 0 or self.closed:
                    return None
                self.cond.wait(remaining)

    def rpc(self, method: str, payload=None, msg_id=None, timeout=10.0):
        msg_id = msg_id or ("rpc-" + secrets.token_hex(4))
        self.send(message("rpc.request", id=msg_id, sessionId=self.session_id,
                          method=method, payload=payload or {}))
        resp = self.wait(timeout=timeout, predicate=lambda m: m.get("id") == msg_id and m.get("type") in ("rpc.response", "rpc.error"))
        return resp

    def close(self):
        try:
            self.send(message("bye", sessionId=self.session_id))
        except Exception:
            pass
        try:
            self.sock.close()
        except Exception:
            pass


def handshake(identity: dict, host: str, port: int, plain: bool, peer: dict = None,
              proto_version: int = PROTO_VERSION, bad_auth: bool = False):
    """Return (SessionConn, error_dict). 两轮 hello 握手。"""
    sock = open_socket(identity, host, port, plain, timeout=8.0)
    try:
        lr = LineReader(sock)
        nonce_p = secrets.token_bytes(32)
        hello1 = message("hello", protoVersion=proto_version, deviceId=identity["deviceId"],
                         name=identity.get("name", "TestPeer"), sessionNonce=b64(nonce_p),
                         role=["peer", "display", "input"], capabilities=identity.get("caps", []), auth="")
        write_json(sock, hello1)
        w1 = lr.read(timeout=8)
        if w1 is None:
            return None, {"code": "PAD-NET-002", "message": "connection closed"}
        if not w1.get("ok"):
            return None, w1.get("error") or {"code": "PAD-NET-003", "message": "welcome error"}
        if w1.get("protoVersion", 0) != PROTO_VERSION:
            return None, {"code": "PAD-NET-004", "message": "protocol mismatch"}
        host_id = w1.get("hostDeviceId", "")
        if peer is not None:
            expected_host = peer.get("hostDeviceId")
            if expected_host and host_id != expected_host:
                return None, {"code": "PAD-NET-003", "message": "host identity mismatch"}
            if not plain:
                cert_pub = peer_cert_pub_der(sock)
                if cert_pub is not None and fingerprint(cert_pub) != peer.get("fingerprint"):
                    return None, {"code": "PAD-NET-003", "message": "certificate fingerprint mismatch"}
        nonce_h = unb64(w1.get("sessionNonce", ""))
        token = unb64(peer.get("token", "")) if peer else b""
        auth = hmac_sha256(token, canonical(identity["deviceId"].encode("utf-8"), host_id.encode("utf-8"),
                                            nonce_p, nonce_h, int_bytes(PROTO_VERSION)))
        if bad_auth:
            auth = bytes([auth[0] ^ 0xFF]) + auth[1:]
        hello2 = message("hello", protoVersion=PROTO_VERSION, deviceId=identity["deviceId"],
                         name=identity.get("name", "TestPeer"), sessionNonce=b64(nonce_p),
                         role=["peer", "display", "input"], capabilities=identity.get("caps", []), auth=b64(auth))
        write_json(sock, hello2)
        w2 = lr.read(timeout=8)
        if w2 is None:
            return None, {"code": "PAD-NET-002", "message": "connection closed"}
        if not w2.get("ok"):
            return None, w2.get("error") or {"code": "PAD-NET-003", "message": "auth failed"}
        session_id = w2.get("sessionId", "")
        sock.settimeout(None)
        # 把已读缓冲交给 SessionConn：LineReader 可能已多读，需要保留
        conn = SessionConn.__new__(SessionConn)
        conn.sock = sock
        conn.host_id = host_id
        conn.session_id = session_id
        conn.lr = lr
        conn.inbox = []
        conn.cond = threading.Condition()
        conn.closed = False
        conn.reader = threading.Thread(target=conn._read_loop, daemon=True)
        conn.reader.start()
        return conn, {"hostId": host_id, "sessionId": session_id,
                      "hostName": w1.get("hostName"), "capabilities": w2.get("capabilities"),
                      "heartbeatMs": w2.get("heartbeatMs")}
    except Exception as e:
        try:
            sock.close()
        except Exception:
            pass
        return None, {"code": "PAD-NET-001", "message": str(e)}


def find_peer(state: dict, host: str, port: int, host_id: str = None):
    peers = state.get("peers", {})
    if host_id and host_id in peers:
        p = dict(peers[host_id])
        return host_id, p
    for pid, p in peers.items():
        if p.get("host") == host and int(p.get("port", 0)) == int(port):
            return pid, dict(p)
    if len(peers) == 1:
        pid, p = next(iter(peers.items()))
        return pid, dict(p)
    return None, None


# ---------------- stream helper (peer -> host) ----------------

def stream_open(conn: SessionConn, identity: dict, host: str, port: int, plain: bool, kind: str, params=None):
    msg_id = "so-" + secrets.token_hex(4)
    conn.send(message("stream.open", id=msg_id, sessionId=conn.session_id, kind=kind, params=params or {}))
    resp = conn.wait(timeout=10, predicate=lambda m: m.get("id") == msg_id and m.get("type") in ("stream.accept", "stream.reject"))
    if resp is None:
        raise RuntimeError("stream.open 超时")
    if resp.get("type") == "stream.reject":
        err = resp.get("error") or {}
        raise RuntimeError("stream.open 被拒绝: %s %s" % (err.get("code"), err.get("message")))
    if not resp.get("ok", True):
        err = resp.get("error") or {}
        raise RuntimeError("stream.open 失败: %s %s" % (err.get("code"), err.get("message")))
    stream_id = str(resp.get("streamId"))
    token = resp.get("token", "")
    s_port = int(resp.get("controlPort") or port)
    s_tls = bool(resp.get("tls", not plain))
    sock = socket.create_connection((host, s_port), timeout=8.0)
    if s_tls and not plain:
        # 复用 TLS 客户端包装
        s_ident = identity
        tmpdir = tempfile.mkdtemp(prefix="paddesk-stream-")
        cert_path = os.path.join(tmpdir, "cert.pem")
        key_path = os.path.join(tmpdir, "key.pem")
        with open(cert_path, "w", encoding="ascii") as f:
            f.write(s_ident["certPem"])
        with open(key_path, "w", encoding="ascii") as f:
            f.write(s_ident["keyPem"])
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(cert_path, key_path)
        sock = ctx.wrap_socket(sock, server_hostname=host)
    write_json(sock, message("stream.attach", streamId=stream_id, token=token))
    lr = LineReader(sock)
    ack = lr.read(timeout=8)
    if ack is None or not ack.get("ok"):
        sock.close()
        err = (ack or {}).get("error") or {}
        raise RuntimeError("stream.attach 被拒绝: %s %s" % (err.get("code"), err.get("message")))
    return {"streamId": stream_id, "streamNum": int(stream_id), "sock": sock, "seq": 0,
            "headerBytes": resp.get("headerBytes", STREAM_HEADER), "maxFrameBytes": resp.get("maxFrameBytes", MAX_FRAME)}


def send_frame(st, payload: bytes, flags: int = 0):
    st["seq"] += 1
    header = struct.pack(">HBBIIQI", STREAM_MAGIC, PROTO_VERSION, flags, st["streamNum"],
                         st["seq"], int(time.time() * 1000), len(payload))
    st["sock"].sendall(header + payload)


# ---------------- subcommands ----------------

def cmd_pair(args):
    state = load_state(args.state)
    identity = ensure_identity(state, args.name or "TestPeer")
    save_state(args.state, state)
    print("本机对端身份: %s (%s) 指纹: %s" % (identity["name"], identity["deviceId"], identity_fp(identity)))
    try:
        do_pair(identity, args.host, args.port, args.pin or "", args.plain, state, args.state)
        return 0
    except Exception as e:
        print("配对失败: %s" % e)
        return 1


def cmd_probe(args):
    state = load_state(args.state)
    identity = state.get("identity") or ensure_identity(state, "TestPeer")
    host_id, peer = find_peer(state, args.host, args.port)
    if peer is None:
        print("没有保存的对端 token，请先执行 pair")
        return 2
    peer["hostDeviceId"] = host_id
    conn, info = handshake(identity, args.host, args.port, args.plain, peer, proto_version=args.proto,
                           bad_auth=args.bad_auth)
    if conn is None:
        print("握手失败: %s %s" % (info.get("code"), info.get("message")))
        return 1
    print("握手成功: sessionId=%s host=%s(%s) capabilities=%s" % (
        info.get("sessionId"), info.get("hostName"), info.get("hostId"), info.get("capabilities")))
    conn.close()
    return 0


def cmd_session(args):
    state = load_state(args.state)
    identity = state.get("identity")
    if not identity:
        print("请先执行 pair 生成身份与 token")
        return 2
    host_id, peer = find_peer(state, args.host, args.port)
    if peer is None:
        print("没有保存的对端 token，请先执行 pair")
        return 2
    peer["hostDeviceId"] = host_id
    conn, info = handshake(identity, args.host, args.port, args.plain, peer)
    if conn is None:
        print("握手失败: %s %s" % (info.get("code"), info.get("message")))
        return 1
    print("会话已建立: sessionId=%s host=%s" % (info.get("sessionId"), info.get("hostId")))
    stream = None
    print("命令: rpc <method> [json] | ping | stream-open <kind> | frame <n> <bytes> | flood <n> <bytes> | close-stream | quit")
    for line in sys.stdin:
        parts = line.strip().split(" ", 2)
        if not parts or not parts[0]:
            continue
        cmd = parts[0]
        if cmd == "quit":
            break
        if cmd == "rpc":
            payload = json.loads(parts[2]) if len(parts) > 2 else {}
            resp = conn.rpc(parts[1] if len(parts) > 1 else "device.info", payload)
            print(json.dumps(resp, ensure_ascii=False, indent=2))
        elif cmd == "ping":
            pid = "p-" + secrets.token_hex(3)
            conn.send(message("ping", id=pid, sessionId=conn.session_id))
            print(json.dumps(conn.wait(mtype="pong", timeout=5), ensure_ascii=False))
        elif cmd == "stream-open":
            stream = stream_open(conn, identity, args.host, args.port, args.plain, parts[1] if len(parts) > 1 else "test")
            print("流已建立: streamId=%s" % stream["streamId"])
        elif cmd in ("frame", "flood"):
            if stream is None:
                print("请先 stream-open")
                continue
            n = int(parts[1]) if len(parts) > 1 else 1
            size = int(parts[2]) if len(parts) > 2 else 1024
            payload = os.urandom(min(size, stream["maxFrameBytes"]))
            for _ in range(n):
                send_frame(stream, payload)
            print("已发送 %d 帧 x %d 字节" % (n, len(payload)))
        elif cmd == "close-stream":
            if stream:
                try:
                    stream["sock"].close()
                except Exception:
                    pass
                conn.send(message("stream.close", streamId=stream["streamId"], sessionId=conn.session_id))
                stream = None
                print("流已关闭")
    if stream:
        try:
            stream["sock"].close()
        except Exception:
            pass
    conn.close()
    return 0


def cmd_test(args):
    state = load_state(args.state)
    identity = state.get("identity")
    if not identity:
        print("请先执行 pair 生成身份与 token")
        return 2
    host_id, peer = find_peer(state, args.host, args.port)
    if peer is None:
        print("没有保存的对端 token，请先执行 pair")
        return 2
    peer["hostDeviceId"] = host_id
    results = []

    def check(name, ok, detail=""):
        results.append((name, ok))
        print("[%s] %s%s" % ("PASS" if ok else "FAIL", name, (" - " + str(detail)) if detail else ""))

    conn, info = handshake(identity, args.host, args.port, args.plain, peer)
    if conn is None:
        check("会话握手", False, "%s %s" % (info.get("code"), info.get("message")))
        return 1
    check("会话握手", True, "sessionId=%s" % info.get("sessionId"))

    r = conn.rpc("device.info")
    check("RPC device.info", bool(r and r.get("type") == "rpc.response" and r.get("ok")),
          (r or {}).get("result", r))

    echo_payload = {"hello": "paddesk", "n": 42}
    r = conn.rpc("net.echo", echo_payload)
    ok = bool(r and r.get("type") == "rpc.response" and (r.get("result") or {}).get("echo") == echo_payload)
    check("RPC net.echo", ok, r)

    rid = "dup-" + secrets.token_hex(3)
    r1 = conn.rpc("net.echo", {"k": 1}, msg_id=rid)
    r2 = conn.rpc("net.echo", {"k": 1}, msg_id=rid)
    check("RPC 幂等缓存", r1 is not None and r2 is not None and r1.get("result") == r2.get("result"))

    r = conn.rpc("input.inject.tap", {"x": 10, "y": 10})
    code = ((r or {}).get("error") or {}).get("code")
    check("未知能力返回 PAD-CAP-001", (r or {}).get("type") == "rpc.error" and code == "PAD-CAP-001", code)

    # 流通道 + 背压
    try:
        st = stream_open(conn, identity, args.host, args.port, args.plain, "test", {"note": "lan-test-peer"})
        check("流通道打开并 attach", True, "streamId=%s" % st["streamId"])
        payload = os.urandom(1024)
        for _ in range(4):
            send_frame(st, payload)
        check("流通道发送 4 帧", True)
        flood = max(args.flood, 32)
        for _ in range(flood):
            send_frame(st, payload)
        pause = conn.wait(mtype="stream.pause", timeout=5)
        check("背压触发 stream.pause", pause is not None, pause)
        # 继续发送触发拥塞（pausedDrops > 8）
        for _ in range(16):
            send_frame(st, payload)
        time.sleep(0.3)
        try:
            st["sock"].close()
        except Exception:
            pass
        conn.send(message("stream.close", streamId=st["streamId"], sessionId=conn.session_id))
        r = conn.rpc("net.echo", {"after": "stream"})
        check("流拥塞后控制通道仍可用", bool(r and r.get("type") == "rpc.response"))
    except Exception as e:
        check("流通道", False, str(e))

    # 协议版本不兼容
    conn_bad, info_bad = handshake(identity, args.host, args.port, args.plain, peer, proto_version=99)
    check("版本不兼容返回 PAD-NET-004", conn_bad is None and info_bad.get("code") == "PAD-NET-004",
          "%s %s" % (info_bad.get("code"), info_bad.get("message")))

    # 错误认证
    conn_bad, info_bad = handshake(identity, args.host, args.port, args.plain, peer, bad_auth=True)
    check("错误认证被拒绝 PAD-NET-003", conn_bad is None and info_bad.get("code") == "PAD-NET-003",
          "%s %s" % (info_bad.get("code"), info_bad.get("message")))

    conn.close()
    passed = sum(1 for _, ok in results if ok)
    print("结果: %d/%d 通过" % (passed, len(results)))
    return 0 if passed == len(results) else 1


# ---------------- mock host (simulates PadDesk host for testing PadDesk client side) ----------------

class MockHost:
    def __init__(self, identity: dict, port: int, plain: bool, fixed_pin: str = None):
        self.identity = identity
        self.port = port
        self.plain = plain
        self.fixed_pin = fixed_pin
        self.pub_der = identity_pub(identity)
        self.secrets = {}          # peerId -> token bytes
        self.pending_streams = {}  # streamId -> dict
        self.lock = threading.Lock()
        self.stream_counter = 0
        self.sessions = {}

    def serve(self):
        if self.plain:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", self.port))
            srv.listen(16)
            cleanup = None
        else:
            ctx, cleanup = tls_server_context(self.identity)
            raw = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            raw.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            raw.bind(("0.0.0.0", self.port))
            raw.listen(16)
            srv = ctx.wrap_socket(raw, server_side=True)
        actual = srv.getsockname()[1]
        print("MockHost 已启动: %s (%s) 指纹=%s 端口=%d tls=%s" % (
            self.identity["name"], self.identity["deviceId"], identity_fp(self.identity), actual, not self.plain))
        print("在 PadDesk 上打开“局域网”→“配对新设备”，输入 127.0.0.1:%d（或局域网 IP）" % actual)
        while True:
            try:
                conn, addr = srv.accept()
            except Exception as e:
                print("accept 结束: %s" % e)
                break
            threading.Thread(target=self.handle, args=(conn, addr), daemon=True).start()

    def handle(self, sock, addr):
        try:
            sock.settimeout(130)
            lr = LineReader(sock)
            first = lr.read(timeout=30)
            if first is None:
                return
            t = first.get("type")
            if t == "pair.request":
                self.handle_pair(sock, lr, first)
            elif t == "hello":
                self.handle_session(sock, lr, first)
            elif t == "stream.attach":
                self.handle_stream_attach(sock, lr, first)
            else:
                write_json(sock, message("error", error={"code": "PAD-NET-004", "message": "unknown message"}))
        except Exception as e:
            print("[mock-host] 连接处理异常: %s" % e)
        finally:
            try:
                sock.close()
            except Exception:
                pass

    def handle_pair(self, sock, lr, req):
        pair_id = req.get("pairId", "")
        peer_id = req.get("deviceId", "")
        peer_name = req.get("name", "Peer")
        if req.get("protoVersion", 0) != PROTO_VERSION:
            write_json(sock, message("pair.response", pairId=pair_id, ok=False, hostDeviceId=self.identity["deviceId"],
                                     error={"code": "PAD-NET-004", "message": "protocol version not supported", "retryable": False}))
            return
        peer_pub = unb64(req.get("publicKey", ""))
        nonce_p = unb64(req.get("nonce", ""))
        if len(nonce_p) != 32 or not peer_pub:
            write_json(sock, message("pair.response", pairId=pair_id, ok=False, hostDeviceId=self.identity["deviceId"],
                                     error={"code": "PAD-NET-003", "message": "invalid pairing request", "retryable": False}))
            return
        pin = self.fixed_pin or ("%06d" % secrets.randbelow(1000000))
        nonce_h = secrets.token_bytes(32)
        print("\n[配对请求] %s (%s) 指纹=%s" % (peer_name, peer_id, fingerprint(peer_pub)))
        print("[配对请求] PIN 码: %s   （在 PadDesk 输入此 PIN 并确认；60 秒内有效）" % pin)
        write_json(sock, message("pair.challenge", pairId=pair_id, protoVersion=PROTO_VERSION, hostDeviceId=self.identity["deviceId"],
                                 hostName=self.identity["name"], hostPublicKey=b64(self.pub_der),
                                 nonce=b64(nonce_h), method="pin", expiresInMs=60000))
        prove = lr.read(timeout=65)
        if prove is None or prove.get("type") != "pair.prove":
            print("[配对] 未收到证明或已超时")
            return
        expected = hmac_sha256(pin.encode("utf-8"), canonical(
            peer_id.encode("utf-8"), self.identity["deviceId"].encode("utf-8"),
            nonce_p, nonce_h, peer_pub, self.pub_der))
        got = unb64(prove.get("proof", ""))
        if not hmac.compare_digest(expected, got):
            print("[配对] PIN 证明校验失败")
            write_json(sock, message("pair.response", pairId=pair_id, ok=False, hostDeviceId=self.identity["deviceId"],
                                     error={"code": "PAD-NET-003", "message": "invalid pairing proof", "retryable": False}))
            return
        token = secrets.token_bytes(32)
        self.secrets[peer_id] = token
        caps = []
        for item in req.get("capabilities") or []:
            cid = item.get("id") if isinstance(item, dict) else str(item)
            if cid:
                caps.append(cid)
        write_json(sock, message("pair.response", pairId=pair_id, ok=True, hostDeviceId=self.identity["deviceId"],
                                 token=b64(token), scope={"capabilities": caps, "expiresAt": None},
                                 session={"controlPort": self.port, "tls": not self.plain}))
        print("[配对] 已接受 %s 的配对，token=%s..." % (peer_id, b64(token)[:8]))

    def handle_session(self, sock, lr, first):
        peer_id = first.get("deviceId", "")
        nonce_p = unb64(first.get("sessionNonce", ""))
        if first.get("protoVersion", 0) != PROTO_VERSION:
            write_json(sock, message("welcome", ok=False, error={"code": "PAD-NET-004", "message": "protocol version not supported", "retryable": False}))
            return
        token = self.secrets.get(peer_id)
        if token is None:
            write_json(sock, message("welcome", ok=False, error={"code": "PAD-NET-003", "message": "peer is not paired", "retryable": False}))
            return
        if first.get("auth", ""):
            write_json(sock, message("welcome", ok=False, error={"code": "PAD-NET-003", "message": "two-step hello required", "retryable": False}))
            return
        nonce_h = secrets.token_bytes(32)
        write_json(sock, message("welcome", ok=True, challenge=True, hostDeviceId=self.identity["deviceId"],
                                 hostName=self.identity["name"], sessionNonce=b64(nonce_h),
                                 protoVersion=PROTO_VERSION, capabilities=self.caps(), heartbeatMs=5000))
        second = lr.read(timeout=10)
        if second is None or second.get("type") != "hello":
            return
        expected = hmac_sha256(token, canonical(
            peer_id.encode("utf-8"), self.identity["deviceId"].encode("utf-8"),
            nonce_p, nonce_h, int_bytes(PROTO_VERSION)))
        if not hmac.compare_digest(expected, unb64(second.get("auth", ""))):
            write_json(sock, message("welcome", ok=False, error={"code": "PAD-NET-003", "message": "authentication failed", "retryable": False}))
            return
        session_id = "sess-" + secrets.token_hex(8)
        self.sessions[session_id] = sock
        write_json(sock, message("welcome", ok=True, sessionId=session_id, hostDeviceId=self.identity["deviceId"],
                                 protoVersion=PROTO_VERSION, capabilities=["device.info", "net.echo"], heartbeatMs=5000))
        print("[会话] %s 已连接 sessionId=%s" % (peer_id, session_id))
        last_ping = time.time()
        while True:
            try:
                msg = lr.read(timeout=1)
            except socket.timeout:
                msg = None
            except Exception:
                break
            if msg is None:
                if sock.gettimeout() is not None and time.time() - last_ping > 5:
                    write_json(sock, message("ping", id="hb-" + secrets.token_hex(3), sessionId=session_id))
                    last_ping = time.time()
                continue
            t = msg.get("type")
            if t == "ping":
                write_json(sock, message("pong", id=msg.get("id", ""), sessionId=session_id))
            elif t == "bye":
                print("[会话] %s 主动断开" % peer_id)
                return
            elif t == "rpc.request":
                self.handle_rpc(sock, peer_id, session_id, msg)
            elif t == "stream.open":
                self.handle_stream_open(sock, peer_id, session_id, msg)
            elif t == "stream.close":
                print("[流] 对端关闭流 %s" % msg.get("streamId"))
            elif t in ("rpc.response", "rpc.error"):
                print("[会话] 收到 RPC 响应: %s" % json.dumps(msg, ensure_ascii=False))
        sock.close()

    def caps(self):
        return [{"id": "device.info", "version": "1.0.0"}, {"id": "net.echo", "version": "1.0.0"}]

    def handle_rpc(self, sock, peer_id, session_id, msg):
        mid = msg.get("id", "")
        method = msg.get("method", "")
        payload = msg.get("payload") or {}
        print("[RPC] %s -> %s %s" % (peer_id, method, json.dumps(payload, ensure_ascii=False)[:120]))
        if method == "device.info":
            write_json(sock, message("rpc.response", id=mid, sessionId=session_id, ok=True,
                                     result={"deviceId": self.identity["deviceId"], "name": self.identity["name"],
                                             "version": "mock-host", "fingerprint": identity_fp(self.identity),
                                             "capabilities": self.caps()}))
        elif method == "net.echo":
            write_json(sock, message("rpc.response", id=mid, sessionId=session_id, ok=True,
                                     result={"echo": payload, "peerId": peer_id}))
        else:
            write_json(sock, message("rpc.error", id=mid, sessionId=session_id, ok=False,
                                     error={"code": "PAD-CAP-001", "message": "capability not available: " + method, "retryable": False}))

    def handle_stream_open(self, sock, peer_id, session_id, msg):
        mid = msg.get("id", "")
        with self.lock:
            self.stream_counter += 1
            num = self.stream_counter
            stream_id = str(num)
            token = secrets.token_hex(16)
            self.pending_streams[stream_id] = {"num": num, "token": token, "session_id": session_id,
                                                "kind": msg.get("kind", "file"), "frames": 0, "paused": False}
        print("[流] 对端请求打开流 kind=%s -> streamId=%s" % (msg.get("kind"), stream_id))
        write_json(sock, message("stream.accept", id=mid, sessionId=session_id, streamId=stream_id, token=token,
                                 controlPort=self.port, tls=not self.plain, headerBytes=STREAM_HEADER, maxFrameBytes=MAX_FRAME))

    def handle_stream_attach(self, sock, lr, first):
        stream_id = first.get("streamId", "")
        token = first.get("token", "")
        with self.lock:
            ps = self.pending_streams.pop(stream_id, None)
        if ps is None or ps["token"] != token:
            write_json(sock, message("stream.reject", ok=False, error={"code": "PAD-NET-003", "message": "invalid stream token", "retryable": False}))
            return
        write_json(sock, message("stream.accept", ok=True, streamId=stream_id))
        sock.settimeout(30)
        frames = 0
        total = 0
        while True:
            hdr = lr.read_exact(STREAM_HEADER)
            if hdr is None:
                break
            magic, version, flags, sid, seq, ts, plen = struct.unpack(">HBBIIQI", hdr)
            if magic != STREAM_MAGIC or version != PROTO_VERSION or sid != ps["num"] or plen > MAX_FRAME:
                print("[流] 帧头非法: magic=%x version=%s sid=%s len=%s" % (magic, version, sid, plen))
                break
            data = lr.read_exact(plen) if plen else b""
            if data is None:
                break
            frames += 1
            total += plen
            if frames == 9 and not ps.get("paused"):
                ps["paused"] = True
                ss = self.sessions.get(ps["session_id"])
                if ss is not None:
                    try:
                        write_json(ss, message("stream.pause", streamId=stream_id, sessionId=ps["session_id"], reason="backpressure"))
                    except Exception:
                        pass
            if frames == 1 or frames % 10 == 0:
                print("[流] streamId=%s 已接收 %d 帧 / %d 字节 (last seq=%d flags=%d)" % (stream_id, frames, total, seq, flags))
        print("[流] streamId=%s 结束，共 %d 帧 / %d 字节" % (stream_id, frames, total))


def cmd_mock_host(args):
    state = load_state(args.state)
    identity = ensure_identity(state, args.name or "MockPC")
    save_state(args.state, state)
    host = MockHost(identity, args.port, args.plain, args.fixed_pin)
    try:
        host.serve()
    except KeyboardInterrupt:
        print("\nMockHost 已停止")
    return 0


def main():
    ap = argparse.ArgumentParser(description="PadDesk LAN Protocol v1 测试对端")
    ap.add_argument("--state", default=DEFAULT_STATE, help="身份与 token 存储文件")
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("discover", help="UDP 45892 发现 PadDesk")
    p.add_argument("--timeout", type=float, default=4.0)
    p.add_argument("--broadcast", default=None)
    p.set_defaults(func=cmd_discover)

    p = sub.add_parser("pair", help="向 PadDesk 发起 PIN 配对")
    p.add_argument("host")
    p.add_argument("port", type=int)
    p.add_argument("--pin", default=None)
    p.add_argument("--name", default=None)
    p.add_argument("--plain", action="store_true")
    p.set_defaults(func=cmd_pair)

    p = sub.add_parser("probe", help="尝试握手（验证撤销/版本/认证）")
    p.add_argument("host")
    p.add_argument("port", type=int)
    p.add_argument("--plain", action="store_true")
    p.add_argument("--proto", type=int, default=PROTO_VERSION)
    p.add_argument("--bad-auth", action="store_true")
    p.set_defaults(func=cmd_probe)

    p = sub.add_parser("session", help="建立会话并进入交互命令行")
    p.add_argument("host")
    p.add_argument("port", type=int)
    p.add_argument("--plain", action="store_true")
    p.set_defaults(func=cmd_session)

    p = sub.add_parser("test", help="脚本化协议自测")
    p.add_argument("host")
    p.add_argument("port", type=int)
    p.add_argument("--plain", action="store_true")
    p.add_argument("--flood", type=int, default=32)
    p.set_defaults(func=cmd_test)

    p = sub.add_parser("mock-host", help="模拟 PadDesk 主机（测试 PadDesk 主动配对/连接/RPC/流）")
    p.add_argument("--port", type=int, default=45893)
    p.add_argument("--name", default="MockPC")
    p.add_argument("--plain", action="store_true")
    p.add_argument("--fixed-pin", default=None, help="固定 PIN（仅本地自测用）")
    p.set_defaults(func=cmd_mock_host)

    args = ap.parse_args()
    sys.exit(args.func(args))


if __name__ == "__main__":
    main()
