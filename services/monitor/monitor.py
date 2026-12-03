import argparse
import contextlib
import hmac
import ipaddress
import json
import logging
import os
import re
import sqlite3
import subprocess
import threading
import time
from collections import defaultdict, deque
from concurrent.futures import ThreadPoolExecutor, as_completed
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from backup_status import read_status
from overview import HIGH_PERCENT, device_overview, notice_order, primary_notices, sustained
from readings import MIB, command, gather, number


DEVICES = {"local-host": ("本机", "server", "local", "")}
LOCAL = "local-host"
EASYTIER_CLI = ""
INTERVAL = 15
HISTORY = 24 * 3600 + 120
ERRORS = (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError)
RANGES = {300, 3600, 86400}


def serialize(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":"))


def cli(kind):
    data = json.loads(command([EASYTIER_CLI, "-o", "json", kind], 5))
    if not isinstance(data, list):
        raise ValueError("Unexpected EasyTier response")
    return data


def address(raw):
    try:
        return str(ipaddress.ip_interface(str(raw)).ip)
    except ValueError:
        return ""


def network():
    if not EASYTIER_CLI:
        return {LOCAL: {}}, []
    peers = {}
    for item in cli("peer"):
        ip = address(item.get("ipv4") or item.get("cidr"))
        if ip:
            peers[ip] = item
    if LOCAL not in peers:
        raise ValueError("The expected local EasyTier node is missing")

    edges = {}
    try:
        global_nodes = cli("peer-center")
    except ERRORS:
        global_nodes = []
    for item in global_nodes:
        start = address(item.get("ipv4"))
        if start not in peers:
            continue
        for remote in item.get("direct_peers", []):
            end = address(remote.get("ipv4"))
            if end not in peers or start == end:
                continue
            key = tuple(sorted((start, end)))
            latency = number(remote.get("latency_ms"))
            previous = edges.get(key)
            if previous is None or (latency is not None and (previous["latency"] is None or latency < previous["latency"])):
                edges[key] = {"a": key[0], "b": key[1], "kind": "direct", "latency": latency}
    # The peer table still identifies direct links to this server if the
    # global view temporarily stops reporting them.
    for end, peer in peers.items():
        if end != LOCAL and peer.get("cost") == "p2p":
            key = tuple(sorted((LOCAL, end)))
            edges.setdefault(key, {"a": LOCAL, "b": end, "kind": "direct",
                                   "latency": number(peer.get("lat_ms"))})
    return peers, list(edges.values())


def changes(values, counters, previous, now):
    if previous:
        recorded, old = previous
        elapsed = now - recorded
        if 0 < elapsed < 65:
            total = counters.get("cpuTotal", 0) - old.get("cpuTotal", 0)
            idle = counters.get("cpuIdle", 0) - old.get("cpuIdle", 0)
            if "cpuTotal" in counters and "cpuTotal" in old and total > 0 and 0 <= idle <= total:
                values["cpu"] = round(100 * (total - idle) / total, 2)
            for key, current in counters.items():
                if key not in old or current < old[key]:
                    continue
                step = (current - old[key]) / elapsed
                if key.startswith(("diskRead|", "diskWrite|")):
                    values[key] = round(step / MIB, 3)
                elif key.startswith("diskBusy|"):
                    values[key] = round(min(100, step / 10), 2)
                elif key.startswith(("netRx|", "netTx|")):
                    values[key] = round(step * 8 / 1000000, 3)
    for key, speed in tuple(values.items()):
        if not key.startswith("link|") or speed <= 0:
            continue
        interface = key.split("|", 1)[1]
        inbound, outbound = values.get("netRx|" + interface), values.get("netTx|" + interface)
        if inbound is not None and outbound is not None:
            values["netBusy|" + interface] = round(min(100, 100 * max(inbound, outbound) / speed), 2)


def init_data(path):
    with contextlib.closing(sqlite3.connect(path, timeout=5)) as db, db:
        db.execute("PRAGMA journal_mode=WAL")
        db.execute("CREATE TABLE IF NOT EXISTS registry (id TEXT PRIMARY KEY, name TEXT NOT NULL, seen INTEGER)")
        db.execute("CREATE TABLE IF NOT EXISTS samples (id TEXT NOT NULL, at INTEGER NOT NULL, data TEXT NOT NULL, PRIMARY KEY (id, at)) WITHOUT ROWID")
        db.execute("CREATE INDEX IF NOT EXISTS sample_time ON samples(at)")


class Monitor:
    def __init__(self, path):
        self.path = path
        init_data(path)
        self.registry = {}
        self.latest = {}
        self.trends = defaultdict(lambda: deque(maxlen=50))
        self.previous = {}
        self.peer_ok = False
        self.last_peers = {}
        self.peer_timestamp = None
        self.links = []
        self._snapshot = {"at": 0, "networkAt": None, "networkAvailable": False,
                          "nodes": [], "links": [], "high": [], "ranked": [], "notices": []}
        with self.db() as db:
            for node, name, seen in db.execute("SELECT id,name,seen FROM registry"):
                self.registry[node] = (name, seen)
            for node, at, payload in db.execute(
                    "SELECT id,at,data FROM samples WHERE at>=? ORDER BY at",
                    (int(time.time()) - 360,)):
                values = json.loads(payload)
                self.latest[node] = (at, values)
                self.trends[node].append((at, values))
            # Restore the last readable point for nodes that already went offline.
            for node, at, payload in db.execute(
                    "SELECT s.id,s.at,s.data FROM samples AS s "
                    "JOIN (SELECT id,max(at) AS at FROM samples GROUP BY id) AS last USING(id,at)"):
                self.latest[node] = (at, json.loads(payload))

    def db(self):
        return contextlib.closing(sqlite3.connect(self.path, timeout=5))

    @property
    def snapshot(self):
        return self._snapshot

    def history(self, node, seconds):
        cutoff = int(time.time()) - seconds
        with self.db() as db:
            raw = db.execute("SELECT at,data FROM samples WHERE id=? AND at>=? ORDER BY at",
                             (node, cutoff)).fetchall()
        if len(raw) > 320:
            step = (len(raw) + 318) // 319
            raw = raw[::step] + ([raw[-1]] if raw[(len(raw) - 1) // step * step] != raw[-1] else [])
        return [[at, json.loads(payload)] for at, payload in raw]

    def save(self, samples):
        now = int(time.time())
        with self.db() as db, db:
            db.executemany("INSERT INTO registry VALUES(?,?,?) ON CONFLICT(id) DO UPDATE "
                           "SET name=excluded.name,seen=excluded.seen",
                           ((node, label, seen) for node, (label, seen) in self.registry.items()))
            db.executemany("INSERT INTO samples VALUES(?,?,?) ON CONFLICT(id,at) DO UPDATE SET data=excluded.data",
                           ((node, at, serialize(value)) for node, at, value in samples))
            db.execute("DELETE FROM samples WHERE at < ?", (now - HISTORY,))

    def one_cycle(self, pool):
        topology = pool.submit(network)
        try:
            self.last_peers, self.links = topology.result()
            self.peer_timestamp = int(time.time())
            self.peer_ok = True
            for node, row in self.last_peers.items():
                known = DEVICES.get(node)
                name = known[0] if known else str(row.get("hostname") or node)[:80]
                self.registry[node] = (name, self.peer_timestamp)
        except ERRORS as error:
            self.peer_ok = False
            logging.info("EasyTier topology %s", type(error).__name__)

        jobs = {pool.submit(gather, platform, alias): node
                for node, (_, _, platform, alias) in DEVICES.items()
                if not EASYTIER_CLI or node == LOCAL or node in self.last_peers}
        samples = []
        handled = set()
        for job in as_completed(jobs):
            node = jobs[job]
            try:
                result = job.result()
                timestamp = int(time.time())
                values, counters = result
                delay = number(self.last_peers.get(node, {}).get("lat_ms"))
                loss = number(self.last_peers.get(node, {}).get("loss_rate"))
                if delay is not None:
                    values["latency"] = delay
                if loss is not None:
                    values["loss"] = loss
                if values:
                    moment = time.monotonic()
                    changes(values, counters, self.previous.get(node), moment)
                    self.previous[node] = moment, counters
                    self.latest[node] = (timestamp, values)
                    if not EASYTIER_CLI:
                        self.registry[node] = (DEVICES[node][0], timestamp)
                    self.trends[node].append((timestamp, values))
                    samples.append((node, timestamp, values))
                    handled.add(node)
            except ERRORS as error:
                logging.info("Sample %s %s", node, type(error).__name__)
        if self.peer_ok:
            for node, peer in self.last_peers.items():
                if node in handled:
                    continue
                values = {key: value for key, column in (("latency", "lat_ms"), ("loss", "loss_rate"))
                          if (value := number(peer.get(column))) is not None}
                if values:
                    at = self.peer_timestamp
                    self.latest[node] = (at, values)
                    self.trends[node].append((at, values))
                    samples.append((node, at, values))
        self.save(samples)
        self.publish()

    def high_load(self, node, current_time):
        trail = self.trends[node]
        if not trail or current_time - trail[-1][0] > 45:
            return None
        end, latest = trail[-1]
        candidates = ("gpu|", "diskBusy|", "netBusy|")
        for key in sorted(latest, key=lambda v: latest[v], reverse=True):
            if key != "cpu" and not key.startswith(candidates):
                continue
            if latest[key] < HIGH_PERCENT:
                continue
            if sustained(trail, key, HIGH_PERCENT):
                trend = [[t, v.get(key)] for t, v in trail if t >= end - 300]
                return {"key": key, "value": latest[key], "trend": trend}
        return None

    def publish(self):
        now = int(time.time())
        inventory = dict(self.registry)
        for node, (name, _, _, _) in DEVICES.items():
            inventory.setdefault(node, (name, None))
        nodes, high = [], []
        ranked, notices = [], []
        for node, (name, seen) in inventory.items():
            at, values = self.latest.get(node, (None, {}))
            if EASYTIER_CLI:
                status = "unknown" if not self.peer_ok else ("online" if node in self.last_peers else "offline")
            else:
                status = "online" if at is not None and now - at <= 45 else "offline"
            trace = [[timestamp, point.get("cpu")] for timestamp, point in self.trends[node] if timestamp >= now - 300]
            group = DEVICES[node][1] if node in DEVICES else "other"
            row = {"id": node, "name": name, "group": group, "status": status, "lastSeen": seen,
                   "sampleAt": at, "data": values, "cpu": trace}
            warning = self.high_load(node, now) if status == "online" else None
            if warning:
                high.append({"id": node, "name": name, **warning})
            kind = DEVICES[node][2] if node in DEVICES else "other"
            priority, device_notices = device_overview(row, kind, self.trends[node], now)
            if priority is not None:
                ranked.append(priority)
            notices.extend(device_notices)
            nodes.append(row)
        high.sort(key=lambda row: row["value"], reverse=True)
        ranked.sort(key=lambda row: (not row["elevated"], -row["score"], row["name"]))
        notices.sort(key=notice_order)
        links = list(self.links) if self.peer_ok else []
        self._snapshot = {"at": now, "networkAt": self.peer_timestamp, "networkAvailable": self.peer_ok,
                          "nodes": nodes, "links": links, "high": high, "ranked": ranked, "notices": notices}

    def run(self):
        self.publish()
        with ThreadPoolExecutor(max_workers=12) as pool:
            while True:
                start = time.monotonic()
                try:
                    self.one_cycle(pool)
                except (sqlite3.Error, *ERRORS) as error:
                    logging.warning("Collection cycle: %s", type(error).__name__)
                time.sleep(max(1, INTERVAL - (time.monotonic() - start)))


def serve(monitor, bind, port, access_token):
    expected = ("Bearer " + access_token).encode()

    class PrivateServer(ThreadingHTTPServer):
        def verify_request(self, request, client_address):
            request.settimeout(10)
            return True

    class Request(BaseHTTPRequestHandler):
        def address_string(self):
            return self.client_address[0]

        def do_GET(self):
            received = self.headers.get("Authorization", "").encode()
            if not hmac.compare_digest(received, expected):
                self.send_error(401)
                return
            url = urlsplit(self.path)
            if url.path == "/v1/state":
                snapshot = monitor.snapshot
                backup = read_status()
                result = {**snapshot, "localId": LOCAL, "backup": backup,
                          "primaryNotices": primary_notices(snapshot["notices"], backup, LOCAL, DEVICES[LOCAL][0])}
            elif url.path == "/v1/history":
                query = parse_qs(url.query)
                node = query.get("id", [""])[0]
                try:
                    window = int(query.get("seconds", ["300"])[0])
                except ValueError:
                    self.send_error(400)
                    return
                if window not in RANGES or node not in {row["id"] for row in monitor.snapshot["nodes"]}:
                    self.send_error(404)
                    return
                result = {"id": node, "seconds": window, "at": int(time.time()),
                          "points": monitor.history(node, window)}
            else:
                self.send_error(404)
                return
            body = serialize(result).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    httpd = PrivateServer((bind, port), Request)
    threading.Thread(target=monitor.run, daemon=True).start()
    logging.info("Dashboard listening on %s:%s", bind, port)
    httpd.serve_forever()


def load_inventory(path):
    global DEVICES, LOCAL, EASYTIER_CLI
    with open(path, encoding="utf-8") as config:
        data = json.load(config)
    devices = {}
    for entry in data["devices"]:
        node = entry["id"]
        platform = entry["platform"]
        name = entry["name"]
        group = entry.get("group", "computer")
        alias = entry.get("ssh_alias", "")
        if not re.fullmatch(r"[a-zA-Z0-9:.%-]{1,80}", node) or node in devices:
            raise ValueError("Invalid or repeated device id")
        if platform not in {"local", "unix", "mac", "windows", "android"}:
            raise ValueError("Unknown collection platform")
        if platform != "local" and not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,79}", alias):
            raise ValueError("Remote devices need an existing SSH alias")
        devices[node] = name, group, platform, alias
    local = [node for node, device in devices.items() if device[2] == "local"]
    if len(local) != 1:
        raise ValueError("Configure exactly one local device")
    DEVICES, LOCAL = devices, local[0]
    EASYTIER_CLI = data.get("easytier_cli", "")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--db", default="monitor.sqlite3")
    parser.add_argument("--config")
    parser.add_argument("--bind", default="localhost")
    parser.add_argument("--port", default=18487, type=int)
    args = parser.parse_args()
    access_token = os.environ.get("DESKDIARY_ACCESS_TOKEN", "")
    if not access_token:
        parser.error("Set DESKDIARY_ACCESS_TOKEN before starting the monitor")
    if args.config:
        try:
            load_inventory(args.config)
        except (OSError, ValueError, TypeError, KeyError) as error:
            parser.error(str(error))
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    serve(Monitor(args.db), args.bind, args.port, access_token)
