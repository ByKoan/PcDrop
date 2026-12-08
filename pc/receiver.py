#!/usr/bin/env python3
import argparse
import json
import os
import platform
import secrets
import socket
import string
import sys
import threading
import time
from pathlib import Path

BEACON_PORT = 45454
TCP_PORT = 45455
CHUNK = 256 * 1024
HOSTNAME = socket.gethostname()

PIN = ""
_fails = {}
_fails_lock = threading.Lock()
_seen = {}


def fmt(n):
    n = float(n)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024 or unit == "TB":
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024


def err(msg, code=""):
    return {"ok": False, "error": msg, "code": code}


def reply(conn, obj):
    conn.sendall((json.dumps(obj) + "\n").encode("utf-8"))


def load_pin(new=False):
    f = Path.home() / ".pcdrop_pin"
    if f.exists() and not new:
        p = f.read_text().strip()
        if p.isdigit() and len(p) == 6:
            return p
    p = "".join(secrets.choice(string.digits) for _ in range(6))
    f.write_text(p)
    return p


def locked_out(ip):
    with _fails_lock:
        now = time.time()
        recent = [t for t in _fails.get(ip, []) if now - t < 60]
        _fails[ip] = recent
        return len(recent) >= 5


def register_fail(ip):
    with _fails_lock:
        _fails.setdefault(ip, []).append(time.time())


def safe_name(name):
    name = os.path.basename(str(name).replace("\\", "/")).strip()
    for ch in '<>:"/\\|?*':
        name = name.replace(ch, "_")
    name = "".join(c for c in name if ord(c) >= 32)
    return name.rstrip(" .") or "archivo"


def unique_path(folder, name):
    p = Path(folder) / name
    if not p.exists():
        return p
    stem, suf = os.path.splitext(name)
    i = 1
    while True:
        p = Path(folder) / f"{stem} ({i}){suf}"
        if not p.exists():
            return p
        i += 1


def roots():
    home = str(Path.home())
    out = [{"name": f"Inicio ({home})", "path": home}]
    if os.name == "nt":
        for c in string.ascii_uppercase:
            d = f"{c}:\\"
            if os.path.exists(d):
                out.append({"name": f"Unidad {c}:", "path": d})
    else:
        out.append({"name": "Raíz (/)", "path": "/"})
    return out


def op_hello(req):
    return {"ok": True, "name": HOSTNAME, "os": platform.system(), "home": str(Path.home())}


def op_ls(req):
    path = req.get("path") or ""
    if not path:
        return {"ok": True, "path": "", "parent": None, "entries": roots()}
    p = os.path.abspath(path)
    if not os.path.isdir(p):
        return err("La carpeta no existe", "nodir")
    parent = os.path.dirname(p)
    parent = "" if parent == p else parent
    entries = []
    try:
        with os.scandir(p) as it:
            for e in it:
                try:
                    if e.is_dir() and not e.name.startswith("."):
                        entries.append({"name": e.name, "path": e.path})
                except OSError:
                    pass
    except PermissionError:
        return err("Sin permiso para leer esa carpeta", "denied")
    entries.sort(key=lambda x: x["name"].casefold())
    return {"ok": True, "path": p, "parent": parent, "entries": entries}


def op_mkdir(req):
    parent = req.get("parent") or ""
    if not parent:
        return err("Carpeta padre no válida")
    target = Path(os.path.abspath(parent)) / safe_name(req.get("name", ""))
    target.mkdir(parents=True, exist_ok=True)
    return {"ok": True, "path": str(target)}


def op_put(req, f):
    dest = Path(os.path.abspath(req["dest"]))
    dest.mkdir(parents=True, exist_ok=True)
    size = int(req["size"])
    target = unique_path(dest, safe_name(req["name"]))
    part = target.with_name(target.name + ".part")
    print(f"[recibiendo] {target.name} ({fmt(size)}) -> {dest}", flush=True)
    got = 0
    t0 = time.time()
    try:
        with open(part, "wb") as out:
            while got < size:
                chunk = f.read(min(CHUNK, size - got))
                if not chunk:
                    raise ConnectionError("conexión interrumpida")
                out.write(chunk)
                got += len(chunk)
    except Exception:
        try:
            part.unlink()
        except OSError:
            pass
        print(f"[error] {target.name}: transferencia interrumpida", flush=True)
        raise
    os.replace(part, target)
    dt = max(time.time() - t0, 0.001)
    print(f"[ok] {target.name} ({fmt(size / dt)}/s)", flush=True)
    return {"ok": True, "saved_as": target.name, "path": str(target)}


def handle(conn, addr):
    ip = addr[0]
    try:
        conn.settimeout(30)
        f = conn.makefile("rb")
        line = f.readline(65536)
        if not line:
            return
        req = json.loads(line.decode("utf-8"))
        if locked_out(ip):
            reply(conn, err("Demasiados intentos. Espera un minuto.", "locked"))
            return
        if not secrets.compare_digest(str(req.get("pin", "")).encode(), PIN.encode()):
            register_fail(ip)
            reply(conn, err("PIN incorrecto", "bad_pin"))
            return
        now = time.time()
        if now - _seen.get(ip, 0) > 10:
            print(f"[movil] conectado desde {ip}", flush=True)
        _seen[ip] = now
        op = req.get("op")
        if op == "hello":
            reply(conn, op_hello(req))
        elif op == "ls":
            reply(conn, op_ls(req))
        elif op == "mkdir":
            reply(conn, op_mkdir(req))
        elif op == "put":
            reply(conn, op_put(req, f))
        else:
            reply(conn, err("Operación desconocida"))
    except Exception as e:  # noqa
        try:
            reply(conn, err(str(e)))
        except Exception:
            pass
    finally:
        try:
            conn.close()
        except OSError:
            pass


def broadcast_targets():
    targets = {"255.255.255.255"}
    try:
        for ip in socket.gethostbyname_ex(HOSTNAME)[2]:
            if not ip.startswith("127."):
                targets.add(ip.rsplit(".", 1)[0] + ".255")
    except OSError:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        targets.add(s.getsockname()[0].rsplit(".", 1)[0] + ".255")
        s.close()
    except OSError:
        pass
    return targets


def beacon_loop(port):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    payload = json.dumps({"app": "pcdrop", "v": 1, "name": HOSTNAME,
                          "os": platform.system(), "port": port}).encode()
    targets, last = broadcast_targets(), time.time()
    while True:
        if time.time() - last > 10:
            targets, last = broadcast_targets(), time.time()
        for t in targets:
            try:
                sock.sendto(payload, (t, BEACON_PORT))
            except OSError:
                pass
        time.sleep(1)


def local_ips():
    try:
        return [i for i in socket.gethostbyname_ex(HOSTNAME)[2] if not i.startswith("127.")]
    except OSError:
        return []


def main():
    global PIN
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=TCP_PORT)
    ap.add_argument("--new-pin", action="store_true", help="genera un PIN nuevo")
    args = ap.parse_args()
    PIN = load_pin(args.new_pin)

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", args.port))
    srv.listen(16)
    threading.Thread(target=beacon_loop, args=(args.port,), daemon=True).start()

    print("=" * 52)
    print(f" PcDrop receptor - {HOSTNAME} ({platform.system()})")
    print(f" PIN para el móvil : {PIN}")
    print(f" IP(s) de este PC  : {', '.join(local_ips()) or 'desconocida'}  (puerto {args.port})")
    print(" Esperando al móvil... (Ctrl+C para salir)")
    print("=" * 52, flush=True)
    try:
        while True:
            conn, addr = srv.accept()
            threading.Thread(target=handle, args=(conn, addr), daemon=True).start()
    except KeyboardInterrupt:
        print("\nAdiós")


if __name__ == "__main__":
    main()
