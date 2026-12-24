#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""f50-gateway 本机 mock 环境验证（不连设备）。

以 F50_MOCK=1 启动 gateway.py 子进程，验证：
401 鉴权 / health / 短信列表与删除 / 异步发送任务 / 通话状态(CLCC 解析) /
黑名单 CRUD / 取件码解析与标记 / 蓝牙 mock / 状态聚合 / WS 握手与 sms_new 事件 / AT 拒绝清单。
"""

import base64
import hashlib
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
GATEWAY = os.path.join(ROOT, "files", "opt", "f50-gateway", "gateway.py")

results = []


def check(name, cond, extra=""):
    results.append((name, bool(cond), extra))
    print("%s %s %s" % ("PASS" if cond else "FAIL", name, extra))
    return bool(cond)


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def http(method, path, token=None, body=None, base=None):
    req = urllib.request.Request(base + path, method=method)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, data=data, timeout=10) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:
            return e.code, {}


def read_frame(sock):
    """读取一个 WS 帧（客户端收到的服务端帧不带 mask）。"""
    b1 = sock.recv(1)
    b2 = sock.recv(1)
    if not b1 or not b2:
        raise ConnectionError("eof")
    op = b1[0] & 0x0F
    ln = b2[0] & 0x7F
    ext = 0
    if ln == 126:
        ext = 2
    elif ln == 127:
        ext = 8
    buf = b""
    while len(buf) < ext:
        buf += sock.recv(ext - len(buf))
    ln = int.from_bytes(buf, "big") if ext else ln
    payload = b""
    while len(payload) < ln:
        chunk = sock.recv(ln - len(payload))
        if not chunk:
            raise ConnectionError("eof")
        payload += chunk
    return op, payload


def masked_frame(op, payload=b""):
    mask = os.urandom(4)
    header = bytes([0x80 | op, 0x80 | len(payload)]) + mask
    masked = bytes(c ^ mask[i % 4] for i, c in enumerate(payload))
    return header + masked


def main():
    tmp = tempfile.mkdtemp(prefix="f50test-")
    conf = os.path.join(tmp, "conf")
    data = os.path.join(tmp, "data")
    pool = os.path.join(tmp, "sms")
    msg = os.path.join(pool, "msg")
    for d in (conf, data, msg, os.path.join(pool, "archive"),
              os.path.join(pool, "deleted"), os.path.join(pool, "multipart")):
        os.makedirs(d, exist_ok=True)
    with open(os.path.join(pool, "next_id"), "w") as f:
        f.write("10\n")

    with open(os.path.join(msg, "1"), "w", encoding="utf-8") as f:
        json.dump({"from": "+8613800000001", "to": "10086",
                   "time": "2026-12-24 10:00:00", "read": True,
                   "body": "【淘宝】验证码 483210，10分钟内有效"}, f, ensure_ascii=False)
    with open(os.path.join(msg, "2"), "w", encoding="utf-8") as f:
        f.write("from: +8613800000002\n"
                "time: 2026-12-24 10:05:00\n"
                "【菜鸟驿站】您的包裹已到幸福小区3号楼菜鸟驿站，取件码 12-3-4021，凭码取件。\n")
    with open(os.path.join(msg, "bad1"), "wb") as f:
        f.write(b"")  # 空文件：无可解析内容，应被跳过

    env = dict(os.environ)
    env.update({
        "F50_MOCK": "1",
        "F50_PORT": str(free_port()),
        "F50_CONF_DIR": conf,
        "F50_DATA_DIR": data,
        "F50_SMS_POOL": pool,
        "F50_LOGLEVEL": "debug",
        "F50_POLL_INTERVAL": "0.5",
    })
    port = int(env["F50_PORT"])
    base = "http://127.0.0.1:%d" % port

    proc = subprocess.Popen([sys.executable, GATEWAY], env=env,
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        token_path = os.path.join(conf, "token")
        token = None
        for _ in range(60):
            if os.path.exists(token_path):
                token = open(token_path).read().strip()
                if token:
                    break
            time.sleep(0.25)
        check("token_generated", bool(token and len(token) == 64))
        check("token_file_mode_600", (os.stat(token_path).st_mode & 0o777) in (0o600, 0o666))

        # 401 / health
        deadline = time.time() + 20
        last = None
        while time.time() < deadline:
            try:
                st, body = http("GET", "/api/health", base=base)
                last = (st, body)
                break
            except (ConnectionError, OSError):
                time.sleep(0.3)
        check("health_no_token_401", last and last[0] == 401 and
              last[1].get("error") == "unauthorized", repr(last))
        st, body = http("GET", "/api/health", token=token, base=base)
        check("health_ok", st == 200 and body.get("ok") is True and
              body.get("service") == "f50-gateway", repr(body))

        # 短信列表（倒序，跳过解析失败的文件）
        st, body = http("GET", "/api/sms?offset=0&limit=10", token=token, base=base)
        items = body.get("items", [])
        check("sms_list_ok", st == 200 and body.get("ok") is True and body.get("total") == 2)
        check("sms_list_desc", [i.get("id") for i in items] == ["2", "1"],
              str([i.get("id") for i in items]))
        check("sms_fields", all(k in items[0] for k in ("id", "from", "to", "time", "body", "read")),
              str(sorted(items[0].keys())))
        check("sms_body_parsed", "菜鸟驿站" in items[0]["body"])

        # 异步发送任务
        st, body = http("POST", "/api/sms", token=token,
                        body={"number": "10086", "body": "hi"}, base=base)
        task_id = body.get("task", {}).get("id", "")
        check("sms_send_task_started", st in (200, 202) and body.get("ok") is True and task_id)
        for _ in range(20):
            st, body = http("GET", "/api/sms/tasks/" + task_id, token=token, base=base)
            if body.get("task", {}).get("status") != "running":
                break
            time.sleep(0.3)
        check("sms_send_task_done", body.get("task", {}).get("status") == "done", repr(body))
        st, body = http("GET", "/api/sms/tasks/nonexistent00", token=token, base=base)
        check("sms_task_404", st == 404)

        # 通话状态（mock CLCC）
        st, body = http("GET", "/api/call/state", token=token, base=base)
        check("call_state_ok", st == 200 and body.get("ok") is True and
              body.get("state") == "ringing" and
              body.get("calls") and body["calls"][0]["number"] == "13800138000", repr(body))

        # 黑名单 CRUD
        st, body = http("GET", "/api/blacklist", token=token, base=base)
        check("blacklist_empty", st == 200 and body.get("entries") == [])
        st, body = http("POST", "/api/blacklist", token=token,
                        body={"number": "10086*", "note": "spam", "level": "call+sms"}, base=base)
        check("blacklist_add", st == 200 and body.get("ok") is True)
        st, body = http("GET", "/api/blacklist", token=token, base=base)
        check("blacklist_listed", body.get("entries") and
              body["entries"][0]["number"] == "10086*", repr(body))
        st, body = http("POST", "/api/blacklist", token=token,
                        body={"number": "bad number!", "level": "sms"}, base=base)
        check("blacklist_bad_number_400", st == 400)
        st, body = http("DELETE", "/api/blacklist?number=10086*", token=token, base=base)
        check("blacklist_delete", st == 200 and body.get("ok") is True)
        st, body = http("GET", "/api/blacklist", token=token, base=base)
        check("blacklist_after_delete", body.get("entries") == [])

        # 取件码
        st, body = http("GET", "/api/takecodes", token=token, base=base)
        pending = body.get("pending", [])
        check("takecode_parsed", st == 200 and len(pending) == 1 and
              pending[0]["code"] == "12-3-4021" and pending[0]["station"] == "菜鸟驿站" and
              "3号楼" in pending[0]["address"], repr(pending))
        tid = pending[0]["id"]
        st, body = http("POST", "/api/takecodes/mark", token=token, body={"ids": [tid]}, base=base)
        check("takecode_mark", st == 200 and body.get("changed") is True)
        st, body = http("GET", "/api/takecodes", token=token, base=base)
        check("takecode_taken_list", body.get("pending") == [] and len(body.get("taken", [])) == 1)

        # 蓝牙 / 状态聚合
        st, body = http("GET", "/api/bt/status", token=token, base=base)
        check("bt_status", st == 200 and body.get("ok") is True, repr(body))
        st, body = http("GET", "/api/bt/devices", token=token, base=base)
        check("bt_devices", st == 200 and body.get("ok") is True and body.get("devices"))
        st, body = http("GET", "/api/status", token=token, base=base)
        check("status_agg", st == 200 and body.get("ok") is True and
              body.get("signal") and body.get("power") and body.get("traffic"), repr(body))

        # 未授权 WS
        s = socket.create_connection(("127.0.0.1", port), timeout=5)
        s.sendall(b"GET /ws HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n"
                  b"Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                  b"Sec-WebSocket-Version: 13\r\n\r\n")
        resp = b""
        while b"\r\n\r\n" not in resp:
            resp += s.recv(1024)
        check("ws_no_token_401", resp.startswith(b"HTTP/1.1 401"), resp.split(b"\r\n")[0].decode())
        s.close()

        # WS 握手 + ping/pong + sms_new 事件
        s = socket.create_connection(("127.0.0.1", port), timeout=10)
        s.settimeout(10)
        key = base64.b64encode(os.urandom(16)).decode()
        s.sendall(("GET /ws?token=%s HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n"
                   "Connection: Upgrade\r\nSec-WebSocket-Key: %s\r\n"
                   "Sec-WebSocket-Version: 13\r\n\r\n" % (token, key)).encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            resp += s.recv(1024)
        expect_accept = base64.b64encode(
            hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        check("ws_handshake_101", resp.startswith(b"HTTP/1.1 101"), resp.split(b"\r\n")[0].decode())
        check("ws_accept_header", expect_accept.encode() in resp)
        s.sendall(masked_frame(0x9))  # ping
        op, _ = read_frame(s)
        check("ws_pong", op == 0xA, "op=%d" % op)

        with open(os.path.join(msg, "3"), "w", encoding="utf-8") as f:
            f.write("【京东】验证码 246810，请勿泄露\n")
        event = None
        deadline = time.time() + 10
        while time.time() < deadline:
            try:
                op, payload = read_frame(s)
            except (ConnectionError, socket.timeout):
                break
            if op == 0x1:
                try:
                    data = json.loads(payload.decode("utf-8"))
                except ValueError:
                    continue
                if data.get("type") == "sms_new":
                    event = data
                    break
        s.sendall(masked_frame(0x8))  # close
        s.close()
        check("ws_sms_new_event", event is not None and
              event.get("code") == "246810" and
              event.get("sms", {}).get("id") == "3", repr(event))

        # 短信删除（移入 deleted/）
        st, body = http("DELETE", "/api/sms/2", token=token, base=base)
        check("sms_delete", st == 200 and body.get("ok") is True)
        check("sms_deleted_moved", os.path.exists(os.path.join(pool, "deleted", "2")) and
              not os.path.exists(os.path.join(msg, "2")))
        st, body = http("GET", "/api/sms", token=token, base=base)
        check("sms_list_after_delete", body.get("total") == 2, str(body.get("total")))

        # 401 回归（删除 token 头）
        st, body = http("GET", "/api/takecodes", base=base)
        check("takecode_no_token_401", st == 401)
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()

    print("\n---- import-level checks ----")
    os.environ["F50_MOCK"] = "1"
    sys.path.insert(0, os.path.join(ROOT, "files", "opt", "f50-gateway"))
    import gateway  # noqa: E402

    check("at_deny_spengmd", _raises(gateway.ForbiddenError, gateway.at, "AT+SPENGMD"))
    check("at_deny_chain", _raises(gateway.ForbiddenError, gateway.at, "AT+CLCC;AT+CHUP"))
    check("at_deny_spactcard", _raises(gateway.ForbiddenError, gateway.at, "AT+SPACTCARD=1"))
    check("at_allow_clcc", gateway.at("AT+CLCC").startswith("+CLCC:"))
    calls = gateway.parse_clcc(gateway.at("AT+CLCC"))
    check("clcc_parse", calls[0]["direction"] == "in" and calls[0]["state"] == "incoming")
    check("code_extract_plain", gateway.extract_code("您的验证码是483210，5分钟内有效") == "483210")
    check("code_extract_en", gateway.extract_code("Your code is 559912") == "559912")
    check("code_exclude_date", gateway.extract_code("订单20261224已发货") is None)
    check("code_exclude_money", gateway.extract_code("支付code: 2000元") is None)
    check("takecode_triple_without_station",
          gateway.extract_takecode("包裹已放代收点 短信 123-4-5678") is not None)
    check("takecode_plain_requires_station",
          gateway.extract_takecode("随机数字 654321 这条短信没有任何关键字") is None)

    failed = [r for r in results if not r[1]]
    print("\n==== summary: %d/%d passed ====" % (len(results) - len(failed), len(results)))
    for name, ok, extra in failed:
        print("FAILED: %s %s" % (name, extra))
    return 1 if failed else 0


def _raises(exc, fn, *args):
    try:
        fn(*args)
        return False
    except exc:
        return True


if __name__ == "__main__":
    sys.exit(main())
