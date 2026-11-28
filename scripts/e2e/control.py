"""The host side of the e2e tests (scripts/e2e.sh): owns the throwaway ezvpn
servers, serves the fixture site, and lets a test restart a server.

Everything listens on the servers' own tunnel addresses (bound with
IP_FREEBIND, so a socket outlives the TUN device that carries its address
across a server restart): the emulator, which cannot see this machine, reaches
them only through the VPN, so whatever answers proves the tunnel carried it.

    python3 -I scripts/e2e/control.py <pid file> <site port> <control port> <servers.json> <www dir> <address>...

scripts/e2e.sh starts it as this user with CAP_NET_ADMIN in its ambient set
(sudo setpriv), which the servers it starts inherit, and the `ip` commands
they run in turn: each server creates a TUN device and configures its
addresses. It writes its pid to <pid file>, for the script to stop it.

Every <address> gets the fixture site at <site port> (the files in <www dir>)
and the control endpoint at <control port>:

    GET  /health            200 while every server runs
    GET  /<name>/log        the server's log
    GET  /dns/log           the split-DNS responder's log (scripts/e2e/dns.py)
    POST /<name>/restart    stop the server and start it again, same config
    POST /<name>/renumber   restart it on its "alt" config (another network)
    POST /<name>/reset      make sure it runs its main config
    POST /<name>/pause/<s>  stop it, and start it again <s> seconds later
    POST /<name>/stop       stop it
    POST /<name>/start      start it on its main config (if stopped)

restart, renumber and pause answer first and act half a second later: the
test asks through the very tunnel they take down. The others answer once done.

`servers.json` maps a name to {"configs": {"main": argv, "alt": argv},
"env": {...}, "log": file}; "alt" is optional. Each server appends to its log
across restarts. SIGTERM stops every server, then exits.
"""

import functools
import ipaddress
import json
import os
import signal
import socket
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, SimpleHTTPRequestHandler, ThreadingHTTPServer

pid_path = sys.argv[1]
site_port, control_port = int(sys.argv[2]), int(sys.argv[3])
with open(sys.argv[4]) as f:
    specs = json.load(f)
www = sys.argv[5]
addresses = sys.argv[6:]
dns_log = os.path.join(os.path.dirname(sys.argv[4]), "dns.log")

IP_FREEBIND = 15
IPV6_FREEBIND = 78

procs = {}
running_config = {}
lock = threading.Lock()


def start(name, config="main"):
    proc = procs.get(name)
    if proc is not None and proc.poll() is None:
        if running_config.get(name) == config:
            return
        stop(name)
    spec = specs[name]
    log = open(spec["log"], "a")
    log.write(f"=== [control] starting {name} ({config})\n")
    log.flush()
    procs[name] = subprocess.Popen(
        spec["configs"][config],
        env={**os.environ, **spec.get("env", {})},
        stdin=subprocess.DEVNULL,
        stdout=log,
        stderr=subprocess.STDOUT,
    )
    running_config[name] = config
    log.close()


def stop(name):
    proc = procs.get(name)
    if proc is None or proc.poll() is not None:
        return
    # SIGTERM: the server closes its endpoint, so the client sees the
    # connection go at once rather than after the QUIC idle timeout.
    proc.terminate()
    try:
        proc.wait(timeout=15)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()


def later(action):
    def run():
        time.sleep(0.5)
        with lock:
            action()

    threading.Thread(target=run, daemon=True).start()


class Control(BaseHTTPRequestHandler):
    def do_GET(self):
        parts = self.path.strip("/").split("/")
        if parts == ["dns", "log"]:
            return self.reply(200, read(dns_log))
        if len(parts) == 2 and parts[0] in specs and parts[1] == "log":
            return self.reply(200, read(specs[parts[0]]["log"]))
        if self.path != "/health":
            return self.reply(404, "no such path")
        with lock:
            dead = [n for n in specs if n not in procs or procs[n].poll() is not None]
        if dead:
            return self.reply(503, "exited: " + ", ".join(dead))
        self.reply(200, "ok")

    def do_POST(self):
        parts = self.path.strip("/").split("/")
        if len(parts) not in (2, 3) or parts[0] not in specs:
            return self.reply(404, "no such server")
        name, action = parts[:2]
        if (action == "pause") != (len(parts) == 3):
            return self.reply(404, "no such action")
        if action == "renumber" and "alt" not in specs[name]["configs"]:
            return self.reply(404, f"{name} has no alt config")
        print(f"[control] {action} {name}", flush=True)
        if action == "restart":
            later(lambda: (stop(name), start(name, running_config.get(name, "main"))))
        elif action == "renumber":
            later(lambda: start(name, "alt"))
        elif action == "pause":
            try:
                seconds = float(parts[2])
            except ValueError:
                return self.reply(400, "pause takes seconds")
            config = running_config.get(name, "main")
            later(lambda: stop(name))
            threading.Timer(0.5 + seconds, lambda: later(lambda: start(name, config))).start()
        elif action in ("reset", "start"):
            with lock:
                start(name, "main")
        elif action == "stop":
            with lock:
                stop(name)
        else:
            return self.reply(404, "no such action")
        self.reply(200, "ok")

    def reply(self, status, text):
        body = (text + "\n").encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class Site(SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


def read(path):
    try:
        with open(path, errors="replace") as f:
            return f.read()
    except FileNotFoundError:
        return ""


def serve(address, port, handler):
    """An HTTP server on address:port, bound even before the address exists."""
    v6 = ipaddress.ip_address(address).version == 6

    class Server(ThreadingHTTPServer):
        address_family = socket.AF_INET6 if v6 else socket.AF_INET
        daemon_threads = True

        def server_bind(self):
            if v6:
                self.socket.setsockopt(socket.IPPROTO_IPV6, IPV6_FREEBIND, 1)
                self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            else:
                self.socket.setsockopt(socket.SOL_IP, IP_FREEBIND, 1)
            super().server_bind()

    server = Server((address, port), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


# The handler only asks for shutdown: the main thread may hold `lock` when a
# signal arrives (starting the servers), so stopping them happens below.
stopping = threading.Event()
signal.signal(signal.SIGTERM, lambda *_: stopping.set())
signal.signal(signal.SIGINT, lambda *_: stopping.set())

with open(pid_path, "w") as f:
    f.write(f"{os.getpid()}\n")
listeners = []
for address in addresses:
    listeners.append(serve(address, site_port, functools.partial(Site, directory=www)))
    listeners.append(serve(address, control_port, Control))
try:
    with lock:
        for name in specs:
            if stopping.is_set():
                break
            start(name)
    stopping.wait()
finally:
    for listener in listeners:
        listener.shutdown()
    with lock:
        for name in list(procs):
            stop(name)
