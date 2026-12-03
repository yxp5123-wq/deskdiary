import base64
import csv
import json
import math
import os
import plistlib
import re
import shlex
import subprocess
import time
from pathlib import Path

SOURCE = Path(__file__).resolve().parent
UNIX = (SOURCE / "unix.sh").read_text()
MAC = (SOURCE / "mac.sh").read_text()
WINDOWS = base64.b64encode((SOURCE / "windows.ps1").read_bytes().decode().encode("utf-16le")).decode()
SSH = [
    "ssh", "-T", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5",
    "-o", "ConnectionAttempts=1", "-o", "StrictHostKeyChecking=yes",
    "-o", "UpdateHostKeys=no", "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=1",
]
if runtime := os.environ.get("DESKDIARY_MONITOR_RUNTIME"):
    SSH.extend(["-o", "ControlMaster=auto", "-o", "ControlPersist=45",
                "-o", "ControlPath=" + runtime + "/ssh-%C"])
MIB = 1024 ** 2
GIB = 1024 ** 3
DEVICE_DISK = re.compile(r"(?:sd[a-z]+|hd[a-z]+|vd[a-z]+|xvd[a-z]+|nvme\d+n\d+|mmcblk\d+|dasd[a-z]+)$")
OVERLAY_NAMES = set(os.environ.get("DESKDIARY_OVERLAY_INTERFACES", "").split(",")) - {""}
PHYSICAL = re.compile(r"^(?:eth|ens|enp|eno|enx|wlan|wlp|rmnet|usb|en\d)")


def command(args, timeout, text=None):
    return subprocess.run(args, input=text, capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout, check=True).stdout


def remote(alias, shell_command, timeout=12):
    return command([*SSH, alias, shell_command], timeout)


def number(value):
    match = re.match(r"^[-+]?\d+(?:\.\d+)?", str(value).strip())
    if not match:
        return None
    try:
        result = float(match[0])
    except ValueError:
        return None
    return result if math.isfinite(result) else None


def readings(*items):
    return {key: round(value, 3) for key, raw in items if (value := number(raw)) is not None}


def temperature(raw):
    value = number(raw)
    if value is None:
        return None
    if abs(value) >= 1000:
        value /= 1000
    elif abs(value) > 130:
        value /= 10
    return value if -30 <= value <= 125 else None


def sections(raw):
    return {match.group(1): match.group(2).strip() for match in
            re.finditer(r"(?ms)^@([a-z]+)[ \t]*\r?\n(.*?)(?=^@[a-z]+[ \t]*\r?$|\Z)", raw)}


def filesystem_rows(text):
    seen = set()
    for line in text.splitlines():
        fields = line.split()
        if len(fields) < 6:
            continue
        view = next((i for i, item in enumerate(fields) if re.fullmatch(r"\d+%", item)), 0)
        if view < 4 or view + 1 >= len(fields):
            continue
        source = fields[0]
        mount_start = next((i for i in range(view + 1, len(fields)) if fields[i].startswith("/")), None)
        if mount_start is None:
            continue
        mount = " ".join(fields[mount_start:])
        size, used, available = (number(item) for item in fields[1:4])
        if not source.startswith("/") or source in seen or not size or used is None or available is None:
            continue
        if mount.startswith(("/System/Volumes/Preboot", "/System/Volumes/Update", "/System/Volumes/VM")):
            continue
        seen.add(source)
        yield source, mount, size * 1024, used * 1024, available * 1024, number(fields[view])


def parse_df(text):
    result = {}
    for _, mount, _, _, available, percent in list(filesystem_rows(text))[:12]:
        result["space|" + mount] = percent
        result["free|" + mount] = round(available / GIB, 3)
    return result


def storage_values(total, used):
    if total <= 0 or not 0 <= used <= total:
        return {}
    return {"storageTotal": round(total / GIB, 3), "storageUsed": round(used / GIB, 3)}


def unix_storage(rows):
    rows = list(rows)
    return storage_values(sum(row[2] for row in rows), sum(row[3] for row in rows))


def android_storage(text):
    rows = list(filesystem_rows(text))
    if rows:
        return unix_storage(rows[:1])

    # Older Android toolbox df displays the partition in whole K/M/G units.
    def quantity(field):
        match = re.fullmatch(r"(\d+(?:\.\d+)?)([KMGT]?)", field, re.I)
        scale = {"": 0, "K": 1, "M": 2, "G": 3, "T": 4}
        return float(match[1]) * 1024 ** scale[match[2].upper()] if match else None

    for line in text.splitlines():
        fields = line.split()
        if len(fields) < 4 or fields[0] != "/data":
            continue
        total, used = quantity(fields[1]), quantity(fields[2])
        if total and used is not None:
            figures = storage_values(total, used)
            if figures:
                figures["storageApproximate"] = 1
            return figures
    return {}


def mac_storage(df_text, apfs_text):
    if not apfs_text.startswith("<?xml"):
        return {}
    try:
        containers = plistlib.loads(apfs_text.encode("utf-8")).get("Containers", [])
    except (ValueError, plistlib.InvalidFileException):
        return {}
    refs = {item.get("ContainerReference"): item for item in containers}
    eligible = set()
    total = used = 0
    for source, mount, size, occupied, _, _ in filesystem_rows(df_text):
        if mount not in {"/", "/System/Volumes/Data"} and not (
                mount.startswith("/Volumes/") and mount != "/Volumes/Recovery"):
            continue
        identifier = re.fullmatch(r"/dev/(disk\d+)(?:s\d+)*", source)
        if not identifier:
            continue
        ref = identifier[1]
        if ref in refs:
            eligible.add(ref)
        else:
            total += size
            used += occupied
    for ref in eligible:
        item = refs[ref]
        capacity, free = number(item.get("CapacityCeiling")), number(item.get("CapacityFree"))
        if capacity and free is not None and 0 <= free <= capacity:
            total += capacity
            used += capacity - free
    return storage_values(total, used)


def parse_gpu(lines):
    result = {}
    for row in csv.reader(lines):
        if len(row) != 4:
            continue
        label = row[1].strip()[:42]
        result.update(readings(("gpu|" + label, row[2]), ("gpuTemp|" + label, temperature(row[3]))))
    return result


def overlay_interfaces(text):
    found = set()
    interface = None
    for line in text.splitlines():
        match = re.match(r"^(?:\d+: )?([^\s:@]+)(?:@[^:]+)?:", line)
        if match:
            interface = match[1]
        if interface in OVERLAY_NAMES:
            found.add(interface)
    return found


def net_counters(interfaces, overlay):
    counters = {}
    groups = {"整机": [name for name in interfaces if PHYSICAL.match(name) and name not in overlay],
              "EasyTier": [name for name in interfaces if name in overlay]}
    for group, names in groups.items():
        if names:
            counters["netRx|" + group] = sum(interfaces[name][0] for name in names)
            counters["netTx|" + group] = sum(interfaces[name][1] for name in names)
    for name in groups["整机"]:
        counters["netRx|" + name], counters["netTx|" + name] = interfaces[name]
    return counters


def read_unix(raw):
    part = sections(raw)
    values = parse_df(part.get("df", ""))
    if "datafs" in part:
        values.update(android_storage(part["datafs"]))
    else:
        values.update(unix_storage(filesystem_rows(part.get("df", ""))))
    counters = {}
    stat = next((line.split()[1:9] for line in part.get("stat", "").splitlines()
                 if line.startswith("cpu ")), [])
    if len(stat) >= 4:
        ticks = [int(value) for value in stat]
        counters["cpuTotal"] = sum(ticks)
        counters["cpuIdle"] = sum(ticks[3:5])
    values.update(readings(("uptime", part.get("uptime", ""))))
    mem = dict(re.findall(r"^(\w+):\s+(\d+)", part.get("mem", ""), re.M))
    if "MemTotal" in mem:
        available = (int(mem["MemAvailable"]) if "MemAvailable" in mem else
                     sum(int(mem.get(key, 0)) for key in ("MemFree", "Buffers", "Cached")))
        values["mem"] = round(100 * (1 - available / int(mem["MemTotal"])), 2)

    for line in part.get("disk", "").splitlines():
        field = line.split()
        if len(field) >= 14 and DEVICE_DISK.fullmatch(field[2]):
            name = field[2]
            counters.update({"diskRead|" + name: int(field[5]) * 512,
                             "diskWrite|" + name: int(field[9]) * 512,
                             "diskBusy|" + name: int(field[12])})
    interfaces = {}
    for line in part.get("net", "").splitlines():
        if ":" not in line:
            continue
        interface, line = line.split(":", 1)
        data = line.split()
        if len(data) >= 9 and data[0].isdigit() and data[8].isdigit():
            interfaces[interface.strip()] = (int(data[0]), int(data[8]))
    overlay = overlay_interfaces(part.get("addresses", ""))
    counters.update(net_counters(interfaces, overlay))
    for name, speed in re.findall(r"^(\S+)\s+(\d+)$", part.get("speeds", ""), re.M):
        if int(speed) > 0 and PHYSICAL.match(name):
            values["link|" + name] = int(speed)

    sensors = {}
    for name, raw_temp in re.findall(r"^(cpu|gpu|battery)\s+(\S+)$", part.get("sensors", ""), re.M):
        result = temperature(raw_temp)
        if result is not None:
            sensors[name] = max(result, sensors.get(name, result))
    values.update(readings(("cpuTemp", sensors.get("cpu")), ("gpuTemp|GPU", sensors.get("gpu")),
                           ("batteryTemp", sensors.get("battery"))))
    values.update(parse_gpu(part.get("gpu", "").splitlines()))
    battery = dict(line.split(" ", 1) for line in part.get("battery", "").splitlines() if " " in line)
    values.update(readings(("battery", battery.get("capacity")),
                           ("batteryTemp", temperature(battery.get("temp")) or values.get("batteryTemp"))))
    return values, counters


def read_mac(raw):
    part = sections(raw)
    values = parse_df(part.get("df", ""))
    values.update(mac_storage(part.get("df", ""), part.get("apfs", "")))
    counters = {}
    cpu = re.findall(r"([\d.]+)% idle", part.get("cpu", ""))
    if cpu:
        values["cpu"] = round(100 - float(cpu[-1]), 2)
    boot = re.search(r"sec\s*=\s*(\d+)", part.get("boot", ""))
    if boot:
        values["uptime"] = max(0, int(time.time()) - int(boot[1]))
    interfaces = {}
    for line in part.get("net", "").splitlines():
        field = line.split()
        if len(field) < 10 or not field[2].startswith("<Link#"):
            continue
        numbers = field[3 if field[3].isdigit() else 4:]
        if len(numbers) >= 6 and numbers[2].isdigit() and numbers[5].isdigit():
            interfaces[field[0].rstrip("*")] = (int(numbers[2]), int(numbers[5]))
    counters.update(net_counters(interfaces, overlay_interfaces(part.get("addresses", ""))))
    for name, speed in re.findall(r"(?ms)^([\w]+):(?:(?!^\w+:).)*?media:.*?\b(\d+)base",
                                  part.get("addresses", "")):
        if PHYSICAL.match(name):
            values["link|" + name] = int(speed)

    disk_stat = part.get("disk", "")
    if disk_stat.startswith("<?xml"):
        for index, drive in enumerate(plistlib.loads(disk_stat.encode("utf-8"))):
            stats = drive.get("Statistics", {})
            name = "磁盘 " + str(index + 1)
            for label, field in (("diskRead", "Bytes (Read)"), ("diskWrite", "Bytes (Write)")):
                if isinstance(stats.get(field), int):
                    counters[label + "|" + name] = stats[field]
    gpu = re.findall(r'"Device Utilization %"\s*=\s*(\d+)', part.get("gpu", ""))
    if gpu:
        values["gpu|Apple GPU"] = int(gpu[0])
    temperatures = dict(re.findall(r"^(cpu|gpu) (\d{2,3}\.\d{2})$", part.get("temperatures", ""), re.M))
    for sensor, metric in (("cpu", "cpuTemp"), ("gpu", "gpuTemp|Apple GPU")):
        value = number(temperatures.get(sensor))
        if value is not None and 15 <= value <= 120:
            values[metric] = value
    return values, counters


def read_windows(raw):
    data = json.loads(raw.lstrip("\ufeff").strip())
    values = readings(*[(key, data.get(key)) for key in ("cpu", "uptime", "mem")])
    total = used = 0
    for disk in data.get("disks", []):
        size, free = number(disk.get("Size")), number(disk.get("FreeSpace"))
        if size and free is not None and 0 <= free <= size:
            total += size
            used += size - free
            values["space|" + disk["DeviceID"]] = round(100 * (1 - free / size), 2)
            values["free|" + disk["DeviceID"]] = round(free / GIB, 3)
    values.update(storage_values(total, used))
    for item in data.get("io", []):
        name = item["Name"]
        for label, column in (("diskRead", "DiskReadBytesPersec"), ("diskWrite", "DiskWriteBytesPersec")):
            value = number(item.get(column))
            if value is not None:
                values[label + "|" + name] = round(value / MIB, 3)
        idle = number(item.get("PercentIdleTime"))
        if idle is not None:
            values["diskBusy|" + name] = min(100, max(0, 100 - idle))
    counters = {}
    for scope, select_overlay in (("整机", False), ("EasyTier", True)):
        members = [entry for entry in data.get("interfaces", []) if entry["overlay"] == select_overlay]
        if members:
            counters["netRx|" + scope] = sum(entry["rx"] for entry in members)
            counters["netTx|" + scope] = sum(entry["tx"] for entry in members)
        for entry in members:
            link = re.fullmatch(r"([\d.]+)\s*([KMGT])bps", str(entry.get("link")), re.I)
            if not select_overlay and link:
                counters["netRx|" + entry["name"]] = entry["rx"]
                counters["netTx|" + entry["name"]] = entry["tx"]
                values["link|" + entry["name"]] = float(link[1]) * {
                    "K": .001, "M": 1, "G": 1000, "T": 1000000,
                }[link[2].upper()]
    values.update(parse_gpu(data.get("gpu", [])))
    return values, counters


def gather(platform, alias):
    if platform == "local":
        return read_unix(command(["/bin/sh"], 7, UNIX))
    if platform in {"unix", "android"}:
        return read_unix(remote(alias, "/system/bin/sh -c " + shlex.quote(UNIX)
                                if platform == "android" else "/bin/sh -c " + shlex.quote(UNIX)))
    if platform == "mac":
        return read_mac(remote(alias, "/bin/sh -c " + shlex.quote(MAC)))
    if platform == "windows":
        return read_windows(remote(alias, "powershell.exe -NoProfile -NonInteractive -EncodedCommand " + WINDOWS, 17))
    raise ValueError(platform)
