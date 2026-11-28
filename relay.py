import asyncio
import os
import re
import shutil
import secrets
import time
import logging
import urllib.parse
import mimetypes
import struct
import hashlib
import base64
import json
from pathlib import Path
from collections import defaultdict

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")

# A pairing code is only ever a channel identifier here (4-8 digits). It is used
# verbatim as a storage subdirectory name, so it MUST be validated before use to
# prevent path traversal (e.g. "..", "/etc"). The secret half of the transfer
# password never reaches the relay.
CODE_RE = re.compile(r"[0-9]{4,8}")

def is_valid_code(code: str) -> bool:
    # fullmatch (not match/$) so a trailing newline cannot sneak through:
    # in Python "$" also matches just before a final "\n", "4321\n" would pass.
    return bool(code) and CODE_RE.fullmatch(code) is not None

# Hard upper bounds to keep a single malicious/buggy connection from exhausting RAM.
MAX_WS_FRAME_BYTES = 16 * 1024 * 1024   # 16 MB: one framed chunk is ~256KB; browsers may batch larger
MAX_HTTP_HEADERS = 100
MAX_HTTP_HEADER_BYTES = 64 * 1024

LOOPBACK_ADDRS = ("127.0.0.1", "::1", "localhost")

PORT = 47294
STORAGE_DIR = Path("/opt/relay-server/storage")
STATIC_DIR = Path("/opt/relay-server/static")
STORAGE_DIR.mkdir(parents=True, exist_ok=True)
STATIC_DIR.mkdir(parents=True, exist_ok=True)

# Configurations (Default fallback values; easily configured in /opt/relay-server/relay.conf)
MAX_STORAGE_MB = 200          # Maximum file size for Cloud Staging mode (in Megabytes)
STORED_FILE_TIMEOUT = 3600    # 1 hour before stored files are auto-deleted
LIVE_CODE_TIMEOUT = 600       # 10 minutes wait for live pairing
MIN_FREE_DISK_MB = 500        # Minimum free disk space in MB required on VPS
RATE_LIMIT_WINDOW = 60        # Rate limit sliding window (seconds)
MAX_ATTEMPTS_PER_WINDOW = 30  # Max requests per window per IP

# Load from /opt/relay-server/relay.conf if present
CONFIG_FILE = Path("/opt/relay-server/relay.conf")
if CONFIG_FILE.exists():
    try:
        with open(CONFIG_FILE, "r") as f:
            for line in f:
                line = line.strip()
                if line and not line.startswith("#") and "=" in line:
                    k, v = line.split("=", 1)
                    k, v = k.strip(), v.strip()
                    if k == "MAX_STORAGE_MB":
                        MAX_STORAGE_MB = int(v)
                    elif k == "STORED_FILE_TIMEOUT":
                        STORED_FILE_TIMEOUT = int(v)
                    elif k == "LIVE_CODE_TIMEOUT":
                        LIVE_CODE_TIMEOUT = int(v)
                    elif k == "PORT":
                        PORT = int(v)
                    elif k == "MIN_FREE_DISK_MB":
                        MIN_FREE_DISK_MB = int(v)
    except Exception as e:
        logging.warning(f"Could not parse relay.conf: {e}")

# Environment variables take highest precedence (e.g. from systemd EnvironmentFile)
if "MAX_STORAGE_MB" in os.environ:
    try:
        MAX_STORAGE_MB = int(os.environ["MAX_STORAGE_MB"])
    except ValueError:
        pass
if "PORT" in os.environ:
    try:
        PORT = int(os.environ["PORT"])
    except ValueError:
        pass

MAX_STORAGE_BYTES = MAX_STORAGE_MB * 1024 * 1024
MIN_FREE_DISK_BYTES = MIN_FREE_DISK_MB * 1024 * 1024

# Global state for Live Mode & Active Transfers
pending_senders = {}
pending_receivers = {}
active_live_codes = set()
active_downloads = set()
active_uploads = set()   # codes whose payload.enc is still being written (must not be served)
ip_attempts = defaultdict(list)

def is_rate_limited(ip: str) -> bool:
    if not ip or ip in LOOPBACK_ADDRS:
        return False
    now = time.time()
    recent = [t for t in ip_attempts[ip] if now - t < RATE_LIMIT_WINDOW]
    if len(recent) >= MAX_ATTEMPTS_PER_WINDOW:
        ip_attempts[ip] = recent
        return True
    recent.append(now)
    ip_attempts[ip] = recent
    return False

def prune_ip_attempts() -> None:
    """Drop stale per-IP buckets so the dict cannot grow without bound."""
    now = time.time()
    for ip in list(ip_attempts.keys()):
        fresh = [t for t in ip_attempts[ip] if now - t < RATE_LIMIT_WINDOW]
        if fresh:
            ip_attempts[ip] = fresh
        else:
            del ip_attempts[ip]

async def half_close_write(writer: asyncio.StreamWriter) -> None:
    """Flush asyncio's write buffer, then send a TCP FIN on the write side.

    Using writer.write_eof() (not a raw socket.shutdown) guarantees every byte
    already queued in the transport is delivered before the FIN. A raw
    sock.shutdown(SHUT_WR) races the event loop and can silently drop up to a
    full send buffer of queued data (the tail of the ciphertext / final GCM
    chunk), which the peer then sees as a truncated transfer."""
    try:
        await writer.drain()
    except Exception:
        pass
    try:
        if writer.can_write_eof():
            writer.write_eof()
            await writer.drain()
    except Exception:
        pass

def get_staged_payload_file(code_dir: Path):
    """Returns the path to a fully-staged payload file, or None.

    Returns None while an upload for this code is still in progress so a receiver
    can never download (and then delete) a half-written file."""
    if not code_dir.exists() or not code_dir.is_dir():
        return None
    if code_dir.name in active_uploads:
        return None
    p = code_dir / "payload.enc"
    if p.is_file() and p.stat().st_size > 0:
        return p
    try:
        for f in code_dir.iterdir():
            if f.is_file() and f.name != "meta.json" and f.stat().st_size > 0:
                return f
    except Exception:
        pass
    return None

def is_sender_code_active(code: str) -> bool:
    """Checks if a code is active for a SENDER.
    A sender cannot use a code if another sender is already waiting,
    if a live transfer is active, or if a staged file is on disk.
    (Note: If a receiver is waiting, this returns False so sender pairs with it!)"""
    if code in pending_senders or code in active_live_codes:
        return True
    return get_staged_payload_file(STORAGE_DIR / code) is not None

def is_receiver_code_active(code: str) -> bool:
    """Checks if a code is active for a RECEIVER.
    A receiver cannot start listening if another receiver is already waiting
    (prevents dual-receiving security risk) or if a live transfer is active."""
    return code in pending_receivers or code in active_live_codes

def is_code_allocated(code: str) -> bool:
    """Checks if code is allocated anywhere (used for fresh code generation)."""
    if (code in pending_senders or code in pending_receivers or code in active_live_codes
            or code in active_downloads or code in active_uploads):
        return True
    return get_staged_payload_file(STORAGE_DIR / code) is not None

def generate_available_code() -> str:
    """Generates an unused cryptographically-random code using secrets (CSPRNG).

    The non-cryptographic `random` module is predictable from a handful of
    observed outputs, which would let an attacker pre-claim upcoming codes."""
    for _ in range(100):
        c = f"{secrets.randbelow(900000) + 100000}"
        if not is_code_allocated(c):
            return c
    return f"{secrets.randbelow(90000000) + 10000000}"

def clean_expired_mem():
    """Fast, non-blocking cleanup of in-memory pending sender/receiver waits."""
    now = time.time()
    for store in (pending_senders, pending_receivers):
        expired = []
        for c, item in list(store.items()):
            ts = item["time"] if isinstance(item, dict) else item[2]
            w = item["writer"] if isinstance(item, dict) else item[1]
            r = item.get("reader") if isinstance(item, dict) else None
            is_dead = False
            if w.is_closing():
                is_dead = True
            elif r and r.at_eof():
                is_dead = True
            if now - ts > LIVE_CODE_TIMEOUT or is_dead:
                expired.append(c)
        for c in expired:
            item = store.pop(c, None)
            if item:
                w = item["writer"] if isinstance(item, dict) else item[1]
                try:
                    w.close()
                except Exception:
                    pass
                logging.info(f"[Live] Expired/closed wait for code {c} cleaned up")

def clean_storage_disk():
    """Blocking disk cleanup of expired/empty staged payloads.

    Runs off the event loop (via asyncio.to_thread) so a large rmtree never
    stalls active transfers. Skips codes with an upload still in progress."""
    now = time.time()
    try:
        for code_dir in list(STORAGE_DIR.iterdir()):
            if not code_dir.is_dir():
                continue
            if code_dir.name in active_uploads or code_dir.name in active_downloads:
                continue
            try:
                mtime = code_dir.stat().st_mtime
                if now - mtime > STORED_FILE_TIMEOUT or not any(code_dir.iterdir()):
                    shutil.rmtree(code_dir, ignore_errors=True)
                    logging.info(f"[Store] Expired/empty deleted for code {code_dir.name}")
            except Exception as e:
                logging.error(f"Error checking directory {code_dir}: {e}")
    except Exception as e:
        logging.error(f"Error listing STORAGE_DIR in clean_storage_disk: {e}")

async def cleanup_loop():
    """Periodic maintenance task. Enforces timeouts even on an idle server and
    keeps per-connection latency free of disk I/O."""
    while True:
        try:
            clean_expired_mem()
            prune_ip_attempts()
            await asyncio.to_thread(clean_storage_disk)
        except Exception as e:
            logging.error(f"cleanup_loop error: {e}")
        await asyncio.sleep(30)

# --- WebSocket Framing Helpers (RFC 6455) ---
def ws_make_frame(opcode: int, payload: bytes) -> bytes:
    length = len(payload)
    hdr = bytearray([0x80 | (opcode & 0x0F)])
    if length <= 125:
        hdr.append(length)
    elif length <= 65535:
        hdr.append(126)
        hdr.extend(struct.pack("!H", length))
    else:
        hdr.append(127)
        hdr.extend(struct.pack("!Q", length))
    return bytes(hdr) + payload

async def ws_read_frame(reader: asyncio.StreamReader):
    hdr = await reader.readexactly(2)
    fin_opcode = hdr[0]
    opcode = fin_opcode & 0x0F
    mask_len = hdr[1]
    has_mask = (mask_len & 0x80) != 0
    payload_len = mask_len & 0x7F
    if payload_len == 126:
        payload_len = struct.unpack("!H", await reader.readexactly(2))[0]
    elif payload_len == 127:
        payload_len = struct.unpack("!Q", await reader.readexactly(8))[0]
    if payload_len > MAX_WS_FRAME_BYTES:
        # Refuse to buffer an arbitrarily large (up to 2^63) frame into RAM.
        raise ValueError(f"WebSocket frame too large: {payload_len} bytes")
    mask = await reader.readexactly(4) if has_mask else None
    payload = await reader.readexactly(payload_len)
    if mask and payload:
        # Vectorised unmask: XOR the whole payload against the 4-byte mask tiled
        # to its length in one C-level big-integer operation. The previous
        # per-byte generator cost ~11ms of event-loop CPU per 64KB frame and
        # serialised every other connection behind a single large transfer.
        mask_full = (mask * ((payload_len // 4) + 1))[:payload_len]
        payload = (int.from_bytes(payload, "big") ^ int.from_bytes(mask_full, "big")).to_bytes(payload_len, "big")
    return opcode, payload

# --- Stream Piping Functions ---
async def pipe_tcp_to_tcp(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
    try:
        while not reader.at_eof():
            chunk = await reader.read(65536)
            if not chunk:
                break
            writer.write(chunk)
            await writer.drain()
    except Exception as e:
        logging.debug(f"pipe_tcp_to_tcp finished: {e}")
    finally:
        await half_close_write(writer)
        try:
            writer.close()
            await writer.wait_closed()
        except Exception:
            pass

async def pipe_tcp_to_ws(tcp_reader: asyncio.StreamReader, ws_writer: asyncio.StreamWriter):
    try:
        while not tcp_reader.at_eof():
            chunk = await tcp_reader.read(65536)
            if not chunk:
                break
            ws_writer.write(ws_make_frame(0x2, chunk))
            await ws_writer.drain()
    except Exception as e:
        logging.debug(f"pipe_tcp_to_ws finished: {e}")
    finally:
        try:
            ws_writer.write(ws_make_frame(0x8, b""))
            await ws_writer.drain()
            ws_writer.close()
        except Exception:
            pass

async def pipe_ws_to_tcp(ws_reader: asyncio.StreamReader, tcp_writer: asyncio.StreamWriter):
    try:
        while not ws_reader.at_eof():
            opcode, data = await ws_read_frame(ws_reader)
            if opcode == 0x8:
                break
            # 0x0 = continuation frame of a fragmented message; forwarding its
            # payload too keeps a chunked browser upload byte-exact.
            if opcode in (0x0, 0x1, 0x2):
                tcp_writer.write(data)
                await tcp_writer.drain()
    except Exception as e:
        logging.debug(f"pipe_ws_to_tcp finished: {e}")
    finally:
        await half_close_write(tcp_writer)
        try:
            tcp_writer.close()
            await tcp_writer.wait_closed()
        except Exception:
            pass

async def pipe_ws_to_ws(ws1_reader: asyncio.StreamReader, ws2_writer: asyncio.StreamWriter):
    try:
        while not ws1_reader.at_eof():
            opcode, data = await ws_read_frame(ws1_reader)
            if opcode == 0x8:
                break
            # Forward data frames, re-flagging continuations as binary so the
            # far side receives a well-formed (unfragmented) message.
            if opcode in (0x0, 0x1, 0x2):
                out_opcode = 0x2 if opcode == 0x0 else opcode
                ws2_writer.write(ws_make_frame(out_opcode, data))
                await ws2_writer.drain()
    except Exception as e:
        logging.debug(f"pipe_ws_to_ws finished: {e}")
    finally:
        try:
            ws2_writer.write(ws_make_frame(0x8, b""))
            await ws2_writer.drain()
            ws2_writer.close()
        except Exception:
            pass

# --- Native Android TCP Handlers ---
async def handle_store_upload(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, code: str, legacy_filename: str = ""):
    if not is_valid_code(code):
        writer.write(b"ERROR:INVALID_CODE\n")
        await writer.drain()
        writer.close()
        return

    code_dir = STORAGE_DIR / code
    code_dir.mkdir(parents=True, exist_ok=True)
    payload_file = code_dir / "payload.enc"

    # Store legacy filename if provided (e.g. from older Android SENDER_STORE or web params)
    if legacy_filename:
        try:
            clean_name = os.path.basename(legacy_filename).replace("\r", "").replace("\n", "").strip()
            if clean_name:
                (code_dir / "meta.json").write_text(json.dumps({"filename": clean_name}))
        except Exception as e:
            logging.debug(f"[Store] Could not write meta.json: {e}")

    # Check free disk space before accepting
    free_bytes = shutil.disk_usage(STORAGE_DIR).free
    if free_bytes < MIN_FREE_DISK_BYTES:
        logging.warning(f"[Store] Insufficient disk space on VPS ({free_bytes} bytes free)")
        writer.write(b"ERROR:DISK_FULL\n")
        await writer.drain()
        writer.close()
        shutil.rmtree(code_dir, ignore_errors=True)
        return

    writer.write(b"OK:READY_TO_RECEIVE\n")
    await writer.drain()

    logging.info(f"[Store] Receiving payload for code {code} to disk (max {MAX_STORAGE_MB}MB)...")
    # Mark the upload in progress so a racing receiver cannot download (and
    # delete) the half-written file out from under us.
    active_uploads.add(code)
    upload_ok = False
    try:
        total_read = 0
        with open(payload_file, "wb") as f:
            while not reader.at_eof():
                chunk = await reader.read(65536)
                if not chunk:
                    break
                total_read += len(chunk)
                if total_read > MAX_STORAGE_BYTES:
                    logging.warning(f"[Store] Upload exceeded limit of {MAX_STORAGE_MB} MB for code {code}. Terminating.")
                    writer.write(b"ERROR:FILE_TOO_LARGE\n")
                    await writer.drain()
                    shutil.rmtree(code_dir, ignore_errors=True)
                    return

                f.write(chunk)

        # A clean end only occurs after the sender half-closes its write side;
        # if we broke out with the reader not at EOF, the upload was truncated.
        if not reader.at_eof():
            logging.warning(f"[Store] Upload for code {code} ended before EOF (truncated). Discarding.")
            shutil.rmtree(code_dir, ignore_errors=True)
            try:
                writer.write(b"ERROR:UPLOAD_TRUNCATED\n")
                await writer.drain()
            except Exception:
                pass
            return

        filesize = payload_file.stat().st_size if payload_file.exists() else 0
        if filesize == 0:
            logging.warning(f"[Store] Empty upload received for code {code}. Cleaning up.")
            shutil.rmtree(code_dir, ignore_errors=True)
            writer.write(b"ERROR:EMPTY_PAYLOAD\n")
            await writer.drain()
            return
        upload_ok = True
        logging.info(f"[Store] Successfully saved encrypted payload ({filesize} bytes) for code {code}")
        writer.write(b"OK:UPLOAD_FINISHED\n")
        await writer.drain()
    except Exception as e:
        logging.error(f"[Store] Upload failed for code {code}: {e}")
        shutil.rmtree(code_dir, ignore_errors=True)
    finally:
        # Publish the completed file (remove the in-progress marker) only after
        # it is fully written; on any failure the directory is already gone.
        active_uploads.discard(code)
        if not upload_ok:
            shutil.rmtree(code_dir, ignore_errors=True)
        writer.close()

async def handle_stored_download(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, code: str, code_dir: Path):
    if not is_valid_code(code):
        writer.write(b"ERROR:INVALID_CODE\n")
        await writer.drain()
        writer.close()
        return

    if code in active_downloads:
        logging.warning(f"[Store] Duplicate download rejected for code {code}")
        writer.write(b"ERROR:DOWNLOAD_ALREADY_IN_PROGRESS\n")
        await writer.drain()
        writer.close()
        return

    payload_file = get_staged_payload_file(code_dir)
    if not payload_file:
        writer.write(b"ERROR:FILE_NOT_FOUND\n")
        await writer.drain()
        writer.close()
        # Never delete a directory that has an upload in flight.
        if code not in active_uploads:
            shutil.rmtree(code_dir, ignore_errors=True)
        return

    filesize = payload_file.stat().st_size

    # Retrieve legacy filename if available from meta.json or existing file
    stored_filename = "payload.enc"
    meta_file = code_dir / "meta.json"
    if meta_file.exists():
        try:
            stored_filename = json.loads(meta_file.read_text()).get("filename", "payload.enc")
        except Exception:
            pass
    elif payload_file.name != "payload.enc":
        stored_filename = payload_file.name

    header = f"OK:STORED:{stored_filename}:{filesize}\n".encode("utf-8")
    writer.write(header)
    await writer.drain()

    active_downloads.add(code)
    logging.info(f"[Store] Streaming encrypted payload ({filesize} bytes) to receiver for code {code}...")
    download_success = False
    try:
        with open(payload_file, "rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                writer.write(chunk)
                await writer.drain()

        # Flush the full payload and FIN the write side via the transport (not a
        # raw socket.shutdown, which would race the event loop and drop the tail
        # of the file). Only mark success once every byte has actually drained to
        # the kernel, so a mid-stream disconnect keeps the file for a retry.
        await half_close_write(writer)
        download_success = True
        logging.info(f"[Store] Finished sending payload for code {code}.")

        # Wait for receiver to finish processing and close its socket (with timeout)
        try:
            await asyncio.wait_for(reader.read(), timeout=15.0)
            logging.info(f"[Store] Receiver closed connection cleanly for code {code}.")
        except Exception:
            pass

    except Exception as e:
        logging.error(f"[Store] Failed sending stored file: {e}")
    finally:
        active_downloads.discard(code)
        if download_success:
            shutil.rmtree(code_dir, ignore_errors=True)
        try:
            writer.close()
            await writer.wait_closed()
        except Exception:
            pass

async def pair_and_pipe(s_entry, r_entry, code: str):
    active_live_codes.add(code)
    s_writer = s_entry.get("writer")
    r_writer = r_entry.get("writer")
    try:
        s_reader = s_entry["reader"]
        s_writer = s_entry["writer"]
        s_ws = s_entry["ws"]
        s_local_ip = s_entry.get("local_ip", "")

        r_reader = r_entry["reader"]
        r_writer = r_entry["writer"]
        r_ws = r_entry["ws"]
        r_local_ip = r_entry.get("local_ip", "")
        r_direct_port = r_entry.get("direct_port", "0")

        s_peer = s_writer.get_extra_info('peername')
        s_public_ip = s_peer[0] if s_peer else ""
        r_peer = r_writer.get_extra_info('peername')
        r_public_ip = r_peer[0] if r_peer else ""

        if not s_ws:
            s_writer.write(f"OK:PAIRED:{r_public_ip}:{r_local_ip}:{r_direct_port}\n".encode("utf-8"))
        else:
            msg = json.dumps({"status": "PAIRED", "role": "sender", "peer_ip": r_public_ip})
            s_writer.write(ws_make_frame(0x1, msg.encode("utf-8")))

        if not r_ws:
            r_writer.write(f"OK:PAIRED:{s_public_ip}:{s_local_ip}:0\n".encode("utf-8"))
        else:
            msg = json.dumps({"status": "PAIRED", "role": "receiver", "peer_ip": s_public_ip})
            r_writer.write(ws_make_frame(0x1, msg.encode("utf-8")))

        await asyncio.gather(s_writer.drain(), r_writer.drain())
        logging.info(f"[Live] Paired sender (ws={s_ws}, {s_public_ip}) and receiver (ws={r_ws}, {r_public_ip}) for code {code}")

        if not s_ws and not r_ws:
            t1 = asyncio.create_task(pipe_tcp_to_tcp(s_reader, r_writer))
            t2 = asyncio.create_task(pipe_tcp_to_tcp(r_reader, s_writer))
        elif not s_ws and r_ws:
            t1 = asyncio.create_task(pipe_tcp_to_ws(s_reader, r_writer))
            t2 = asyncio.create_task(pipe_ws_to_tcp(r_reader, s_writer))
        elif s_ws and not r_ws:
            t1 = asyncio.create_task(pipe_ws_to_tcp(s_reader, r_writer))
            t2 = asyncio.create_task(pipe_tcp_to_ws(r_reader, s_writer))
        else:
            t1 = asyncio.create_task(pipe_ws_to_ws(s_reader, r_writer))
            t2 = asyncio.create_task(pipe_ws_to_ws(r_reader, s_writer))

        _, pending = await asyncio.wait([t1, t2], return_when=asyncio.FIRST_COMPLETED)
        for t in pending:
            t.cancel()
            try:
                await t
            except (asyncio.CancelledError, Exception):
                pass
    finally:
        active_live_codes.discard(code)
        for w in (s_writer, r_writer):
            if w is None:
                continue
            try:
                w.close()
                await w.wait_closed()
            except Exception:
                pass

# --- WebSocket Live Relay Handler ---
async def handle_websocket_connection(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, client_ip: str):
    try:
        opcode, data = await asyncio.wait_for(ws_read_frame(reader), timeout=30.0)
        if opcode != 0x1:
            writer.close()
            return
        msg = json.loads(data.decode("utf-8"))
        action = msg.get("action")
        code = str(msg.get("code", "")).strip()

        if not is_valid_code(code):
            writer.write(ws_make_frame(0x1, json.dumps({"status": "ERROR", "error": "INVALID_CODE"}).encode("utf-8")))
            await writer.drain()
            writer.close()
            return

        if action == "RECEIVE":
            code_dir = STORAGE_DIR / code
            # Only report a staged file once it is fully written (not while an
            # upload is still in progress, and not when only meta.json exists).
            if get_staged_payload_file(code_dir) is not None:
                writer.write(ws_make_frame(0x1, json.dumps({"status": "STORED_AVAILABLE", "code": code}).encode("utf-8")))
                await writer.drain()
                writer.close()
                return

            if is_receiver_code_active(code):
                logging.warning(f"[Live WS] Duplicate receiver rejected for code {code} from {client_ip}")
                writer.write(ws_make_frame(0x1, json.dumps({"status": "ERROR", "error": "RECEIVER_ALREADY_WAITING"}).encode("utf-8")))
                await writer.drain()
                writer.close()
                return

            if code in pending_senders:
                s_entry = pending_senders.pop(code)
                r_entry = {"reader": reader, "writer": writer, "time": time.time(), "ws": True, "local_ip": "", "direct_port": "0"}
                await pair_and_pipe(s_entry, r_entry, code)
                return

            pending_receivers[code] = {"reader": reader, "writer": writer, "time": time.time(), "ws": True, "local_ip": "", "direct_port": "0"}
            writer.write(ws_make_frame(0x1, json.dumps({"status": "WAITING", "code": code}).encode("utf-8")))
            await writer.drain()
            logging.info(f"[Live WS] Receiver waiting for code {code} ({client_ip})...")

        elif action in ("SEND_LIVE", "SENDER", "SEND"):
            if is_sender_code_active(code):
                logging.warning(f"[WS] Sender code collision rejected for code {code} from {client_ip}")
                writer.write(ws_make_frame(0x1, json.dumps({"status": "ERROR", "error": "CODE_IN_USE"}).encode("utf-8")))
                await writer.drain()
                writer.close()
                return

            if code in pending_receivers:
                r_entry = pending_receivers.pop(code)
                s_entry = {"reader": reader, "writer": writer, "time": time.time(), "ws": True, "local_ip": ""}
                await pair_and_pipe(s_entry, r_entry, code)
                return

            pending_senders[code] = {"reader": reader, "writer": writer, "time": time.time(), "ws": True, "local_ip": ""}
            writer.write(ws_make_frame(0x1, json.dumps({"status": "WAITING", "code": code}).encode("utf-8")))
            await writer.drain()
            logging.info(f"[Live WS] Sender registered for code {code} ({client_ip}), waiting...")

        else:
            writer.write(ws_make_frame(0x1, json.dumps({"error": "Unknown action"}).encode("utf-8")))
            await writer.drain()
            writer.close()

    except Exception as e:
        logging.error(f"[WS] Error in websocket connection from {client_ip}: {e}")
        writer.close()

# --- HTTP Request Handler ---
async def handle_http_request(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, first_line: str, client_ip: str):
    try:
        parts = first_line.split(" ")
        method = parts[0].upper()
        full_path = parts[1] if len(parts) > 1 else "/"
        parsed_url = urllib.parse.urlparse(full_path)
        path = parsed_url.path
        query = urllib.parse.parse_qs(parsed_url.query)

        headers = {}
        header_bytes = 0
        header_count = 0
        while True:
            h_line = await asyncio.wait_for(reader.readline(), timeout=10.0)
            if not h_line:
                break
            header_bytes += len(h_line)
            header_count += 1
            if header_count > MAX_HTTP_HEADERS or header_bytes > MAX_HTTP_HEADER_BYTES:
                # Refuse an unbounded header section (slow-loris / memory abuse).
                writer.write(b"HTTP/1.1 431 Request Header Fields Too Large\r\nConnection: close\r\n\r\n")
                await writer.drain()
                writer.close()
                return
            h_decoded = h_line.decode("utf-8", errors="ignore").strip()
            if not h_decoded:
                break
            if ":" in h_decoded:
                k, v = h_decoded.split(":", 1)
                headers[k.strip().lower()] = v.strip()

        # Trust X-Forwarded-For / X-Real-IP only when the TCP peer is the local
        # reverse proxy. Otherwise a direct client could spoof its source IP to
        # defeat rate limiting. `client_ip` here is still the raw TCP peer.
        trust_proxy = client_ip in LOOPBACK_ADDRS
        if trust_proxy:
            forwarded_for = headers.get("x-forwarded-for", "")
            if forwarded_for:
                real_ip = forwarded_for.split(",")[0].strip()
                if real_ip:
                    client_ip = real_ip
            elif "x-real-ip" in headers:
                client_ip = headers["x-real-ip"].strip()

        # Rate-limit on the resolved client IP. The pre-parse check in
        # handle_client exempts loopback (the proxy), so web traffic would be
        # unlimited without this second check against the real forwarded IP.
        if is_rate_limited(client_ip):
            logging.warning(f"Rate limited IP: {client_ip}")
            body = b'{"error": "RATE_LIMITED"}'
            writer.write(
                b"HTTP/1.1 429 Too Many Requests\r\n"
                b"Content-Type: application/json\r\n"
                b"Access-Control-Allow-Origin: *\r\n"
                b"Content-Length: " + str(len(body)).encode() + b"\r\n"
                b"Connection: close\r\n\r\n" + body
            )
            await writer.drain()
            writer.close()
            return

        # Handle CORS OPTIONS Preflight
        if method == "OPTIONS":
            resp = (
                b"HTTP/1.1 204 No Content\r\n"
                b"Access-Control-Allow-Origin: *\r\n"
                b"Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                b"Access-Control-Allow-Headers: *\r\n"
                b"Connection: close\r\n\r\n"
            )
            writer.write(resp)
            await writer.drain()
            writer.close()
            return

        # Handle WebSocket Upgrade
        if headers.get("upgrade", "").lower() == "websocket" and path == "/ws":
            key = headers.get("sec-websocket-key", "")
            accept_val = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
            resp = (
                b"HTTP/1.1 101 Switching Protocols\r\n"
                b"Upgrade: websocket\r\n"
                b"Connection: Upgrade\r\n"
                b"Sec-WebSocket-Accept: " + accept_val.encode() + b"\r\n\r\n"
            )
            writer.write(resp)
            await writer.drain()
            await handle_websocket_connection(reader, writer, client_ip)
            return

        # API: Available Code generator (guarantees collision-free PIN)
        if path == "/api/available-code":
            new_code = generate_available_code()
            body = json.dumps({
                "code": new_code,
                "max_storage_mb": MAX_STORAGE_MB,
                "max_storage_bytes": MAX_STORAGE_BYTES
            }).encode("utf-8")
            resp = (
                b"HTTP/1.1 200 OK\r\n"
                b"Content-Type: application/json\r\n"
                b"Access-Control-Allow-Origin: *\r\n"
                b"Cache-Control: no-cache, no-store, must-revalidate\r\n"
                b"Content-Length: " + str(len(body)).encode() + b"\r\n"
                b"Connection: close\r\n\r\n" + body
            )
            writer.write(resp)
            await writer.drain()
            writer.close()
            return

        # API: Server Configuration (Limits & settings)
        if path == "/api/config":
            body = json.dumps({
                "max_storage_mb": MAX_STORAGE_MB,
                "max_storage_bytes": MAX_STORAGE_BYTES,
                "stored_file_timeout": STORED_FILE_TIMEOUT,
                "live_code_timeout": LIVE_CODE_TIMEOUT
            }).encode("utf-8")
            resp = (
                b"HTTP/1.1 200 OK\r\n"
                b"Content-Type: application/json\r\n"
                b"Access-Control-Allow-Origin: *\r\n"
                b"Cache-Control: no-cache, no-store, must-revalidate\r\n"
                b"Content-Length: " + str(len(body)).encode() + b"\r\n"
                b"Connection: close\r\n\r\n" + body
            )
            writer.write(resp)
            await writer.drain()
            writer.close()
            return

        # API: Info check (Zero-Trust: does not leak filenames unless stored via legacy upload)
        if path == "/api/info":
            code = query.get("code", [""])[0].strip()
            if not is_valid_code(code):
                body = json.dumps({"exists": False}).encode("utf-8")
                writer.write(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                    b"Access-Control-Allow-Origin: *\r\nContent-Length: " + str(len(body)).encode() +
                    b"\r\nConnection: close\r\n\r\n" + body
                )
                await writer.drain()
                writer.close()
                return
            code_dir = STORAGE_DIR / code
            payload_file = get_staged_payload_file(code_dir)
            if code in active_live_codes:
                body = json.dumps({"exists": True, "mode": "active_transfer"}).encode("utf-8")
            elif code in active_downloads:
                body = json.dumps({"exists": True, "mode": "active_download"}).encode("utf-8")
            elif payload_file:
                filesize = payload_file.stat().st_size
                body_dict = {"exists": True, "mode": "stored", "filesize": filesize}
                meta_file = code_dir / "meta.json"
                if meta_file.exists():
                    try:
                        m_name = json.loads(meta_file.read_text()).get("filename", "")
                        if m_name:
                            body_dict["filename"] = m_name
                    except Exception:
                        pass
                body = json.dumps(body_dict).encode("utf-8")
            elif code in pending_senders:
                body = json.dumps({"exists": True, "mode": "live_sender"}).encode("utf-8")
            elif code in pending_receivers:
                body = json.dumps({"exists": True, "mode": "live_receiver"}).encode("utf-8")
            else:
                body = json.dumps({"exists": False}).encode("utf-8")

            resp = (
                b"HTTP/1.1 200 OK\r\n"
                b"Content-Type: application/json\r\n"
                b"Access-Control-Allow-Origin: *\r\n"
                b"Content-Length: " + str(len(body)).encode() + b"\r\n"
                b"Connection: close\r\n\r\n" + body
            )
            writer.write(resp)
            await writer.drain()
            writer.close()
            return

        # API: Upload (Zero-Trust: stores payload.enc; supports legacy ?filename= / X-Filename fallback)
        if method == "POST" and path == "/api/upload":
            code = query.get("code", [""])[0].strip()
            legacy_filename = query.get("filename", [""])[0].strip()
            if not legacy_filename and "x-filename" in headers:
                legacy_filename = urllib.parse.unquote(headers["x-filename"].strip())

            if not is_valid_code(code):
                err_body = b'{"error": "INVALID_CODE"}'
                writer.write(b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + str(len(err_body)).encode() + b"\r\nConnection: close\r\n\r\n" + err_body)
                await writer.drain()
                writer.close()
                return

            if is_sender_code_active(code) or code in pending_receivers:
                logging.warning(f"[Web Store] Sender code collision rejected for code {code} from {client_ip}")
                err_body = json.dumps({"error": "CODE_IN_USE"}).encode("utf-8")
                writer.write(
                    b"HTTP/1.1 409 Conflict\r\n"
                    b"Content-Type: application/json\r\n"
                    b"Access-Control-Allow-Origin: *\r\n"
                    b"Content-Length: " + str(len(err_body)).encode() + b"\r\n"
                    b"Connection: close\r\n\r\n" + err_body
                )
                await writer.drain()
                writer.close()
                return

            # Check free disk space before accepting upload
            free_bytes = shutil.disk_usage(STORAGE_DIR).free
            if free_bytes < MIN_FREE_DISK_BYTES:
                logging.warning(f"[Web Store] Insufficient disk space on VPS ({free_bytes} bytes free)")
                err_body = json.dumps({"error": "DISK_FULL", "message": "Server storage is full. Please use Live Direct Relay."}).encode("utf-8")
                writer.write(
                    b"HTTP/1.1 507 Insufficient Storage\r\n"
                    b"Content-Type: application/json\r\n"
                    b"Access-Control-Allow-Origin: *\r\n"
                    b"Content-Length: " + str(len(err_body)).encode() + b"\r\n"
                    b"Connection: close\r\n\r\n" + err_body
                )
                await writer.drain()
                writer.close()
                return

            try:
                content_length = int(headers.get("content-length", 0))
            except ValueError:
                content_length = -1
            if content_length <= 0:
                err_body = json.dumps({"error": "EMPTY_PAYLOAD", "message": "Missing, invalid or empty Content-Length."}).encode("utf-8")
                writer.write(b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + str(len(err_body)).encode() + b"\r\nConnection: close\r\n\r\n" + err_body)
                await writer.drain()
                writer.close()
                return

            if content_length > MAX_STORAGE_BYTES:
                logging.warning(f"[Web Store] Upload rejected: Content-Length {content_length} exceeds limit {MAX_STORAGE_BYTES} bytes ({MAX_STORAGE_MB} MB) from {client_ip}")
                err_body = json.dumps({
                    "error": "FILE_TOO_LARGE",
                    "max_storage_mb": MAX_STORAGE_MB,
                    "message": f"File size exceeds Cloud Staging limit of {MAX_STORAGE_MB} MB. Please use Live Direct Relay for larger files."
                }).encode("utf-8")
                writer.write(
                    b"HTTP/1.1 413 Payload Too Large\r\n"
                    b"Content-Type: application/json\r\n"
                    b"Access-Control-Allow-Origin: *\r\n"
                    b"Content-Length: " + str(len(err_body)).encode() + b"\r\n"
                    b"Connection: close\r\n\r\n" + err_body
                )
                await writer.drain()
                writer.close()
                return

            code_dir = STORAGE_DIR / code
            code_dir.mkdir(parents=True, exist_ok=True)
            payload_file = code_dir / "payload.enc"

            if legacy_filename:
                try:
                    clean_name = os.path.basename(legacy_filename).replace("\r", "").replace("\n", "").strip()
                    if clean_name:
                        (code_dir / "meta.json").write_text(json.dumps({"filename": clean_name}))
                except Exception as e:
                    logging.debug(f"[Web Store] Could not write meta.json: {e}")

            logging.info(f"[Web Store] Receiving payload ({content_length} bytes) for code {code} from {client_ip} (limit {MAX_STORAGE_MB} MB)...")
            bytes_left = content_length
            total_read = 0
            # Track the in-progress upload so a racing receiver cannot download or
            # delete the half-written file.
            active_uploads.add(code)
            upload_ok = False
            try:
                with open(payload_file, "wb") as f:
                    while bytes_left > 0:
                        chunk = await reader.read(min(bytes_left, 65536))
                        if not chunk:
                            break
                        total_read += len(chunk)
                        if total_read > MAX_STORAGE_BYTES:
                            logging.warning(f"[Web Store] Upload exceeded limit of {MAX_STORAGE_MB} MB mid-stream for code {code}. Aborting.")
                            err_body = json.dumps({
                                "error": "FILE_TOO_LARGE",
                                "max_storage_mb": MAX_STORAGE_MB,
                                "message": f"File size exceeded Cloud Staging limit of {MAX_STORAGE_MB} MB."
                            }).encode("utf-8")
                            writer.write(
                                b"HTTP/1.1 413 Payload Too Large\r\n"
                                b"Content-Type: application/json\r\n"
                                b"Access-Control-Allow-Origin: *\r\n"
                                b"Content-Length: " + str(len(err_body)).encode() + b"\r\n"
                                b"Connection: close\r\n\r\n" + err_body
                            )
                            await writer.drain()
                            return
                        f.write(chunk)
                        bytes_left -= len(chunk)

                # Client disconnected before sending the full Content-Length:
                # reject the truncated payload instead of saving it as complete.
                if bytes_left > 0:
                    logging.warning(f"[Web Store] Upload for code {code} truncated ({total_read}/{content_length} bytes). Discarding.")
                    err_body = json.dumps({"error": "UPLOAD_TRUNCATED", "message": "Upload ended before Content-Length was reached."}).encode("utf-8")
                    try:
                        writer.write(b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + str(len(err_body)).encode() + b"\r\nConnection: close\r\n\r\n" + err_body)
                        await writer.drain()
                    except Exception:
                        pass
                    return

                filesize = payload_file.stat().st_size
                upload_ok = True
                logging.info(f"[Web Store] Successfully saved encrypted payload ({filesize} bytes) for code {code}")
            finally:
                active_uploads.discard(code)
                if not upload_ok:
                    shutil.rmtree(code_dir, ignore_errors=True)
                    try:
                        writer.close()
                    except Exception:
                        pass

            resp_data = {"status": "ok", "bytes": filesize}
            if legacy_filename:
                resp_data["filename"] = os.path.basename(legacy_filename)
            body = json.dumps(resp_data).encode("utf-8")
            resp = (
                b"HTTP/1.1 200 OK\r\n"
                b"Content-Type: application/json\r\n"
                b"Access-Control-Allow-Origin: *\r\n"
                b"Content-Length: " + str(len(body)).encode() + b"\r\n"
                b"Connection: close\r\n\r\n" + body
            )
            writer.write(resp)
            await writer.drain()
            writer.close()
            return

        # API: Download (Streams payload directly; sets Content-Disposition if filename known)
        if method == "GET" and path == "/api/download":
            code = query.get("code", [""])[0].strip()
            req_filename = query.get("filename", [""])[0].strip()

            if not is_valid_code(code):
                err_body = b'{"error": "INVALID_CODE"}'
                writer.write(b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + str(len(err_body)).encode() + b"\r\nConnection: close\r\n\r\n" + err_body)
                await writer.drain()
                writer.close()
                return

            if code in active_downloads:
                logging.warning(f"[Web Store] Duplicate download rejected for code {code} from {client_ip}")
                err_body = b'{"error": "Download already in progress"}'
                writer.write(b"HTTP/1.1 409 Conflict\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + str(len(err_body)).encode() + b"\r\nConnection: close\r\n\r\n" + err_body)
                await writer.drain()
                writer.close()
                return

            code_dir = STORAGE_DIR / code
            payload_file = get_staged_payload_file(code_dir)
            if not payload_file:
                err_body = b'{"error": "File not found or expired"}'
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: " + str(len(err_body)).encode() + b"\r\nConnection: close\r\n\r\n" + err_body)
                await writer.drain()
                writer.close()
                return

            filesize = payload_file.stat().st_size

            dl_filename = ""
            if req_filename:
                dl_filename = os.path.basename(req_filename)
            else:
                meta_file = code_dir / "meta.json"
                if meta_file.exists():
                    try:
                        dl_filename = json.loads(meta_file.read_text()).get("filename", "")
                    except Exception:
                        pass
                elif payload_file.name != "payload.enc":
                    dl_filename = payload_file.name

            cd_header = ""
            if dl_filename:
                # Strip CR/LF/control chars before they reach the response header,
                # otherwise a crafted ?filename= injects arbitrary headers
                # (response splitting / Set-Cookie) on the relay's own domain.
                dl_filename = re.sub(r"[\x00-\x1f\x7f]", "", dl_filename)
            if dl_filename:
                safe_name = urllib.parse.quote(dl_filename, encoding='utf-8', safe='')
                ascii_fallback = dl_filename.encode('ascii', 'replace').decode('ascii').replace('"', '_')
                cd_header = f'Content-Disposition: attachment; filename="{ascii_fallback}"; filename*=UTF-8\'\'{safe_name}\r\n'

            hdr = (
                f"HTTP/1.1 200 OK\r\n"
                f"Content-Type: application/octet-stream\r\n"
                f"Content-Length: {filesize}\r\n"
                f"Access-Control-Allow-Origin: *\r\n"
                f"Access-Control-Expose-Headers: Content-Disposition, Content-Length\r\n"
                f"{cd_header}"
                f"Connection: close\r\n\r\n"
            ).encode("utf-8")
            writer.write(hdr)
            await writer.drain()

            active_downloads.add(code)
            logging.info(f"[Web Store] Streaming encrypted payload to web client for code {code} ({client_ip})...")
            download_success = False
            try:
                with open(payload_file, "rb") as f:
                    while True:
                        c = f.read(65536)
                        if not c:
                            break
                        writer.write(c)
                        await writer.drain()
                # Only treat the download as complete once the whole payload has
                # actually drained; a mid-stream disconnect keeps the file.
                await half_close_write(writer)
                download_success = True
                logging.info(f"[Web Store] Finished streaming payload for code {code}.")
            except Exception as e:
                logging.error(f"[Web Store] Download error: {e}")
            finally:
                active_downloads.discard(code)
                if download_success:
                    shutil.rmtree(code_dir, ignore_errors=True)
                writer.close()
            return

        # Static file delivery
        req_file = path.lstrip("/") or "index.html"
        safe_path = (STATIC_DIR / req_file).resolve()
        try:
            safe_path.relative_to(STATIC_DIR.resolve())
        except ValueError:
            err = b"Forbidden"
            writer.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 9\r\nConnection: close\r\n\r\n" + err)
            await writer.drain()
            writer.close()
            return

        if not safe_path.is_file():
            if (STATIC_DIR / "index.html").is_file():
                safe_path = (STATIC_DIR / "index.html").resolve()
            else:
                err = b"Not Found"
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: close\r\n\r\n" + err)
                await writer.drain()
                writer.close()
                return

        ctype, _ = mimetypes.guess_type(str(safe_path))
        if safe_path.suffix == ".js":
            ctype = "application/javascript"
        elif safe_path.suffix == ".css":
            ctype = "text/css"
        elif safe_path.suffix == ".svg":
            ctype = "image/svg+xml"
        elif safe_path.suffix == ".html":
            ctype = "text/html; charset=utf-8"

        with open(safe_path, "rb") as f:
            content = f.read()

        resp = (
            f"HTTP/1.1 200 OK\r\n"
            f"Content-Type: {ctype or 'application/octet-stream'}\r\n"
            f"Content-Length: {len(content)}\r\n"
            f"Cache-Control: no-cache, no-store, must-revalidate, max-age=0\r\n"
            f"Pragma: no-cache\r\n"
            f"Expires: 0\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("utf-8") + content
        writer.write(resp)
        await writer.drain()
        writer.close()

    except Exception as e:
        logging.error(f"Error handling HTTP request from {client_ip}: {e}")
        writer.close()

# --- Main Master Multiplexer ---
async def handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
    peer = writer.get_extra_info('peername')
    client_ip = peer[0] if peer else "unknown"

    # First-pass limit on the raw TCP peer (catches direct floods on :47294).
    # Loopback is exempt here because the reverse proxy shares that address; the
    # HTTP handler re-checks the real forwarded IP after parsing headers.
    if is_rate_limited(client_ip):
        logging.warning(f"Rate limited IP: {client_ip}")
        writer.write(b"ERROR:RATE_LIMITED\n")
        await writer.drain()
        writer.close()
        return

    try:
        line = await asyncio.wait_for(reader.readline(), timeout=15.0)
        decoded = line.decode('utf-8', errors='ignore').strip()

        # Check for HTTP request
        if decoded.startswith(("GET ", "POST ", "HEAD ", "OPTIONS ", "PUT ", "DELETE ")):
            await handle_http_request(reader, writer, decoded, client_ip)
            return

        # Native Netcat Android commands
        parts = decoded.split(":")
        command = parts[0]

        if command in ("SENDER", "SENDER_LIVE"):
            if len(parts) < 2:
                writer.write(b"ERROR:INVALID_SYNTAX\n")
                writer.close()
                return
            code = parts[1]
            s_local_ip = parts[2] if len(parts) > 2 else ""

            if not is_valid_code(code):
                writer.write(b"ERROR:INVALID_CODE\n")
                await writer.drain()
                writer.close()
                return

            # Check collision: only reject if another SENDER is active or code staged
            if is_sender_code_active(code):
                logging.warning(f"[Live] Sender code collision rejected for code {code} from {client_ip}")
                writer.write(b"ERROR:CODE_IN_USE\n")
                await writer.drain()
                writer.close()
                return

            s_entry = {"reader": reader, "writer": writer, "time": time.time(), "ws": False, "local_ip": s_local_ip}

            if code in pending_receivers:
                r_entry = pending_receivers.pop(code)
                await pair_and_pipe(s_entry, r_entry, code)
            else:
                pending_senders[code] = s_entry
                writer.write(b"WAITING\n")
                await writer.drain()
                logging.info(f"[Live] Sender registered with code {code} (local={s_local_ip}), waiting...")

        elif command == "SENDER_STORE":
            if len(parts) < 2:
                writer.write(b"ERROR:SYNTAX_SENDER_STORE:<CODE>\n")
                writer.close()
                return
            code = parts[1].strip()
            legacy_filename = ":".join(parts[2:]).strip() if len(parts) > 2 else ""

            if not is_valid_code(code):
                writer.write(b"ERROR:INVALID_CODE\n")
                await writer.drain()
                writer.close()
                return

            # Check collision: reject if another sender is active, a file is
            # staged, OR a live receiver is already waiting on this code (a
            # stored upload cannot pair with it, so it would be stranded).
            if is_sender_code_active(code) or code in pending_receivers:
                logging.warning(f"[Store] Sender code collision rejected for code {code} from {client_ip}")
                writer.write(b"ERROR:CODE_IN_USE\n")
                await writer.drain()
                writer.close()
                return

            await handle_store_upload(reader, writer, code, legacy_filename)

        elif command == "RECEIVER":
            if len(parts) < 2:
                writer.write(b"ERROR:INVALID_SYNTAX\n")
                writer.close()
                return
            code = parts[1]
            r_local_ip = parts[2] if len(parts) > 2 else ""
            r_direct_port = parts[3] if len(parts) > 3 else "0"

            if not is_valid_code(code):
                writer.write(b"ERROR:INVALID_CODE\n")
                await writer.drain()
                writer.close()
                return

            code_dir = STORAGE_DIR / code
            if get_staged_payload_file(code_dir) is not None:
                await handle_stored_download(reader, writer, code, code_dir)
                return

            # Check collision: prevent multiple receivers listening on the same code simultaneously
            if is_receiver_code_active(code):
                logging.warning(f"[Live] Duplicate receiver rejected for code {code} from {client_ip}")
                writer.write(b"ERROR:RECEIVER_ALREADY_WAITING\n")
                await writer.drain()
                writer.close()
                return

            r_entry = {"reader": reader, "writer": writer, "time": time.time(), "ws": False, "local_ip": r_local_ip, "direct_port": r_direct_port}

            if code in pending_senders:
                s_entry = pending_senders.pop(code)
                await pair_and_pipe(s_entry, r_entry, code)
                return

            pending_receivers[code] = r_entry
            writer.write(b"WAITING\n")
            await writer.drain()
            logging.info(f"[Live] Receiver waiting for code {code} (local={r_local_ip}:{r_direct_port})...")

        else:
            logging.warning(f"Suspicious request from {client_ip}: {decoded[:50]}")
            writer.write(b"ERROR:UNKNOWN_COMMAND\n")
            await writer.drain()
            writer.close()

    except asyncio.TimeoutError:
        writer.close()
    except Exception as e:
        logging.error(f"Error handling client {client_ip}: {e}")
        writer.close()

async def main():
    server = await asyncio.start_server(handle_client, "0.0.0.0", PORT)
    logging.info(f"Relay server listening on 0.0.0.0:{PORT} (True Zero-Trust E2EE multiplexed)")
    logging.info(f"Config: MAX_STORAGE_MB={MAX_STORAGE_MB}MB, TIMEOUT={STORED_FILE_TIMEOUT}s, MIN_FREE_DISK={MIN_FREE_DISK_MB}MB")
    # Periodic maintenance runs independently of incoming connections so timeouts
    # are enforced on an idle server and disk I/O never blocks a transfer.
    cleanup_task = asyncio.create_task(cleanup_loop())
    try:
        async with server:
            await server.serve_forever()
    finally:
        cleanup_task.cancel()

if __name__ == "__main__":
    asyncio.run(main())
