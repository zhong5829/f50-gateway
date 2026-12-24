#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""f50-gateway: MU300(ZTE F50 改装机) 的 REST+WebSocket 网关服务。

纯 python3 标准库实现（OpenWrt 上需 python3-light + python3-urllib，
http.server 顶层 import urllib.parse/email，两者由 python3-urllib 包提供）。
仅监听局域网，为手机 App 提供短信 / 通话 / 蓝牙 / 监控 API。

可被环境变量覆盖的路径与开关（设备上均使用默认值，本地 mock 测试用）：
  F50_PORT / F50_LOGLEVEL   监听端口 / 日志级别（uci 之外的最高优先级）
  F50_CONF_DIR              配置目录（默认 /etc/f50-gateway，token、blacklist.json）
  F50_DATA_DIR              数据目录（默认 /opt/f50-gateway/data，takecodes/call_log/settings）
  F50_SMS_POOL              短信池（默认 /etc/mu300/sms）
  F50_MU300_AT              mu300-at 路径（默认 /opt/mu300/bin/mu300-at）
  F50_MU300_SMS             mu300-sms 命令（默认 mu300-sms）
  F50_UBUS                  ubus 命令（默认 ubus）
  F50_URC_LOG               URC 日志（默认 /run/mu300-at/urc/stty_nr0.log）
  F50_POLL_INTERVAL         短信池扫描间隔秒（默认 3）
  F50_MOCK=1                mock 外部命令，仅限本机测试，设备上绝不设置
"""

import base64
import hashlib
import hmac
import json
import logging
from logging.handlers import SysLogHandler
import os
import queue
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

VERSION = "0.1.0"
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
START_TS = time.time()

# ---------------------------------------------------------------------------
# 路径与配置
# ---------------------------------------------------------------------------

def _env(key, default):
    v = os.environ.get(key)
    return v if v not in (None, "") else default


APP_DIR = Path(_env("F50_APP_DIR", "/opt/f50-gateway"))
DATA_DIR = Path(_env("F50_DATA_DIR", str(APP_DIR / "data")))
CONF_DIR = Path(_env("F50_CONF_DIR", "/etc/f50-gateway"))
SMS_POOL = Path(_env("F50_SMS_POOL", "/etc/mu300/sms"))
SMS_MSG_DIR = SMS_POOL / "msg"
SMS_DELETED_DIR = SMS_POOL / "deleted"
OUTBOX_DIR = DATA_DIR / "outbox"

TOKEN_FILE = CONF_DIR / "token"
BLACKLIST_FILE = CONF_DIR / "blacklist.json"
SETTINGS_FILE = DATA_DIR / "settings.json"
TAKECODES_FILE = DATA_DIR / "takecodes.json"
CALL_LOG_FILE = DATA_DIR / "call_log.json"

MU300_AT = _env("F50_MU300_AT", "/opt/mu300/bin/mu300-at")
MU300_LED = _env("F50_MU300_LED", "/opt/mu300/bin/mu300-led")
MU300_SMS = _env("F50_MU300_SMS", "mu300-sms")
UBUS = _env("F50_UBUS", "ubus")
URC_LOG = _env("F50_URC_LOG", "/run/mu300-at/urc/stty_nr0.log")

MOCK = os.environ.get("F50_MOCK") == "1"
POLL_INTERVAL = float(_env("F50_POLL_INTERVAL", "3"))

VALID_LEVELS = ("call+sms", "call", "sms")

TOKEN = None  # main() 里加载/生成

# ---------------------------------------------------------------------------
# 日志：走 syslog（/dev/log），失败回退 stderr。不打印短信正文，只打长度。
# ---------------------------------------------------------------------------

logger = logging.getLogger("f50-gateway")


def setup_logging(level_name):
    level = {"warn": "warning"}.get(str(level_name or "info").lower(), str(level_name or "info").lower())
    logger.setLevel(getattr(logging, level.upper(), logging.INFO) if level.isalpha() else logging.INFO)
    for h in list(logger.handlers):
        logger.removeHandler(h)
    logger.propagate = False
    try:
        h = SysLogHandler(address="/dev/log", facility=SysLogHandler.LOG_DAEMON)
        h.setFormatter(logging.Formatter("f50-gateway: %(message)s"))
    except (OSError, AttributeError):
        h = logging.StreamHandler(sys.stderr)
        h.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(message)s"))
    logger.addHandler(h)


def log_info(msg):
    logger.info(msg)


def log_warn(msg):
    logger.warning(msg)


def log_error(msg):
    logger.error(msg)


# ---------------------------------------------------------------------------
# uci 配置（/etc/config/f50-gateway）读取：env > uci > 默认
# ---------------------------------------------------------------------------

def read_uci_config(path=Path("/etc/config/f50-gateway")):
    cfg = {}
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return cfg
    for m in re.finditer(r"^\s*option\s+(\S+)\s+(?:'([^']*)'|\"([^\"]*)\"|(\S+))", text, re.M):
        val = m.group(2)
        if val is None:
            val = m.group(3) if m.group(3) is not None else m.group(4)
        cfg[m.group(1)] = val
    return cfg


def resolve_port_and_level():
    cfg = read_uci_config()
    try:
        port = int(_env("F50_PORT", "") or cfg.get("port") or 9470)
    except ValueError:
        port = 9470
    level = _env("F50_LOGLEVEL", "") or cfg.get("loglevel") or "info"
    if not (1 <= port <= 65535):
        port = 9470
    return port, level


# ---------------------------------------------------------------------------
# token：首次启动生成 64 位 hex，写入 /etc/f50-gateway/token（0600）
# ---------------------------------------------------------------------------

def ensure_token():
    CONF_DIR.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(str(CONF_DIR), 0o700)
    except OSError:
        pass
    try:
        existing = TOKEN_FILE.read_text(encoding="ascii", errors="ignore").strip()
    except OSError:
        existing = ""
    if existing and re.fullmatch(r"[0-9a-fA-F]{64}", existing):
        return existing
    token = secrets.token_hex(32)  # 64 hex chars
    fd = os.open(str(TOKEN_FILE), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as f:
        f.write(token + "\n")
    try:
        os.chmod(str(TOKEN_FILE), 0o600)
    except OSError:
        pass
    log_info("token generated at %s" % TOKEN_FILE)
    return token


def check_token(supplied):
    if not supplied or not TOKEN:
        return False
    return hmac.compare_digest(str(supplied), TOKEN)


# ---------------------------------------------------------------------------
# 通用 JSON 存取（原子写）
# ---------------------------------------------------------------------------

def _load_json(path, default):
    try:
        with open(str(path), "r", encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


def _save_json(path, obj):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    with open(str(tmp), "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)
    os.replace(str(tmp), str(path))


def now_iso():
    return time.strftime("%Y-%m-%d %H:%M:%S")


# ---------------------------------------------------------------------------
# settings.json（黑名单行为开关）
# ---------------------------------------------------------------------------

SETTINGS = {"move_to_deleted": False}


def load_settings():
    global SETTINGS
    data = _load_json(SETTINGS_FILE, {"move_to_deleted": False})
    SETTINGS = data if isinstance(data, dict) else {"move_to_deleted": False}


def save_settings():
    _save_json(SETTINGS_FILE, SETTINGS)


# ---------------------------------------------------------------------------
# 黑名单（/etc/f50-gateway/blacklist.json，number 以 * 结尾=前缀通配）
# ---------------------------------------------------------------------------

BLACKLIST_LOCK = threading.Lock()
BLACKLIST = []


def load_blacklist():
    global BLACKLIST
    data = _load_json(BLACKLIST_FILE, [])
    BLACKLIST = [e for e in data if isinstance(e, dict)] if isinstance(data, list) else []


def save_blacklist():
    with BLACKLIST_LOCK:
        _save_json(BLACKLIST_FILE, BLACKLIST)


def blacklist_match(number, kind):
    """kind: "call" 或 "sms"；命中返回条目，未命中返回 None。"""
    if not number:
        return None
    n = str(number).strip().lstrip("+")
    with BLACKLIST_LOCK:
        for e in BLACKLIST:
            level = str(e.get("level", ""))
            if kind not in level:
                continue
            b = str(e.get("number", "")).strip()
            if not b:
                continue
            if b.endswith("*"):
                if n.startswith(b[:-1].lstrip("+")):
                    return e
            elif b.lstrip("+") == n:
                return e
    return None


# ---------------------------------------------------------------------------
# AT 通道：mu300-at 一次一条、全局锁；拒绝清单（403）
# ---------------------------------------------------------------------------

AT_LOCK = threading.Lock()
AT_DENY_PREFIXES = ("AT+SPENGMD", "AT+SPACTCARD=", "AT+SMMSWAP=", "AT+SPSWDATA=")


class ForbiddenError(Exception):
    pass


class ATUnavailableError(Exception):
    pass


class ATTimeoutError(Exception):
    pass


class ATError(Exception):
    pass


def at_check_allowed(command):
    if ";" in command:
        raise ForbiddenError("command_chain_not_allowed")
    up = command.strip().upper()
    for p in AT_DENY_PREFIXES:
        if up.startswith(p):
            raise ForbiddenError("at_command_not_allowed")


def at(command, timeout=30):
    """执行一条 AT。锁等待约 12s 由 mu300-at 内部处理，这里 subprocess 30s 包底。"""
    at_check_allowed(command)
    if MOCK:
        return _mock_at(command)
    with AT_LOCK:
        try:
            p = subprocess.run([MU300_AT, command], capture_output=True, text=True,
                               timeout=timeout, errors="replace")
        except FileNotFoundError:
            raise ATUnavailableError("mu300_at_missing")
        except subprocess.TimeoutExpired:
            raise ATTimeoutError("at_timeout")
    out = (p.stdout or "").strip()
    if p.returncode != 0:
        raise ATError((out or (p.stderr or "").strip() or "at_error")[-200:])
    if re.search(r"\bERROR\b|\+CMS ERROR|\+CME ERROR|busy", out, re.I):
        raise ATError(out[-200:])
    return out


def _mock_at(cmd):
    time.sleep(0.02)
    if cmd.strip().upper().startswith("AT+CLCC"):
        return '+CLCC: 1,1,4,0,0,"13800138000",129\r\nOK'
    return "OK"


CLCC_RE = re.compile(r'\+CLCC:\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*"([^"]*)"')
CLCC_STATE = {0: "active", 1: "held", 2: "dialing", 3: "alerting", 4: "incoming", 5: "waiting"}


def parse_clcc(text):
    calls = []
    for m in CLCC_RE.finditer(text or ""):
        idx, direction, stat, mode, mpty, number = m.groups()
        calls.append({
            "index": int(idx),
            "direction": "in" if direction == "1" else "out",
            "state": CLCC_STATE.get(int(stat), "unknown"),
            "stat": int(stat),
            "number": number,
            "mpty": mpty != "0",
        })
    return calls


def call_state_summary(calls):
    if not calls:
        return "idle"
    for c in calls:
        if c["state"] in ("incoming", "waiting"):
            return "ringing"
    for c in calls:
        if c["state"] in ("dialing", "alerting"):
            return "outgoing"
    if any(c["state"] == "active" for c in calls):
        return "active"
    return calls[0]["state"]


# ---------------------------------------------------------------------------
# 通话记录（gateway 自己落库，上限 200 条，来源 gateway）
# ---------------------------------------------------------------------------

CALL_LOG_LOCK = threading.Lock()
CALL_LOG = []


def load_call_log():
    global CALL_LOG
    data = _load_json(CALL_LOG_FILE, [])
    CALL_LOG = [e for e in data if isinstance(e, dict)] if isinstance(data, list) else []


def record_call(ctype, number):
    entry = {"type": ctype, "number": number, "time": now_iso(), "source": "gateway"}
    with CALL_LOG_LOCK:
        CALL_LOG.append(entry)
        del CALL_LOG[:-200]
        _save_json(CALL_LOG_FILE, CALL_LOG)


# ---------------------------------------------------------------------------
# 来电状态机：RING -> 查号/收号 -> 黑名单拒接 / 推送；NO CARRIER -> 未接
# ---------------------------------------------------------------------------

class CallTracker:
    def __init__(self):
        self._lock = threading.Lock()
        self.ringing = False
        self.number = None
        self.answered = False
        self.announced = False
        self.rejecting = False
        self.last_state = None

    def on_ring(self):
        with self._lock:
            if self.ringing:
                return
            self.ringing = True
            self.number = None
            self.answered = False
            self.announced = False
            self.rejecting = False
        log_info("call: incoming ring")
        threading.Thread(target=self._resolve_number, daemon=True).start()

    def _resolve_number(self):
        for _ in (0, 1):
            time.sleep(1.5)
            with self._lock:
                if not self.ringing or self.announced:
                    return
            try:
                out = at("AT+CLCC")
                calls = parse_clcc(out)
            except (ATUnavailableError, ATTimeoutError, ATError, ForbiddenError):
                continue
            number = next((c["number"] for c in calls if c["direction"] == "in"), None)
            if number:
                self.set_number(number)
                return
        with self._lock:
            if self.ringing and not self.announced:
                self.announced = True
                number = self.number
            else:
                return
        HUB.broadcast({"type": "call_incoming", "number": number})

    def set_number(self, number):
        number = str(number or "") or None
        with self._lock:
            if not self.ringing or self.announced:
                return
            self.number = number
            self.announced = True
        log_info("call: incoming number=%s" % (number or "?"))
        HUB.broadcast({"type": "call_incoming", "number": number})
        entry = blacklist_match(number, "call")
        if entry:
            self._reject(number)

    def _reject(self, number):
        with self._lock:
            self.rejecting = True

        def worker():
            try:
                at("AT+CHUP")
            except (ATUnavailableError, ATTimeoutError, ATError) as e:
                log_warn("call: reject %s failed: %s" % (number, e))
            finally:
                with self._lock:
                    self.rejecting = False
            log_info("call: rejected %s (blacklist)" % number)
            record_call("rejected", number)
            HUB.broadcast({"type": "call_rejected", "number": number})

        threading.Thread(target=worker, daemon=True).start()

    def on_remote_state(self, state):
        with self._lock:
            if state == self.last_state:
                return
            self.last_state = state
            was_ringing = self.ringing
            number = self.number
            if state == "active" and was_ringing:
                self.ringing = False
                self.answered = True
        HUB.broadcast({"type": "call_state", "state": state})
        if state == "active" and was_ringing:
            record_call("incoming", number)

    def on_no_carrier(self):
        with self._lock:
            was_ringing = self.ringing
            number = self.number
            answered = self.answered
            self.ringing = False
            self.last_state = None
        if was_ringing and not answered:
            log_info("call: missed %s" % (number or "?"))
            record_call("missed", number)
        HUB.broadcast({"type": "call_state", "state": "idle"})

    def api_answered(self):
        with self._lock:
            was_ringing = self.ringing
            number = self.number
            self.ringing = False
            self.answered = True
            self.last_state = "active"
        if was_ringing:
            record_call("incoming", number)
        HUB.broadcast({"type": "call_state", "state": "active"})

    def api_hangup(self):
        with self._lock:
            was_ringing = self.ringing
            number = self.number
            answered = self.answered
            self.ringing = False
            self.last_state = "idle"
        if was_ringing and not answered:
            record_call("missed", number)
        HUB.broadcast({"type": "call_state", "state": "idle"})

    def dial(self, number):
        record_call("outgoing", number)


CALLS = CallTracker()


def process_urc_text(text):
    """URC 文本（ubus listen 或 stty_nr0.log tail 两个来源共用）。"""
    if not text:
        return
    up = text.upper()
    if "+CMT" in up:  # +CMTI / +CMT：新短信
        SMS_WAKE.set()
        return
    if "RING" in up:  # RING / +CRING
        CALLS.on_ring()
        return
    m = re.search(r'\+CLIP:\s*"([^"]*)"', text)
    if m:
        CALLS.set_number(m.group(1))
        return
    if "+CLCC" in up:
        calls = parse_clcc(text)
        if calls:
            for c in calls:
                if c["direction"] == "in" and c["state"] in ("incoming", "waiting"):
                    CALLS.set_number(c["number"])
            CALLS.on_remote_state(call_state_summary(calls))
        return
    if "NO CARRIER" in up or "NO ANSWER" in up:
        CALLS.on_no_carrier()


def find_urc_fields(obj):
    """在 ubus listen 的嵌套 JSON 里找 {"channel":"stty_nrX","line":"..."}。"""
    if isinstance(obj, dict):
        ch = obj.get("channel")
        if isinstance(ch, str) and ch.startswith("stty_nr"):
            line = obj.get("line")
            if isinstance(line, str) and line.strip():
                yield line
        for v in obj.values():
            for item in find_urc_fields(v):
                yield item
    elif isinstance(obj, list):
        for v in obj:
            for item in find_urc_fields(v):
                yield item


def urc_listener():
    """ubus -S listen mu300.modem.urc 子进程逐行读；挂了自动重启。"""
    log_info("urc listener start")
    while not STOP.is_set():
        if MOCK:
            STOP.wait(5)
            continue
        try:
            p = subprocess.Popen([UBUS, "-S", "listen", "mu300.modem.urc"],
                                 stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 text=True, errors="replace", bufsize=1)
        except OSError as e:
            log_warn("urc listener spawn failed: %s" % e)
            STOP.wait(10)
            continue
        try:
            for line in p.stdout:
                if STOP.is_set():
                    break
                line = line.strip()
                if not line:
                    continue
                try:
                    data = json.loads(line)
                    for urc in find_urc_fields(data):
                        process_urc_text(urc)
                except ValueError:
                    process_urc_text(line)
        finally:
            try:
                p.terminate()
                p.wait(timeout=2)
            except Exception:
                pass
        if STOP.is_set():
            break
        log_warn("urc listener exited, restarting")
        STOP.wait(5)
    log_info("urc listener stop")


def urc_log_tail():
    """兜底：tail /run/mu300-at/urc/stty_nr0.log（seek 到末尾跟随）。"""
    log_info("urc tail: %s" % URC_LOG)
    while not STOP.is_set():
        if MOCK:
            STOP.wait(5)
            continue
        try:
            if not os.path.exists(URC_LOG):
                STOP.wait(5)
                continue
            with open(URC_LOG, "r", encoding="utf-8", errors="replace") as f:
                f.seek(0, os.SEEK_END)
                ino = os.fstat(f.fileno()).st_ino
                while not STOP.is_set():
                    line = f.readline()
                    if line:
                        process_urc_text(line.strip())
                        continue
                    STOP.wait(0.5)
                    try:
                        st = os.stat(URC_LOG)
                        if st.st_ino != ino:
                            break  # 文件被轮转，重开
                    except OSError:
                        break
        except OSError as e:
            log_warn("urc tail error: %s" % e)
            STOP.wait(5)
    log_info("urc tail stop")


# ---------------------------------------------------------------------------
# 短信池：读 msg 目录逐文件容错解析；删除=移入 deleted/
# ---------------------------------------------------------------------------

SMS_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._\-]{0,80}$")
SMS_HEADER_KEYS = ("from", "sender", "number", "addr", "address", "to", "time",
                   "date", "timestamp", "read", "seen", "id", "slot", "part",
                   # mu300-sms 实际落盘格式（设备实测 2026-12-24）
                   "dir", "status", "scts", "received", "source", "sim_index",
                   "coding", "fingerprint", "multipart_ref", "multipart_total",
                   "multipart_part", "multipart_hashes", "length")


def parse_sms_file(path):
    try:
        raw = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    data = None
    stripped = raw.strip()
    if stripped.startswith("{"):
        try:
            data = json.loads(stripped)
        except ValueError:
            data = None
    if isinstance(data, dict):
        body = data.get("body") or data.get("text") or data.get("content") or data.get("message") or ""
        sender = data.get("from") or data.get("sender") or data.get("number") or data.get("addr") or ""
        to = data.get("to") or ""
        ts = data.get("time") or data.get("timestamp") or data.get("date") or ""
        read = data.get("read", data.get("seen", True))
        sms_id = data.get("id") or path.stem
    else:
        fields = {}
        header_end = 0
        lines = raw.splitlines()
        for i, line in enumerate(lines):
            m = re.match(r"^\s*([A-Za-z_][A-Za-z0-9_\-]*)\s*[=:]\s?(.*)$", line)
            if m and m.group(1).lower() in SMS_HEADER_KEYS:
                fields[m.group(1).lower()] = m.group(2).strip()
                header_end = i + 1
            elif line.strip() == "" and fields:
                header_end = i + 1
            else:
                break
        body = "\n".join(lines[header_end:]).strip() if fields else stripped
        sender = fields.get("from") or fields.get("sender") or fields.get("number") or fields.get("addr") or ""
        to = fields.get("to") or ""
        ts = fields.get("received") or fields.get("scts") or fields.get("time") or fields.get("date") or fields.get("timestamp") or ""
        # 实际格式：status: read/unread；兼容 read/seen 键
        status_raw = str(fields.get("status") or "").lower()
        read_raw = fields.get("read") or fields.get("seen") or ""
        if status_raw:
            read = status_raw == "read"
        else:
            read = str(read_raw).lower() not in ("0", "false", "no", "")
        sms_id = fields.get("id") or path.stem
    sms = {
        "id": str(sms_id),
        "from": str(sender),
        "to": str(to),
        "time": str(ts),
        "body": str(body),
        "read": bool(read),
    }
    if not sms["body"] and not sms["from"]:
        return None  # 无可解析内容（如空文件），跳过
    return sms


def list_sms():
    items = []
    try:
        entries = list(SMS_MSG_DIR.iterdir())
    except OSError:
        entries = []
    for p in entries:
        if not p.is_file():
            continue
        sms = parse_sms_file(p)
        if sms:
            items.append(sms)
    items.sort(key=lambda s: (0, int(s["id"])) if s["id"].isdigit() else (1, s["id"]), reverse=True)
    return items


def move_sms_file_to_deleted(src):
    SMS_DELETED_DIR.mkdir(parents=True, exist_ok=True)
    dst = SMS_DELETED_DIR / Path(src).name
    if dst.exists():
        dst = SMS_DELETED_DIR / ("%s.%d" % (Path(src).name, int(time.time())))
    os.rename(str(src), str(dst))
    return dst


def delete_sms(sms_id):
    if not SMS_ID_RE.match(sms_id):
        raise ValueError("bad_sms_id")
    src = SMS_MSG_DIR / sms_id
    if not src.is_file():
        return None
    move_sms_file_to_deleted(src)
    return sms_id


# ---------------------------------------------------------------------------
# 短信发送：异步任务（mu300-sms send 可达 110 秒）
# ---------------------------------------------------------------------------

class SmsTaskManager:
    def __init__(self):
        self._tasks = {}
        self._lock = threading.Lock()

    def start(self, number, body):
        task_id = secrets.token_hex(8)
        task = {"id": task_id, "number": number, "status": "running",
                "created": now_iso(), "ok": None, "error": None}
        with self._lock:
            self._tasks[task_id] = task
            self._prune_locked()
        threading.Thread(target=self._run, args=(task, number, body), daemon=True).start()
        return dict(task)

    def _run(self, task, number, body):
        OUTBOX_DIR.mkdir(parents=True, exist_ok=True)
        body_file = OUTBOX_DIR / (task["id"] + ".txt")
        try:
            body_file.write_text(body, encoding="utf-8")
        except OSError as e:
            self._finish(task, False, "write_body_failed: %s" % e)
            return
        rc, err = 0, ""
        try:
            if MOCK:
                time.sleep(0.3)
            else:
                env = dict(os.environ)
                env["MU300_SMS_POOL"] = str(SMS_POOL)
                p = subprocess.run([MU300_SMS, "send", number, str(body_file)],
                                   capture_output=True, text=True, timeout=120,
                                   env=env, errors="replace")
                rc = p.returncode
                err = ((p.stderr or "") + (p.stdout or "")).strip()[-300:]
        except FileNotFoundError:
            rc, err = -1, "mu300_sms_missing"
        except subprocess.TimeoutExpired:
            rc, err = -1, "send_timeout"
        finally:
            try:
                body_file.unlink()
            except OSError:
                pass
        self._finish(task, rc == 0, None if rc == 0 else (err or "send_failed_%s" % rc))

    def _finish(self, task, ok, error):
        with self._lock:
            task["status"] = "done" if ok else "failed"
            task["ok"] = ok
            task["error"] = error
            task["finished"] = now_iso()

    def get(self, task_id):
        with self._lock:
            task = self._tasks.get(task_id)
            return dict(task) if task else None

    def _prune_locked(self):
        if len(self._tasks) <= 64:
            return
        done = sorted((t for t in self._tasks.values() if t["status"] != "running"),
                      key=lambda t: t["created"])
        for t in done[:len(done) - 32]:
            self._tasks.pop(t["id"], None)


SMS_TASKS = SmsTaskManager()


# ---------------------------------------------------------------------------
# 验证码 / 取件码解析
# ---------------------------------------------------------------------------

CODE_PATTERNS = (
    re.compile(r"(?:验证码|校验码|动态码|确认码|授权码)[^\d]{0,8}(\d{4,8})"),
    re.compile(r"(?:verification\s*code|security\s*code|code)\s*(?:is|:|：)?\s*[:：]?\s*(\d{4,8})", re.I),
    re.compile(r"【[^】]{1,24}】[^0-9]{0,16}(\d{4,8})"),
)

MONEY_BEFORE = re.compile(r"[¥￥$€]\s*$")
MONEY_AFTER = re.compile(r"^\s*元")
DATE_YMD = re.compile(r"年|月")


def _code_excluded(text, m, code):
    s, e = m.span(1)
    before = text[max(0, s - 8):s]
    after = text[e:e + 8]
    if MONEY_BEFORE.search(before) or MONEY_AFTER.match(after):
        return True
    if len(code) == 8 and code.startswith("20"):
        return True  # 疑似 yyyymmdd 日期
    if len(code) == 8 and DATE_YMD.search(before):
        return True
    return False


def extract_code(body):
    if not body:
        return None
    for pat in CODE_PATTERNS:
        for m in pat.finditer(body):
            code = m.group(1)
            if _code_excluded(body, m, code):
                continue
            return code
    return None


STATION_RE = re.compile(r"(菜鸟驿站|菜鸟|丰巢|快递柜|智能柜|驿站|代收点|快递超市|妈妈驿站|京东派|裹裹)")
TRIPLE_CODE_RE = re.compile(r"(?<![\d-])(\d{1,3}-\d-\d{3,5})(?![\d-])")
PLAIN_CODE_RE = re.compile(r"(?<!\d)(\d{4,8})(?!\d)")
ADDRESS_HINT_RE = re.compile(r"地址|(驿站|快递柜|代收点).*(楼|栋|号|路|巷|村|院|单元|小区)|(楼|栋|号|路|巷|村|院|单元|小区).*(驿站|快递柜|代收点)")


def _plain_code_ok(text, m, code):
    s, e = m.span(1)
    before = text[max(0, s - 6):s]
    after = text[e:e + 6]
    if len(code) == 8 and code.startswith("20"):
        return False
    if MONEY_BEFORE.search(before) or MONEY_AFTER.match(after):
        return False
    if re.search(r"\d\s*[年月日]?\s*$", before) and re.match(r"\s*[年月日]", after):
        return False
    if re.match(r"\s*%", after):
        return False
    return True


def _guess_address(body, station):
    for line in body.splitlines():
        line = line.strip()
        if len(line) < 5 or len(line) > 80:
            continue
        if (station and station in line) or ADDRESS_HINT_RE.search(line):
            return line
    return ""


def extract_takecode(body):
    if not body:
        return None
    station_m = STATION_RE.search(body)
    station = station_m.group(1) if station_m else None
    m = TRIPLE_CODE_RE.search(body)
    if m:
        return {"code": m.group(1), "station": station or "", "address": _guess_address(body, station)}
    if station:
        for m in PLAIN_CODE_RE.finditer(body):
            if _plain_code_ok(body, m, m.group(1)):
                return {"code": m.group(1), "station": station, "address": _guess_address(body, station)}
    return None


# ---------------------------------------------------------------------------
# 取件码库（takecodes.json，code+station 去重）
# ---------------------------------------------------------------------------

TAKECODES_LOCK = threading.Lock()
TAKECODES = {"codes": []}


def load_takecodes():
    global TAKECODES
    data = _load_json(TAKECODES_FILE, {"codes": []})
    if isinstance(data, dict) and isinstance(data.get("codes"), list):
        TAKECODES = data
    else:
        TAKECODES = {"codes": []}


def takecode_id(code, station):
    return hashlib.md5(("%s|%s" % (code, station)).encode("utf-8")).hexdigest()[:12]


def add_takecode(code, station, address, raw_sms_id, ts):
    tid = takecode_id(code, station)
    with TAKECODES_LOCK:
        if any(c.get("id") == tid for c in TAKECODES["codes"]):
            return False
        TAKECODES["codes"].append({
            "id": tid, "code": code, "station": station, "address": address,
            "raw_sms_id": raw_sms_id, "time": ts,
            "taken": False, "taken_time": None,
        })
        _save_json(TAKECODES_FILE, TAKECODES)
    return True


def get_takecodes():
    with TAKECODES_LOCK:
        codes = [dict(c) for c in TAKECODES["codes"]]
    pending = sorted((c for c in codes if not c.get("taken")),
                     key=lambda c: c.get("time") or "", reverse=True)
    taken = sorted((c for c in codes if c.get("taken")),
                   key=lambda c: c.get("taken_time") or "", reverse=True)
    return pending, taken


def mark_taken(ids):
    changed = False
    with TAKECODES_LOCK:
        for c in TAKECODES["codes"]:
            if c.get("id") in ids and not c.get("taken"):
                c["taken"] = True
                c["taken_time"] = now_iso()
                changed = True
        if changed:
            _save_json(TAKECODES_FILE, TAKECODES)
    return changed


# ---------------------------------------------------------------------------
# WebSocket（自实现 RFC6455）
# ---------------------------------------------------------------------------

OP_TEXT = 0x1
OP_CLOSE = 0x8
OP_PING = 0x9
OP_PONG = 0xA


class WSClient:
    def __init__(self, sock, rfile, wfile):
        self.sock = sock
        self.rfile = rfile
        self.wfile = wfile
        self.wlock = threading.Lock()
        self.outq = queue.Queue(maxsize=256)
        self.alive = True
        self.closed = threading.Event()
        self.writer = threading.Thread(target=self._writer_loop, daemon=True)
        self.writer.start()
        self._ping_thread = threading.Thread(target=self._ping_loop, daemon=True)
        self._ping_thread.start()

    def send_json(self, obj):
        if not self.alive:
            return
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self._enqueue(OP_TEXT, data)

    def _enqueue(self, op, payload):
        if not self.alive:
            return
        try:
            self.outq.put_nowait((op, payload))
        except queue.Full:
            self.drop()

    def _ping_loop(self):
        while self.alive and not self.closed.wait(45):
            self._enqueue(OP_PING, b"")

    def drop(self):
        if self.alive:
            self.alive = False
            self.closed.set()
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

    def close(self):
        self.drop()
        try:
            self.sock.close()
        except OSError:
            pass

    def _send_frame(self, op, payload):
        header = bytearray([0x80 | op])
        n = len(payload)
        if n < 126:
            header.append(n)
        elif n < 65536:
            header.append(126)
            header += n.to_bytes(2, "big")
        else:
            header.append(127)
            header += n.to_bytes(8, "big")
        with self.wlock:
            self.wfile.write(bytes(header))
            self.wfile.write(payload)
            self.wfile.flush()

    def _writer_loop(self):
        while self.alive:
            try:
                op, payload = self.outq.get(timeout=1.0)
            except queue.Empty:
                continue
            try:
                self._send_frame(op, payload)
            except (OSError, ValueError):
                self.drop()

    def _recv_exact(self, n):
        buf = b""
        while len(buf) < n:
            chunk = self.rfile.read(n - len(buf))
            if not chunk:
                raise ConnectionError("eof")
            buf += chunk
        return buf

    def _recv_frame(self):
        b = self._recv_exact(2)
        fin = b[0] & 0x80
        op = b[0] & 0x0F
        masked = b[1] & 0x80
        length = b[1] & 0x7F
        if length == 126:
            length = int.from_bytes(self._recv_exact(2), "big")
        elif length == 127:
            length = int.from_bytes(self._recv_exact(8), "big")
        if length > (1 << 20):
            raise ConnectionError("frame_too_large")
        mask = self._recv_exact(4) if masked else None
        payload = self._recv_exact(length) if length else b""
        if mask:
            payload = bytes(c ^ mask[i & 3] for i, c in enumerate(payload))
        return fin, op, payload

    def reader_loop(self):
        buf = bytearray()
        buf_op = None
        try:
            while self.alive:
                fin, op, payload = self._recv_frame()
                if op == OP_CLOSE:
                    try:
                        self._send_frame(OP_CLOSE, payload[:125])
                    except (OSError, ValueError):
                        pass
                    break
                elif op == OP_PING:
                    self._enqueue(OP_PONG, payload[:125])
                elif op == OP_PONG:
                    pass
                elif op in (OP_TEXT, 0x2, 0x0):
                    if op != 0x0:
                        buf.clear()
                        buf_op = op
                    buf.extend(payload)
                    if len(buf) > (1 << 20):
                        raise ConnectionError("message_too_large")
                    if fin and buf_op is not None:
                        self._on_message(bytes(buf), buf_op)
                        buf.clear()
                        buf_op = None
        except (OSError, ConnectionError, ValueError):
            pass
        finally:
            self.alive = False
            self.closed.set()

    def _on_message(self, data, op):
        if op != OP_TEXT:
            return
        try:
            msg = json.loads(data.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return
        if isinstance(msg, dict) and msg.get("type") == "ping":
            self.send_json({"type": "pong", "ts": time.time()})


class Hub:
    def __init__(self):
        self._clients = set()
        self._lock = threading.Lock()

    def register(self, ws):
        with self._lock:
            self._clients.add(ws)

    def unregister(self, ws):
        with self._lock:
            self._clients.discard(ws)

    def count(self):
        with self._lock:
            return len(self._clients)

    def broadcast(self, obj):
        for ws in list(self._clients):
            ws.send_json(obj)


HUB = Hub()


# ---------------------------------------------------------------------------
# ubus 封装
# ---------------------------------------------------------------------------

def ubus_json(args, timeout=5):
    if MOCK:
        try:
            i = list(args).index("call")
            svc = args[i + 1]
            method = args[i + 2] if len(args) > i + 2 else ""
        except ValueError:
            svc, method = "", ""
        canned = {
            "mu300.modem": {"rsrp": -85, "rsrq": -10, "sinr": 18, "rssi": -65,
                            "pci": 123, "earfcn": 1300, "slot": "0"},
            "mu300status": {
                # 设备真实结构（mu300status status {"slot":"0"}）为 {"info": {...}}；
                # 顶层保留旧 mock 字段以兼容历史解析
                "info": {
                    "uptime": 9853,
                    "cpu": {"n": 8, "total": 7972363, "idle": 7887499},
                    "mem": {"total_kb": 1435424, "avail_kb": 1145036},
                    "temps": {"soc": 41.6, "cpu": 41.6, "modem": 41.8, "board": None,
                              "hottest": 41.8},
                    "power": {"present": 0, "capacity": None, "status": None,
                              "volt": None, "ua": None, "usb": None},
                    "wan": {"up": 1, "proto": "mu300cell", "device": "sipa_eth0",
                            "apn": "ctwap", "ip4": "10.67.5.180", "ip6": None,
                            "dns": "222.85.85.85"},
                    "wifi": {"enabled": 1, "up": 1, "ssid": "ZTE_46E120",
                             "channel": "36", "band": "5g", "width": "80 MHz",
                             "enc": "psk2", "hidden": 0, "clients": [], "clients_n": 1},
                },
                "temperature": 38.5, "battery": 80, "voltage": 3.9, "slot": "0",
            },
            "mu300rates": {"available": True, "device": "sipa_eth0",
                           "boot_id": "mock-boot", "ts": time.time(),
                           "rx": 977484957, "tx": 179478037},
        }
        if svc in canned:
            return canned[svc]
        if svc == "mu300dash":
            return _mock_dash(method)
        if svc == "service":
            return {name: {"instances": {"instance1": {"running": True}}}
                    for name in ("f50-gateway", "mu300-smsd", "mu300-atd",
                                 "bluetoothd", "clnc", "ufi-tools")}
        if svc == "unisoc.traffic":
            return _mock_traffic()
        return None
    try:
        p = subprocess.run([UBUS] + list(args), capture_output=True, text=True,
                           timeout=timeout, errors="replace")
    except (OSError, subprocess.TimeoutExpired):
        return None
    if p.returncode != 0:
        return None
    try:
        return json.loads(p.stdout)
    except ValueError:
        return None


def _mock_dash(method):
    """mu300dash 缓存类方法的 mock（与设备实测形状一致，2026-12-24）。"""
    if method == "cells":
        cell = {
            "ts": int(time.time()), "cfun": 1,
            "reg": {"stat": 1, "tac": "406800", "cid": "08235407", "act": 11},
            "reg5g": {"stat": 1, "tac": "406800", "cid": "418235407", "act": 11},
            "operator": {"name": None, "plmn": "46011", "act": 11},
            "sig_src": "nr",
            "sig": {"band": 1, "arfcn": 422910, "pci": 706, "rsrp": -95.0,
                    "rsrq": -8.4, "sinr": 8.7, "bw_mhz": 40},
            "qos": {"qci": 9, "dl": 1000, "ul": 200},
            "neigh": [],
        }
        return {"info": None, "cell": cell, "sig": cell}
    if method == "lock_get":
        return {"auto_apply": 1, "mode": {"label": "sa"}, "endc": "1",
                "lte": {"locked": "1,3,5,8"}, "nr": {"locked": "1,78"},
                "cell": "",
                "caps": {"nr": "1,5,8,28,41,78", "lte": "1,3,5,8,34,38,39,40,41"}}
    if method in ("act", "lock_set"):
        return {"ok": 1}
    return {"ok": 1}


def _mock_traffic():
    return {
        "config": {"plan_name": "Mock 套餐", "reset_day": 1, "count_mode": "total"},
        "status": {"available": True, "today_used": 3163958486,
                   "month_used": 14143196374, "cycle_used": 14143196374,
                   "cycle_adjustment": 0, "cycle_start": "2026-12-01",
                   "cycle_end": "2027-01-01", "plan_name": "Mock 套餐",
                   "monthly_limit": 107374182400, "remaining": 93230843026,
                   "over_limit": False},
        "months": [{"date": "2026-11", "rx": 2147483648, "tx": 107374182},
                   {"date": "2026-12", "rx": 14143196374, "tx": 1814207672}],
        "days": [],
    }


BT_TIMEOUT = 5


def bt_call(action, extra=None):
    """调 unisoc-bluetooth ubus 对象：方法名即 action，参数 {"request":"<json字符串>"}（已实测核实）"""
    inner = {"action": action}
    if extra:
        inner.update(extra)
    envelope = json.dumps({"request": json.dumps(inner, ensure_ascii=False)}, ensure_ascii=False)
    if MOCK:
        return {"ok": True, "action": action, "status": "powered",
                "devices": [{"address": "AA:BB:CC:DD:EE:FF", "name": "MockBuds", "connected": False}]}
    try:
        p = subprocess.run([UBUS, "call", "unisoc-bluetooth", action, envelope],
                           capture_output=True, text=True, timeout=BT_TIMEOUT, errors="replace")
    except (OSError, subprocess.TimeoutExpired):
        return {"ok": False, "error": "bluetooth_service_unavailable"}
    if p.returncode != 0:
        return {"ok": False, "error": "bluetooth_service_unavailable",
                "detail": (p.stderr or "").strip()[-200:]}
    try:
        data = json.loads(p.stdout)
    except ValueError:
        return {"ok": False, "error": "bluetooth_service_unavailable", "detail": "bad_response"}
    if isinstance(data, dict):
        data.setdefault("ok", True)
        return data
    return {"ok": True, "data": data}


def bt_norm_device(d):
    """BlueZ 命名（Address/Name/Connected/...）→ App 契约小写键。"""
    if not isinstance(d, dict):
        return None
    addr = str(d.get("Address") or d.get("address") or "").strip()
    if not addr:
        return None
    return {
        "address": addr,
        "name": str(d.get("Name") or d.get("Alias") or d.get("name") or addr),
        "connected": bool(d.get("Connected", d.get("connected", False))),
        "paired": bool(d.get("Paired", d.get("paired", False))),
        "rssi": d.get("RSSI", d.get("rssi")),
        "services_resolved": bool(d.get("ServicesResolved", False)),
        "uuids": d.get("UUIDs") or [],
    }


def bt_job_wait(resp, timeout=30):
    """pair/connect 等操作返回异步 job（{"ok":true,"job":token}），轮询 events 等到终态后合并。"""
    if not (isinstance(resp, dict) and resp.get("ok") and resp.get("job")):
        return resp
    token = resp["job"]
    deadline = time.time() + timeout
    while time.time() < deadline:
        ev = bt_call("events", {"after": 0, "wait": min(5, max(1, int(deadline - time.time())))})
        for e in ev.get("events", []) or []:
            if e.get("type") != "job":
                continue
            d = e.get("data") if isinstance(e.get("data"), dict) else e
            if token in (d.get("token"), d.get("id")):
                state = d.get("state")
                if state and state != "running":
                    resp["job_state"] = state
                    if d.get("error"):
                        resp["job_error"] = d["error"]
                    resp["ok"] = state == "done"
                    return resp
        time.sleep(0.4)
    resp.setdefault("job_state", "timeout")
    return resp


# ---------------------------------------------------------------------------
# 监控聚合：mu300dash 缓存 / 速率换算 / 服务状态 / 流量账单
# ---------------------------------------------------------------------------

def run_cmd(args, timeout=10, tail=300):
    """执行本地命令，返回 (rc, 输出摘要)；MOCK 下不实际执行。tail=None 保留全部输出。"""
    if MOCK:
        return 0, "mock"
    try:
        p = subprocess.run([str(a) for a in args], capture_output=True, text=True,
                           timeout=timeout, errors="replace")
    except (OSError, subprocess.TimeoutExpired) as e:
        return -1, str(e)
    out = ((p.stdout or "") + (p.stderr or "")).strip()
    return p.returncode, (out[-tail:] if tail else out)


def dash_call(method, params=None, timeout=8):
    """调 mu300dash（rpcd 后端）：缓存类读取（cells/lock_get）不触发 AT 轮。"""
    payload = dict(params or {})
    payload.setdefault("slot", "0")
    return ubus_json(["call", "mu300dash", method,
                      json.dumps(payload, ensure_ascii=False)], timeout=timeout)


RATE_STATE = {"boot_id": None, "rx": None, "tx": None, "ts": None}
RATE_LOCK = threading.Lock()
CPU_STATE = {"total": None, "idle": None}
CPU_LOCK = threading.Lock()


def compute_rates(raw):
    """mu300rates 返回累计字节数（rx/tx + 设备 uptime ts），网关换算 B/s。

    首次采样 / 设备重启（boot_id 变化）/ 计数器回退时速率置 None。
    """
    if not isinstance(raw, dict):
        return None
    out = dict(raw)
    rx, tx, ts = out.get("rx"), out.get("tx"), out.get("ts")
    boot = out.get("boot_id")
    if not all(isinstance(v, (int, float)) and v == v for v in (rx, tx, ts)):
        return out
    with RATE_LOCK:
        prev = (RATE_STATE["boot_id"], RATE_STATE["rx"], RATE_STATE["tx"], RATE_STATE["ts"])
        RATE_STATE.update(boot_id=boot, rx=rx, tx=tx, ts=ts)
    out["rx_rate"] = None
    out["tx_rate"] = None
    if prev[3] is None or prev[0] != boot or prev[0] is None:
        return out
    dt = ts - prev[3]
    if dt < 0.3 or rx < prev[1] or tx < prev[2]:
        return out
    out["rx_rate"] = (rx - prev[1]) / dt
    out["tx_rate"] = (tx - prev[2]) / dt
    return out


def compute_cpu_percent(cpu):
    """mu300status info.cpu 累计 jiffies（total/idle）→ 两次采样间 CPU 占用%。"""
    if not isinstance(cpu, dict):
        return None
    total, idle = cpu.get("total"), cpu.get("idle")
    if not isinstance(total, (int, float)) or not isinstance(idle, (int, float)):
        return None
    with CPU_LOCK:
        prev = (CPU_STATE["total"], CPU_STATE["idle"])
        CPU_STATE.update(total=total, idle=idle)
    if prev[0] is None or total <= prev[0]:
        return None
    dt = total - prev[0]
    d_idle = max(0.0, min(dt, idle - (prev[1] or 0)))
    return round(100.0 * (1.0 - d_idle / dt), 1)


KEY_SERVICES = (
    ("f50-gateway", ("f50-gateway",)),
    ("mu300-smsd", ("mu300-smsd",)),
    ("mu300-atd", ("mu300-atd",)),
    ("unisoc-bluetooth", ("unisoc-bluetooth", "bluetoothd", "bluetooth")),
    ("clnc", ("clnc",)),
    ("ufi-tools", ("ufi-tools",)),
)


def service_statuses():
    """procd service list → 关键服务 running 列表。"""
    data = ubus_json(["call", "service", "list"], timeout=5)
    if not isinstance(data, dict):
        if MOCK:
            data = {name: {"instances": {"instance1": {"running": True}}}
                    for name, _ in KEY_SERVICES}
        else:
            return None
    out = []
    for name, candidates in KEY_SERVICES:
        running = False
        for cand in candidates:
            svc = data.get(cand)
            instances = svc.get("instances") if isinstance(svc, dict) else None
            if isinstance(instances, dict) and any(
                    isinstance(v, dict) and v.get("running") for v in instances.values()):
                running = True
                break
        out.append({"name": name, "running": running})
    return out


def build_traffic_bill():
    """unisoc.traffic get → 流量账单摘要（尽力解析，结构变化时返回 None）。"""
    raw = ubus_json(["call", "unisoc.traffic", "get", '{"slot":0}'], timeout=6)
    if not isinstance(raw, dict):
        return None
    st = raw.get("status") if isinstance(raw.get("status"), dict) else {}
    cfg = raw.get("config") if isinstance(raw.get("config"), dict) else {}
    months = raw.get("months") if isinstance(raw.get("months"), list) else []
    days = raw.get("days") if isinstance(raw.get("days"), list) else []
    return {
        "available": bool(st.get("available")),
        "plan_name": st.get("plan_name") or cfg.get("plan_name"),
        "monthly_limit": st.get("monthly_limit"),
        "daily_limit": st.get("daily_limit"),
        "today_used": st.get("today_used"),
        "month_used": st.get("month_used"),
        "cycle_used": st.get("cycle_used"),
        "cycle_adjustment": st.get("cycle_adjustment"),
        "cycle_start": st.get("cycle_start"),
        "cycle_end": st.get("cycle_end"),
        "remaining": st.get("remaining"),
        "over_limit": bool(st.get("over_limit")),
        "reset_day": cfg.get("reset_day"),
        "count_mode": cfg.get("count_mode"),
        "months": months[-6:],
        "days": days[-14:],
    }


PLMN_NAMES = {
    "46000": "中国移动", "46002": "中国移动", "46004": "中国移动",
    "46007": "中国移动", "46008": "中国移动",
    "46001": "中国联通", "46006": "中国联通", "46009": "中国联通",
    "46003": "中国电信", "46005": "中国电信", "46011": "中国电信",
}


def operator_display(cellinfo):
    """运营商名：COPS 文本名优先，其次常见 PLMN 段映射，最后裸 PLMN。"""
    op = cellinfo.get("operator") if isinstance(cellinfo, dict) else None
    if not isinstance(op, dict):
        return None
    name = op.get("name")
    if name:
        return name
    plmn = str(op.get("plmn") or "")
    return PLMN_NAMES.get(plmn) or (plmn or None)


def hotspot_summary(info):
    """mu300status info.wifi → 热点摘要；无数据返回 None。"""
    wifi = info.get("wifi") if isinstance(info, dict) else None
    if not isinstance(wifi, dict):
        return None
    channel = wifi.get("channel")
    return {
        "enabled": bool(wifi.get("enabled") or wifi.get("up")),
        "up": bool(wifi.get("up")),
        "ssid": wifi.get("ssid"),
        "band": wifi.get("band"),
        "channel": str(channel) if channel is not None else None,
        "width": wifi.get("width"),
        "enc": wifi.get("enc"),
        "clients": wifi.get("clients_n"),
        "client_list": [
            {"mac": c.get("mac"), "host": c.get("host"), "ip": c.get("ip")}
            for c in (wifi.get("clients") or []) if isinstance(c, dict)
        ],
    }


def uci_wireless_sections():
    """uci show wireless → {section: {option: value}}；失败返回空。"""
    rc, out = run_cmd(["uci", "-q", "show", "wireless"], timeout=5, tail=None)
    sections = {}
    if rc != 0:
        return sections
    for line in out.splitlines():
        m = re.match(r"^wireless\.([^.]+)\.(.+?)='(.*)'$", line.strip())
        if m:
            sections.setdefault(m.group(1), {})[m.group(2)] = m.group(3)
    return sections


def find_ap_section(sections):
    for name, opts in sections.items():
        if opts.get("mode") == "ap":
            return name, opts
    return None, None


NETMODE_MAP = {"auto": "auto", "sa": "sa_only", "nsa": "nsa", "4g": "lte_only"}


def derive_status(result):
    """从 power/cell/lock/bt 聚合出顶层派生字段（全部可空，缺失时给 None/空）。"""
    power = result.get("power")
    info = power.get("info") if isinstance(power, dict) else None
    if not isinstance(info, dict):
        info = {}
    cell = result.get("cell") if isinstance(result.get("cell"), dict) else {}
    lock = result.get("lock") if isinstance(result.get("lock"), dict) else {}
    bt = result.get("bt") if isinstance(result.get("bt"), dict) else {}

    def sub(obj, key):
        v = obj.get(key) if isinstance(obj, dict) else None
        return v if isinstance(v, dict) else {}

    wan = sub(info, "wan")
    sig = sub(cell, "sig")
    qos = sub(cell, "qos")
    reg = sub(cell, "reg")
    reg5g = sub(cell, "reg5g")
    temps = info.get("temps") if isinstance(info.get("temps"), dict) else None
    mem = sub(info, "mem")
    mode_obj = sub(lock, "mode")
    mode_label = str(mode_obj.get("label") or "")

    headset = None
    for d in (bt.get("devices") or []):
        if isinstance(d, dict) and (d.get("Connected") or d.get("connected")):
            headset = d.get("Name") or d.get("name")
            break

    # 制式：NR 来源且 LTE 仍注册 → NSA；仅 NR → SA；LTE 注册 → 4G
    act = reg.get("act")
    if cell.get("sig_src") == "nr" or act == 11:
        rat = "5G NSA" if (cell.get("lte") is not None and reg.get("stat") == 1) else "5G SA"
    elif act in (6, 7):
        rat = "4G"
    else:
        rat = None

    mem_total = mem.get("total_kb")
    mem_avail = mem.get("avail_kb")
    mem_used = None
    if isinstance(mem_total, (int, float)) and isinstance(mem_avail, (int, float)):
        mem_used = max(0.0, mem_total - mem_avail)

    traffic = result.get("traffic") if isinstance(result.get("traffic"), dict) else {}
    return {
        "topline": {
            "rat": rat,
            "operator": operator_display(cell),
            "qci": qos.get("qci"),
            "rsrp": sig.get("rsrp"),
            "hottest": temps.get("hottest") if isinstance(temps, dict) else None,
        },
        "rates": {
            "rx_rate": traffic.get("rx_rate"),
            "tx_rate": traffic.get("tx_rate"),
            "rx": traffic.get("rx"),
            "tx": traffic.get("tx"),
            "iface": traffic.get("device"),
        },
        "wan": {
            "iface": wan.get("device"),
            "ip": wan.get("ip4"),
            "up": wan.get("up"),
            "proto": wan.get("proto"),
        },
        "netmode": NETMODE_MAP.get(mode_label, mode_label or None),
        "netmode_raw": mode_label or None,
        "hotspot": hotspot_summary(info),
        "bt": {
            "power": str(bt.get("power_state") or "").lower() == "on",
            "connected_headset": headset,
        },
        "temps": temps,
        "battery": info.get("power") if isinstance(info.get("power"), dict) else None,
        "sys": {
            "cpu_percent": compute_cpu_percent(info.get("cpu")),
            "mem_total": mem_total,
            "mem_used": mem_used,
            "uptime": info.get("uptime"),
        },
        "cell": {
            "operator": operator_display(cell),
            "qci": qos.get("qci"),
            "ambr_dl": qos.get("dl"),
            "ambr_ul": qos.get("ul"),
            "band": sig.get("band"),
            "arfcn": sig.get("arfcn"),
            "pci": sig.get("pci"),
            "rsrp": sig.get("rsrp"),
            "rsrq": sig.get("rsrq"),
            "sinr": sig.get("sinr"),
            "bw_mhz": sig.get("bw_mhz"),
            "act": act,
            "sig_src": cell.get("sig_src"),
            "neigh": cell.get("neigh") if isinstance(cell.get("neigh"), list) else [],
        },
    }


def fetch_status():
    """聚合监控信息：子调用失败互不阻塞，总超时 5s。"""
    result = {"signal": None, "power": None, "traffic": None,
              "cell": None, "lock": None, "bt": None,
              "services": None, "traffic_bill": None}

    def worker(key, fn):
        try:
            result[key] = fn()
        except Exception as e:  # noqa: BLE001 单个子调用失败不拖垮整个聚合
            log_warn("status %s failed: %r" % (key, e))

    threads = [
        threading.Thread(target=worker,
                         args=("signal",
                               lambda: ubus_json(["-S", "-t", "20", "call", "mu300.modem",
                                                  "signal", '{"slot":"0"}'])),
                         daemon=True),
        threading.Thread(target=worker,
                         args=("power",
                               lambda: ubus_json(["-S", "call", "mu300status", "status",
                                                  '{"slot":"0"}'])),
                         daemon=True),
        threading.Thread(target=worker,
                         args=("traffic",
                               lambda: compute_rates(
                                   ubus_json(["-S", "call", "mu300rates", "rates"]))),
                         daemon=True),
        threading.Thread(target=worker,
                         args=("cell",
                               lambda: (dash_call("cells") or {}).get("cell")),
                         daemon=True),
        threading.Thread(target=worker,
                         args=("lock", lambda: dash_call("lock_get")),
                         daemon=True),
        threading.Thread(target=worker,
                         args=("bt", lambda: bt_call("status")),
                         daemon=True),
        threading.Thread(target=worker, args=("services", service_statuses), daemon=True),
        threading.Thread(target=worker, args=("traffic_bill", build_traffic_bill), daemon=True),
    ]
    for t in threads:
        t.start()
    deadline = time.time() + 5
    for t in threads:
        t.join(max(0.1, deadline - time.time()))
    result.update(derive_status(result))
    return result


# ---------------------------------------------------------------------------
# 短信池扫描 -> 黑名单过滤 -> 验证码/取件码 -> 事件广播
# ---------------------------------------------------------------------------

STOP = threading.Event()
SMS_WAKE = threading.Event()


def scan_sms_files():
    try:
        return {p.name: p for p in SMS_MSG_DIR.iterdir() if p.is_file()}
    except OSError:
        return {}


def handle_new_sms(sms, path):
    entry = blacklist_match(sms["from"], "sms")
    if entry:
        log_info("sms blocked id=%s from=%s level=%s" % (sms["id"], sms["from"], entry.get("level")))
        if SETTINGS.get("move_to_deleted"):
            try:
                move_sms_file_to_deleted(path)
            except OSError as e:
                log_warn("sms move_to_deleted failed id=%s: %s" % (sms["id"], e))
        return
    code = extract_code(sms["body"])
    take = extract_takecode(sms["body"])
    if take:
        if add_takecode(take["code"], take.get("station", ""), take.get("address", ""),
                        sms["id"], sms.get("time") or now_iso()):
            HUB.broadcast({"type": "takecode_update"})
    log_info("sms new id=%s from=%s len=%d code=%s takecode=%s" % (
        sms["id"], sms["from"], len(sms["body"]),
        "yes" if code else "no", "yes" if take else "no"))
    HUB.broadcast({"type": "sms_new", "sms": sms, "code": code, "takecode": take or None})


def sms_poller():
    known = scan_sms_files()
    log_info("sms poller: %d existing" % len(known))
    # 启动时对存量短信静默提取取件码（去重保证幂等），不广播 sms_new
    for name, path in known.items():
        sms = parse_sms_file(path)
        if not sms:
            continue
        take = extract_takecode(sms["body"])
        if take:
            add_takecode(take["code"], take.get("station", ""), take.get("address", ""),
                         sms["id"], sms.get("time") or now_iso())
    while not STOP.is_set():
        SMS_WAKE.wait(POLL_INTERVAL)
        SMS_WAKE.clear()
        if STOP.is_set():
            return
        current = scan_sms_files()
        for name, path in current.items():
            if name in known:
                continue
            sms = parse_sms_file(path)
            if not sms:
                log_warn("sms: skip unparseable file %s" % name)
                continue
            handle_new_sms(sms, path)
        known = current


# ---------------------------------------------------------------------------
# HTTP 服务
# ---------------------------------------------------------------------------

NUMBER_RE = re.compile(r"^\+?\d{3,20}$")
BLACKLIST_NUMBER_RE = re.compile(r"^\+?[0-9*]{1,24}$")
DTMF_KEY_RE = re.compile(r"^[0-9*#ABCD]$")
TASK_ID_RE = re.compile(r"^[A-Za-z0-9]{1,64}$")
TAKECODE_ID_RE = re.compile(r"^[0-9a-fA-F]{1,64}$")

ERR_UNAUTHORIZED = {"ok": False, "error": "unauthorized"}
ERR_NOT_FOUND = {"ok": False, "error": "not_found"}
ERR_BAD_REQUEST = {"ok": False, "error": "bad_request"}


class ApiError(Exception):
    def __init__(self, status, error, detail=None):
        super().__init__(error)
        self.status = status
        self.error = error
        self.detail = detail


def parse_query(qs):
    out = {}
    for part in qs.split("&"):
        if not part:
            continue
        k, _, v = part.partition("=")
        k = urllib.parse.unquote(k)
        v = urllib.parse.unquote(v)
        if k and k not in out:
            out[k] = v
    return out


def int_query(query, key, default, lo, hi):
    try:
        val = int(query.get(key))
    except (TypeError, ValueError):
        val = default
    return max(lo, min(hi, val))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "f50-gateway/" + VERSION

    def log_message(self, fmt, *args):
        logger.debug("http %s %s" % (self.command, fmt % args))

    # ---- 基础 ----

    def send_json(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            # CORS：允许 LuCI 页面（跨端口源）直接调用；仅局域网 + token 鉴权，风险可控
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError, OSError):
            self.close_connection = True

    def do_OPTIONS(self):
        # fetch 带 Authorization 头会先发跨域预检
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        self.send_header("Access-Control-Max-Age", "86400")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def read_json_body(self, required=False, max_len=65536):
        try:
            n = int(self.headers.get("Content-Length") or "0")
        except ValueError:
            n = 0
        if n < 0 or n > max_len:
            raise ApiError(400, "bad_request", "body_too_large")
        raw = self.rfile.read(n) if n else b""
        if not raw:
            if required:
                raise ApiError(400, "bad_request", "body_required")
            return {}
        try:
            data = json.loads(raw.decode("utf-8", errors="replace"))
        except ValueError:
            raise ApiError(400, "bad_request", "invalid_json")
        if not isinstance(data, dict):
            raise ApiError(400, "bad_request", "json_object_expected")
        return data

    def auth_ok(self, query):
        supplied = None
        hdr = self.headers.get("Authorization") or ""
        if hdr[:7].lower() == "bearer ":
            supplied = hdr[7:].strip()
        if not supplied:
            supplied = query.get("token")
        return check_token(supplied)

    def dispatch(self, method):
        try:
            parsed = urllib.parse.urlsplit(self.path)
            path = parsed.path
            query = parse_query(parsed.query)
            if path == "/ws":
                if method != "GET":
                    raise ApiError(405, "method_not_allowed")
                return self.handle_ws(query)
            if not path.startswith("/api/"):
                raise ApiError(404, "not_found")
            if not self.auth_ok(query):
                raise ApiError(401, "unauthorized")
            if method == "GET":
                return self.route_get(path, query)
            if method == "POST":
                return self.route_post(path, query)
            if method == "DELETE":
                return self.route_delete(path, query)
            raise ApiError(405, "method_not_allowed")
        except ApiError as e:
            body = {"ok": False, "error": e.error}
            if e.detail:
                body["detail"] = e.detail
            self.send_json(e.status, body)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        except Exception as e:  # noqa: BLE001 兜底，保证任何异常都有 JSON 响应
            log_error("http %s %s failed: %r" % (method, self.path, e))
            try:
                self.send_json(500, {"ok": False, "error": "internal_error"})
            except Exception:
                self.close_connection = True

    def do_GET(self):
        self.dispatch("GET")

    def do_POST(self):
        self.dispatch("POST")

    def do_DELETE(self):
        self.dispatch("DELETE")

    # ---- GET 路由 ----

    def route_get(self, path, query):
        if path == "/api/health":
            return self.send_json(200, {
                "ok": True, "service": "f50-gateway", "version": VERSION,
                "uptime": int(time.time() - START_TS), "ws_clients": HUB.count(),
                "mock": MOCK,
            })
        if path == "/api/sms":
            return self.api_sms_list(query)
        m = re.fullmatch(r"/api/sms/tasks/([A-Za-z0-9]+)", path)
        if m:
            return self.api_sms_task(m.group(1))
        if path == "/api/call/state":
            return self.api_call_state()
        if path == "/api/call/log":
            with CALL_LOG_LOCK:
                items = [dict(e) for e in CALL_LOG]
            items.reverse()  # 最新在前
            return self.send_json(200, {"ok": True, "items": items})
        if path == "/api/blacklist":
            with BLACKLIST_LOCK:
                entries = [dict(e) for e in BLACKLIST]
            return self.send_json(200, {"ok": True, "entries": entries})
        if path == "/api/takecodes":
            pending, taken = get_takecodes()
            return self.send_json(200, {"ok": True, "pending": pending, "taken": taken})
        if path == "/api/bt/status":
            resp = bt_call("status")
            if isinstance(resp, dict):
                # 归一化：App 需要 power 布尔与 devices 小写键列表（守护原字段为 power_state/BlueZ 命名）
                resp["power"] = str(resp.get("power_state") or "").lower() == "on"
                resp["devices"] = [nd for nd in (bt_norm_device(d) for d in resp.get("devices") or []) if nd]
            return self.send_json(200, resp)
        if path == "/api/bt/devices":
            resp = bt_call("status")
            devices = []
            if isinstance(resp, dict):
                devices = [nd for nd in (bt_norm_device(d) for d in resp.get("devices") or []) if nd]
                for d in devices:
                    if d["paired"]:
                        continue
                devices.sort(key=lambda x: (not x["paired"], x["address"]))
            return self.send_json(200, {"ok": True, "devices": devices,
                                        "power_state": (resp or {}).get("power_state")})
        if path == "/api/status":
            st = fetch_status()
            st["ok"] = True
            st["ts"] = now_iso()
            return self.send_json(200, st)
        if path == "/api/hotspot":
            return self.api_hotspot_get()
        if path == "/api/traffic_bill":
            return self.send_json(200, {"ok": True, "bill": build_traffic_bill()})
        raise ApiError(404, "not_found")

    def api_sms_list(self, query):
        offset = int_query(query, "offset", 0, 0, 1000000)
        limit = int_query(query, "limit", 50, 1, 500)
        items = list_sms()
        total = len(items)
        return self.send_json(200, {"ok": True, "total": total, "offset": offset,
                                    "limit": limit, "items": items[offset:offset + limit]})

    def api_sms_task(self, task_id):
        task = SMS_TASKS.get(task_id)
        if not task:
            raise ApiError(404, "not_found")
        return self.send_json(200, {"ok": True, "task": task})

    def api_call_state(self):
        try:
            out = at("AT+CLCC")
        except ForbiddenError as e:
            raise ApiError(403, "forbidden", str(e))
        except (ATUnavailableError, ATTimeoutError, ATError) as e:
            return self.send_json(200, {"ok": False, "error": "at_failed", "detail": str(e)})
        calls = parse_clcc(out)
        return self.send_json(200, {"ok": True, "state": call_state_summary(calls), "calls": calls})

    # ---- 监控扩展 ----

    def dash_lock_set(self, kind, val):
        """mu300dash lock_set：kind∈mode/lte/nr/cell/reset；apply 为设备侧异步作业。"""
        resp = dash_call("lock_set", {"kind": kind, "val": str(val)}, timeout=15)
        if not isinstance(resp, dict):
            return {"ok": False, "error": "device_lock_unavailable"}
        return {"ok": bool(resp.get("ok")), "reply": resp}

    def api_netmode(self):
        """POST /api/netmode {"mode": "auto|sa_only|nsa|lte_only"} → lock_set mode。"""
        body = self.read_json_body(required=True)
        mode = str(body.get("mode") or "").strip()
        val = {"auto": "auto", "sa_only": "sa", "nsa": "nsa", "lte_only": "4g"}.get(mode)
        if not val:
            raise ApiError(400, "bad_request", "invalid_mode")
        result = self.dash_lock_set("mode", val)
        log_info("netmode set %s -> %s ok=%s" % (mode, val, result["ok"]))
        return self.send_json(200, dict(result, mode=mode, applied=val))

    def api_lock_cell(self):
        """POST /api/lock {"pci":x,"earfcn":y[,rat:"nr|lte"]} → 锁当前/指定小区。"""
        body = self.read_json_body(required=True)
        try:
            pci = int(body.get("pci"))
            earfcn = int(body.get("earfcn"))
        except (TypeError, ValueError):
            raise ApiError(400, "bad_request", "invalid_pci_or_earfcn")
        rat = str(body.get("rat") or "nr").lower()
        if rat not in ("nr", "lte"):
            raise ApiError(400, "bad_request", "invalid_rat")
        max_pci = 1007 if rat == "nr" else 503
        min_f, max_f = (1, 3279165) if rat == "nr" else (0, 262143)
        if not (0 <= pci <= max_pci):
            raise ApiError(400, "bad_request", "pci_out_of_range")
        if not (min_f <= earfcn <= max_f):
            raise ApiError(400, "bad_request", "earfcn_out_of_range")
        result = self.dash_lock_set("cell", "%s:%d,%d" % (rat, earfcn, pci))
        log_info("lock cell %s:%d,%d ok=%s" % (rat, earfcn, pci, result["ok"]))
        return self.send_json(200, result)

    def api_lock_bands(self, reset=False):
        """POST /api/lock/reset：全部锁恢复自动；POST /api/lock/bands {"nr","lte"}：锁频段。"""
        if reset:
            result = self.dash_lock_set("reset", "auto")
            log_info("lock reset ok=%s" % result["ok"])
            return self.send_json(200, result)
        body = self.read_json_body(required=True)
        nr = str(body.get("nr") or "").strip()
        lte = str(body.get("lte") or "").strip()
        if not nr and not lte:
            raise ApiError(400, "bad_request", "bands_required")
        band_re = re.compile(r"^[0-9]+(,[0-9]+)*$")
        for v in (nr, lte):
            if v and not band_re.match(v):
                raise ApiError(400, "bad_request", "invalid_band_list")
        results, ok = {}, True
        if lte:
            r = self.dash_lock_set("lte", lte)
            results["lte"] = r
            ok = ok and r["ok"]
        if nr:
            r = self.dash_lock_set("nr", nr)
            results["nr"] = r
            ok = ok and r["ok"]
        log_info("lock bands nr=%s lte=%s ok=%s" % (nr or "-", lte or "-", ok))
        return self.send_json(200, {"ok": ok, "results": results})

    def api_hotspot_get(self):
        """GET /api/hotspot：uci 配置（不含密码）+ 运行时状态。"""
        info = ubus_json(["-S", "call", "mu300status", "status", '{"slot":"0"}'])
        info_obj = info.get("info") if isinstance(info, dict) else None
        if not isinstance(info_obj, dict):
            info_obj = None
        sections = uci_wireless_sections()
        sec_name, sec = find_ap_section(sections)
        cfg = None
        if sec:
            radio = sections.get(sec.get("device") or "", {})
            cfg = {
                "section": sec_name,
                "ssid": sec.get("ssid"),
                "band": sec.get("band") or radio.get("band"),
                "channel": radio.get("channel"),
                "htmode": radio.get("htmode"),
                "encryption": sec.get("encryption"),
                "hidden": sec.get("hidden") == "1",
                "disabled": sec.get("disabled") == "1" or radio.get("disabled") == "1",
            }
        runtime = hotspot_summary(info_obj) if info_obj else None
        return self.send_json(200, {"ok": True, "config": cfg, "runtime": runtime})

    def api_hotspot_set(self):
        """POST /api/hotspot {"enabled":bool} → mu300dash act op=wifi。"""
        body = self.read_json_body(required=True)
        enabled = bool(body.get("enabled"))
        resp = dash_call("act", {"op": "wifi", "arg": "on" if enabled else "off"}, timeout=15)
        if not isinstance(resp, dict):
            return self.send_json(200, {"ok": False, "error": "device_unavailable"})
        ok = bool(resp.get("ok"))
        log_info("hotspot %s ok=%s" % ("on" if enabled else "off", ok))
        out = {"ok": ok, "enabled": enabled}
        if not ok:
            out["reply"] = resp
        return self.send_json(200, out)

    def api_hotspot_config(self):
        """POST /api/hotspot/config {"ssid","password","band","channel"} → uci + wifi reload。"""
        body = self.read_json_body(required=True)
        sections = uci_wireless_sections()
        sec_name, sec = find_ap_section(sections)
        if not sec:
            return self.send_json(200, {"ok": False, "error": "hotspot_section_not_found"})
        radio_name = sec.get("device") or ""
        sets = []
        ssid = body.get("ssid")
        if ssid is not None:
            ssid = str(ssid).strip()
            if not ssid or len(ssid) > 32 or any(ord(c) < 32 for c in ssid):
                raise ApiError(400, "bad_request", "invalid_ssid")
            sets.append(("wireless.%s.ssid" % sec_name, ssid))
        password = body.get("password")
        if password is not None:
            password = str(password)
            enc = str(sec.get("encryption") or "none").lower()
            if enc.startswith(("psk", "sae")) and len(password) < 8:
                raise ApiError(400, "bad_request", "password_too_short")
            if len(password) > 63:
                raise ApiError(400, "bad_request", "password_too_long")
            sets.append(("wireless.%s.key" % sec_name, password))
        band = body.get("band")
        if band is not None:
            band = str(band).lower()
            if band not in ("2g", "5g"):
                raise ApiError(400, "bad_request", "invalid_band")
            sets.append(("wireless.%s.band" % radio_name, band))
            sets.append(("wireless.%s.htmode" % radio_name, "HT40" if band == "2g" else "VHT80"))
            if body.get("channel") is None:
                # 换频段后原信道可能失效，默认回 auto，由设备 ACS 决定
                sets.append(("wireless.%s.channel" % radio_name, "auto"))
        channel = body.get("channel")
        if channel is not None:
            channel = str(channel).strip().lower()
            if channel != "auto" and not channel.isdigit():
                raise ApiError(400, "bad_request", "invalid_channel")
            sets.append(("wireless.%s.channel" % radio_name, channel))
        if not sets:
            raise ApiError(400, "bad_request", "nothing_to_set")
        for opt, value in sets:
            rc, out = run_cmd(["uci", "set", "%s=%s" % (opt, value)], timeout=5)
            if rc != 0:
                return self.send_json(200, {"ok": False, "error": "uci_set_failed", "detail": out})
        rc, out = run_cmd(["uci", "commit", "wireless"], timeout=5)
        if rc != 0:
            return self.send_json(200, {"ok": False, "error": "uci_commit_failed", "detail": out})
        rc, out = run_cmd(["wifi", "reload"], timeout=25)
        log_info("hotspot config applied (%d options, wifi reload rc=%s)" % (len(sets), rc))
        return self.send_json(200, {"ok": True, "applied": [o[0] for o in sets]})

    def api_control(self):
        """POST /api/control {"op": "led_on|led_off|wifi_restart|modem_reset|reboot|net_restart"}。"""
        body = self.read_json_body(required=True)
        op = str(body.get("op") or "").strip()
        if op not in ("led_on", "led_off", "wifi_restart", "modem_reset", "reboot", "net_restart"):
            raise ApiError(400, "bad_request", "invalid_op")
        result = {"ok": True, "op": op}
        if op in ("led_on", "led_off"):
            rc, out = run_cmd([MU300_LED, "wake" if op == "led_on" else "sleep"], timeout=8)
            result["ok"] = rc == 0
            if rc != 0:
                result["detail"] = out
        elif op == "wifi_restart":
            off = dash_call("act", {"op": "wifi", "arg": "off"}, timeout=15)
            if not (isinstance(off, dict) and off.get("ok")):
                result["ok"] = False
                result["error"] = "wifi_off_failed"
            else:
                time.sleep(1.5)
                on = dash_call("act", {"op": "wifi", "arg": "on"}, timeout=20)
                result["ok"] = bool(isinstance(on, dict) and on.get("ok"))
                if not result["ok"]:
                    result["error"] = "wifi_on_failed"
        elif op == "modem_reset":
            resp = dash_call("act", {"op": "modem-reset"}, timeout=15)
            result["ok"] = bool(isinstance(resp, dict) and resp.get("ok"))
            if not result["ok"]:
                result["reply"] = resp
        elif op == "reboot":
            resp = dash_call("act", {"op": "reboot"}, timeout=15)
            result["ok"] = bool(isinstance(resp, dict) and resp.get("ok"))
        elif op == "net_restart":
            rc, out = run_cmd(["/etc/init.d/network", "restart"], timeout=25)
            result["ok"] = rc == 0
            if rc != 0:
                result["detail"] = out
        log_info("control op=%s ok=%s" % (op, result["ok"]))
        return self.send_json(200, result)

    # ---- POST 路由 ----

    def route_post(self, path, query):
        if path == "/api/sms":
            return self.api_sms_send()
        if path == "/api/netmode":
            return self.api_netmode()
        if path == "/api/lock":
            return self.api_lock_cell()
        if path in ("/api/lock/reset", "/api/lock/bands"):
            return self.api_lock_bands(reset=(path == "/api/lock/reset"))
        if path == "/api/hotspot":
            return self.api_hotspot_set()
        if path == "/api/hotspot/config":
            return self.api_hotspot_config()
        if path == "/api/control":
            return self.api_control()
        if path == "/api/call/dial":
            return self.api_call_dial()
        if path == "/api/call/answer":
            return self.api_call_simple("ATA", "active", answered=True)
        if path == "/api/call/hangup":
            return self.api_call_simple("AT+CHUP", "idle", answered=False)
        if path == "/api/call/dtmf":
            return self.api_call_dtmf()
        if path == "/api/blacklist":
            return self.api_blacklist_post()
        m = re.fullmatch(r"/api/takecodes/([A-Za-z0-9]+)/taken", path)
        if m:
            return self.api_takecode_taken(m.group(1))
        if path == "/api/takecodes/mark":
            return self.api_takecode_mark()
        m = re.fullmatch(r"/api/bt/(scan|power|pair|pair_reply|connect|disconnect|forget|trust)", path)
        if m:
            body = self.read_json_body()
            action = m.group(1)
            if action == "power":
                resp = bt_call("power", {"enabled": bool(body.get("enabled"))})
                return self.send_json(200, bt_job_wait(resp, timeout=25))
            if action == "scan":
                enabled = body.get("enabled")
                enabled = True if enabled is None else bool(enabled)
                if enabled:
                    # 守护要求先开机才能扫描（power_state off 时直接扫描无效）
                    st = bt_call("status")
                    if isinstance(st, dict) and str(st.get("power_state") or "").lower() != "on":
                        bt_job_wait(bt_call("power", {"enabled": True}), timeout=25)
                return self.send_json(200, bt_call("scan", {"enabled": enabled}))
            if action == "pair_reply":
                inner = {"id": body.get("id"), "accept": bool(body.get("accept")), "value": body.get("value", "")}
                return self.send_json(200, bt_call("pair_reply", inner))
            if action in ("pair", "connect", "disconnect", "forget", "trust"):
                addr = str(body.get("address") or "").strip().upper()
                if not addr:
                    raise ApiError(400, "bad_request", "address_required")
                extra = {"device": addr}
                if action == "trust":
                    extra["enabled"] = bool(body.get("enabled", True))
                resp = bt_call(action, extra)
                timeout = 45 if action in ("pair", "connect") else 12
                return self.send_json(200, bt_job_wait(resp, timeout=timeout))
            raise ApiError(404, "not_found")
        raise ApiError(404, "not_found")

    def api_sms_send(self):
        body = self.read_json_body(required=True)
        number = str(body.get("number") or "").strip()
        text = str(body.get("body") or "")
        if not NUMBER_RE.match(number):
            raise ApiError(400, "bad_request", "invalid_number")
        if not (0 < len(text) <= 2000):
            raise ApiError(400, "bad_request", "invalid_body")
        task = SMS_TASKS.start(number, text)
        log_info("sms send task=%s to=%s len=%d" % (task["id"], number, len(text)))
        return self.send_json(202, {"ok": True, "task": task})

    def api_call_dial(self):
        body = self.read_json_body()
        number = str(body.get("number") or "").strip()
        if not NUMBER_RE.match(number):
            raise ApiError(400, "bad_request", "invalid_number")
        try:
            at("ATD%s;" % number)
        except ForbiddenError as e:
            raise ApiError(403, "forbidden", str(e))
        except (ATUnavailableError, ATTimeoutError, ATError) as e:
            return self.send_json(200, {"ok": False, "error": "at_failed", "detail": str(e)})
        CALLS.dial(number)
        HUB.broadcast({"type": "call_state", "state": "dialing"})
        return self.send_json(200, {"ok": True, "state": "dialing", "number": number})

    def api_call_simple(self, command, state, answered):
        try:
            at(command)
        except ForbiddenError as e:
            raise ApiError(403, "forbidden", str(e))
        except (ATUnavailableError, ATTimeoutError, ATError) as e:
            return self.send_json(200, {"ok": False, "error": "at_failed", "detail": str(e)})
        if answered:
            CALLS.api_answered()
        else:
            CALLS.api_hangup()
        return self.send_json(200, {"ok": True, "state": state})

    def api_call_dtmf(self):
        body = self.read_json_body(required=True)
        key = str(body.get("key") or "")
        if not DTMF_KEY_RE.match(key):
            raise ApiError(400, "bad_request", "invalid_key")
        try:
            at("AT+VTS=%s" % key)
        except ForbiddenError as e:
            raise ApiError(403, "forbidden", str(e))
        except (ATUnavailableError, ATTimeoutError, ATError) as e:
            return self.send_json(200, {"ok": False, "error": "at_failed", "detail": str(e)})
        return self.send_json(200, {"ok": True})

    def api_blacklist_post(self):
        body = self.read_json_body(required=True)
        number = str(body.get("number") or "").strip()
        level = str(body.get("level") or "call+sms").strip()
        note = str(body.get("note") or "").strip()[:100]
        if not BLACKLIST_NUMBER_RE.match(number):
            raise ApiError(400, "bad_request", "invalid_number")
        if level not in VALID_LEVELS:
            raise ApiError(400, "bad_request", "invalid_level")
        entry = {"number": number, "note": note, "level": level}
        with BLACKLIST_LOCK:
            for i, e in enumerate(BLACKLIST):
                if str(e.get("number")) == number:
                    BLACKLIST[i] = entry
                    break
            else:
                BLACKLIST.append(entry)
        save_blacklist()
        log_info("blacklist set %s level=%s" % (number, level))
        return self.send_json(200, {"ok": True, "entry": entry})

    def api_takecode_taken(self, tid):
        if not TAKECODE_ID_RE.match(tid):
            raise ApiError(400, "bad_request", "invalid_id")
        changed = mark_taken({tid.lower()})
        if changed:
            HUB.broadcast({"type": "takecode_update"})
        return self.send_json(200, {"ok": True, "changed": changed})

    def api_takecode_mark(self):
        body = self.read_json_body(required=True)
        ids = body.get("ids")
        if not isinstance(ids, list) or not ids or len(ids) > 500:
            raise ApiError(400, "bad_request", "invalid_ids")
        clean = set()
        for i in ids:
            i = str(i).lower()
            if not TAKECODE_ID_RE.match(i):
                raise ApiError(400, "bad_request", "invalid_ids")
            clean.add(i)
        changed = mark_taken(clean)
        if changed:
            HUB.broadcast({"type": "takecode_update"})
        return self.send_json(200, {"ok": True, "changed": changed})

    # ---- DELETE 路由 ----

    def route_delete(self, path, query):
        m = re.fullmatch(r"/api/sms/([A-Za-z0-9._\-]+)", path)
        if m:
            try:
                deleted = delete_sms(m.group(1))
            except ValueError:
                raise ApiError(400, "bad_request", "invalid_id")
            except OSError as e:
                raise ApiError(500, "internal_error", str(e))
            if not deleted:
                raise ApiError(404, "not_found")
            log_info("sms delete id=%s" % deleted)
            return self.send_json(200, {"ok": True, "deleted": deleted})
        if path == "/api/blacklist":
            number = (query.get("number") or "").strip()
            with BLACKLIST_LOCK:
                before = len(BLACKLIST)
                BLACKLIST[:] = [e for e in BLACKLIST if str(e.get("number")) != number]
                removed = before - len(BLACKLIST)
            if not removed:
                raise ApiError(404, "not_found")
            save_blacklist()
            log_info("blacklist delete %s" % number)
            return self.send_json(200, {"ok": True, "removed": removed})
        raise ApiError(404, "not_found")

    # ---- WebSocket ----

    def handle_ws(self, query):
        supplied = query.get("token")
        if not check_token(supplied):
            hdr = self.headers.get("Authorization") or ""
            if hdr[:7].lower() == "bearer ":
                supplied = hdr[7:].strip()
        if not check_token(supplied):
            raise ApiError(401, "unauthorized")
        upgrade = (self.headers.get("Upgrade") or "").lower()
        key = self.headers.get("Sec-WebSocket-Key")
        if upgrade != "websocket" or not key:
            raise ApiError(400, "bad_request", "websocket_required")
        accept = base64.b64encode(
            hashlib.sha1((key.strip() + WS_GUID).encode("ascii")).digest()).decode("ascii")
        try:
            self.send_response(101, "Switching Protocols")
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", accept)
            self.end_headers()
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, OSError):
            self.close_connection = True
            return
        try:
            self.connection.settimeout(120)
        except OSError:
            pass
        log_info("ws client connected from %s" % self.client_address[0])
        ws = WSClient(self.connection, self.rfile, self.wfile)
        HUB.register(ws)
        try:
            ws.reader_loop()  # 阻塞直到连接关闭
        finally:
            ws.close()
            HUB.unregister(ws)
            self.close_connection = True
            log_info("ws client disconnected (%d left)" % HUB.count())


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def main():
    global TOKEN
    port, level = resolve_port_and_level()
    setup_logging(level)
    load_settings()
    load_blacklist()
    load_call_log()
    load_takecodes()
    try:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        OUTBOX_DIR.mkdir(parents=True, exist_ok=True)
    except OSError as e:
        log_error("data dir init failed: %s" % e)
    TOKEN = ensure_token()

    log_info("f50-gateway %s starting (port=%d, mock=%s)" % (VERSION, port, MOCK))
    for t in (sms_poller, urc_listener, urc_log_tail):
        threading.Thread(target=t, daemon=True, name=t.__name__).start()

    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    server.daemon_threads = True

    def _shutdown(signum, frame):
        log_info("signal %d received, shutting down" % signum)
        STOP.set()
        SMS_WAKE.set()
        threading.Thread(target=server.shutdown, daemon=True).start()

    try:
        import signal
        signal.signal(signal.SIGTERM, _shutdown)
        signal.signal(signal.SIGINT, _shutdown)
    except (ImportError, ValueError, OSError):
        pass

    log_info("listening on 0.0.0.0:%d" % port)
    try:
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        pass
    finally:
        STOP.set()
        SMS_WAKE.set()
        server.server_close()
        log_info("f50-gateway stopped")


if __name__ == "__main__":
    main()
