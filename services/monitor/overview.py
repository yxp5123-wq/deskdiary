"""Rank monitored devices and describe active dashboard notices."""

HIGH_PERCENT = 80
HIGH_SECONDS = 30
HOT_CPU_GPU = 80
HOT_BATTERY = 45
DISK_WARNING = 90
DISK_CRITICAL = 95
FRESH_SECONDS = 45
GPU_PRIORITY_MARGIN = 3


def sustained(trail, key, limit):
    end = start = trail[-1][0]
    for at, values in reversed(trail):
        value = values.get(key)
        if start - at > 35 or not isinstance(value, (int, float)) or value < limit:
            return False
        start = at
        if end - start >= HIGH_SECONDS:
            return True
    return False


def indicator(key):
    kind = key.partition("|")[0]
    if kind in {"cpu", "gpu", "diskBusy", "netBusy"}:
        return "%", HIGH_PERCENT
    if kind in {"cpuTemp", "gpuTemp"}:
        return "℃", HOT_CPU_GPU
    if kind == "batteryTemp":
        return "℃", HOT_BATTERY
    return None


def storage_notices(device, kind):
    values = device["data"]
    if kind == "android":
        total, used = values.get("storageTotal"), values.get("storageUsed")
        if not isinstance(total, (int, float)) or not isinstance(used, (int, float)) or not 0 <= used <= total or not total:
            return []
        partitions = [("/data", 100 * used / total, max(0, total - used))]
    else:
        partitions = []
        for key, percent in values.items():
            if not key.startswith("space|") or not isinstance(percent, (int, float)):
                continue
            mount = key[6:]
            if kind == "mac" and not (
                mount == "/System/Volumes/Data"
                or (mount == "/" and "space|/System/Volumes/Data" not in values)
                or (mount.startswith("/Volumes/") and mount != "/Volumes/Recovery")
            ):
                continue
            free = values.get("free|" + mount)
            if isinstance(free, (int, float)) and free >= 0:
                partitions.append((mount, percent, free))
    return [{"kind": "storage", "id": device["id"], "name": device["name"], "mount": mount,
             "value": round(percent, 1), "free": round(free, 3),
             "level": "critical" if percent >= DISK_CRITICAL else "warning"}
            for mount, percent, free in partitions if DISK_WARNING <= percent <= 100]


def device_overview(device, kind, trail, now):
    if (device["status"] != "online" or not trail or
            now - trail[-1][0] > FRESH_SECONDS):
        return None, []
    notices = storage_notices(device, kind)
    candidates = []
    for key, value in device["data"].items():
        details = indicator(key)
        if not details or not isinstance(value, (float, int)):
            continue
        unit, threshold = details
        elevated = value >= threshold and sustained(trail, key, threshold)
        if key.startswith("netBusy|") and not elevated:
            continue
        candidates.append({"key": key, "unit": unit, "value": value,
                           "elevated": elevated, "score": value / threshold})

    for item in candidates:
        if item["unit"] == "℃" and item["elevated"]:
            notices.append({"kind": "temperature", "id": device["id"], "name": device["name"],
                            "key": item["key"], "value": item["value"], "level": "critical"})

    highest = max(candidates, key=lambda item: (item["elevated"], item["score"]), default=None)
    if highest is not None:
        highest.update(id=device["id"], name=device["name"],
                       trend=[[at, values.get(highest["key"])] for at, values in trail if at >= now - 300])
    return highest, notices


def urgency(notice):
    if notice["kind"] == "storage" and (notice["value"] >= 100 or notice["free"] == 0):
        return 0
    if notice["level"] == "critical":
        return 1
    return 2 if notice["kind"] == "backup" else 3


def notice_order(notice):
    return urgency(notice), notice["kind"] != "temperature", -notice.get("value", 0), notice["name"]


def primary_temperature(temperatures):
    highest = max(temperatures, key=lambda item: item["value"] / indicator(item["key"])[1])
    if highest["key"] == "cpuTemp":
        gpu = max((item for item in temperatures if item["key"].startswith("gpuTemp|")),
                  key=lambda item: item["value"], default=None)
        if gpu is not None and highest["value"] - gpu["value"] <= GPU_PRIORITY_MARGIN:
            return gpu
    return highest


def most_urgent(notices):
    top_urgency = min(map(urgency, notices))
    candidates = [item for item in notices if urgency(item) == top_urgency]
    temperatures = [item for item in candidates if item["kind"] == "temperature"]
    if temperatures:
        return primary_temperature(temperatures)
    if candidates[0]["kind"] == "storage":
        system_disks = {"C:", "/", "/System/Volumes/Data"}
        return max(candidates, key=lambda item: (item["mount"] in system_disks, item["value"], -item["free"]))
    return candidates[0]


def primary_notices(notices, backup, backup_id, backup_name):
    by_device = {}
    for notice in notices:
        by_device.setdefault(notice["id"], []).append(notice)
    if backup and backup.get("status") == "failed":
        by_device.setdefault(backup_id, []).append({
            "kind": "backup", "id": backup_id, "name": backup_name, "level": "warning",
        })
    return sorted((most_urgent(items) for items in by_device.values()), key=notice_order)
