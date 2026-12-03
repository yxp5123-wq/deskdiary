"use strict";

const byId = id => document.getElementById(id);
const view = byId("view");
const typeOrder = {server: 0, computer: 1, phone: 2, other: 3};
const icons = ["sun", "partly-cloudy", "cloud", "fog", "rain", "snow", "thunder", "moon"];
const clockFormat = new Intl.DateTimeFormat("zh-CN", {hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false});
const backupDay = new Intl.DateTimeFormat("zh-CN", {month: "numeric", day: "numeric", timeZone: "Asia/Taipei"});
const backupTime = new Intl.DateTimeFormat("zh-CN", {hour: "2-digit", minute: "2-digit", hour12: false, timeZone: "Asia/Taipei"});
let selected = null;
let range = 300;
let snapshot = null;
let history = null;
let disconnected = false;
const pixelOffsets = [[-3, -3], [3, 3], [3, -3], [-3, 3], [-3, 0], [3, 0], [0, -3], [0, 3]];
let pixelOffsetIndex = 0;

window.setInterval(() => {
  pixelOffsetIndex = (pixelOffsetIndex + 1) % pixelOffsets.length;
  const [x, y] = pixelOffsets[pixelOffsetIndex];
  document.body.style.transform = "translate(" + x + "px, " + y + "px)";
}, 3 * 60 * 1000);
let environment = {};
let officeOpen = false;
let officeStatus = {};
let officeDate = null;
let officeReport = null;
let officeReportScroll = 0;
let showOfficeSources = false;
let swipeStart = null;
const officeLevels = [];
const officeLevelPoints = 14;
const officeLevelStyle = {
  idle: {color: "#8c969c", label: "未检测到人声"},
  voice: {color: "#4cdb88", label: "正在拾取人声"},
  clipping: {color: "#ff6268", label: "录音采样触顶"}
};
let noticesOpen = false;

const environmentMetrics = [
  {key: "light", label: "光照", unit: "lx", digits: 0, low: 300, high: 800,
    reference: "300–800 lx，室内工作区照度参考"},
  {key: "sound", label: "声强", unit: "dBFS", digits: 0, low: -60, high: -30,
    reference: "手机本地相对声强，−60 至 −30 dBFS 为中档，点击开启或关闭"},
  {key: "pressure", label: "气压", unit: "hPa", digits: 1, low: 921.8, high: 943.9,
    reference: "921.8–943.9 hPa，天气定位点 755 m 的近五年地面气压中央 90%"},
  {key: "magnetic", label: "磁场", unit: "µT", digits: 1, low: 47.6, high: 67.6,
    reference: "47.6–67.6 µT，当地地磁模型 57.6 µT 上下各留 10 µT"}
];

function html(value) {
  return String(value == null ? "" : value).replace(/[&<>"']/g, c => ({"&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"})[c]);
}

function formatTime(epoch) {
  return epoch ? clockFormat.format(new Date(epoch * 1000)) : "—";
}

function uptime(value) {
  const minutes = Math.floor(value / 60);
  const days = Math.floor(minutes / 1440);
  const hours = Math.floor((minutes % 1440) / 60);
  return (days ? days + "天 " : "") + (days || hours ? hours + "时" : "") + (minutes % 60) + "分";
}

function display(value, unit) {
  if (!Number.isFinite(value)) return "—";
  if (unit === "运行") return uptime(value);
  if (unit === "屏幕") return value > 0 ? "亮屏" : "待机";
  const places = Math.abs(value) < 10 && unit !== "%" ? 2 : 1;
  return Number(value.toFixed(places)) + (unit === "%" ? "%" : " " + unit).trimEnd();
}

function showStatus(node) {
  if (disconnected) return "状态待确认";
  if (node.screen) return node.screen;
  return {online: "在线", offline: "离线", unknown: "状态待确认"}[node.status];
}

function statusClass(node) {
  return disconnected ? "unknown" : node.status;
}

function stateNodes() {
  return snapshot ? snapshot.nodes.slice().sort((a, b) => {
    if (a.id === "tv-konka") return 1;
    if (b.id === "tv-konka") return -1;
    return typeOrder[a.group] - typeOrder[b.group] || a.id.localeCompare(b.id, undefined, {numeric: true});
  }) : [];
}

function itemTitle(key) {
  const [head, name] = key.split("|");
  const names = {
    cpu: "CPU 负载", cpuTemp: "CPU 温度", gpu: "显卡负载", gpuTemp: "显卡温度",
    diskBusy: "磁盘忙碌", netBusy: "网络占用", mem: "内存占用", latency: "专网延迟",
    loss: "专网丢包", battery: "电量", batteryTemp: "电池温度"
  };
  return (names[head] || head) + (name && head !== "netBusy" ? " · " + name : "");
}

function highCards(nodes) {
  const active = disconnected ? [] : snapshot.high;
  const eligible = nodes.filter(node => node.status === "online" &&
    Number.isFinite(node.data.cpu) && node.sampleAt >= snapshot.at - 45);
  const fallback = active.length ? active.map(entry => ({...entry, unit: "%", elevated: true})) :
    eligible.sort((a, b) => b.data.cpu - a.data.cpu).slice(0, 5).map(node =>
      ({id: node.id, name: node.name, key: "cpu", value: node.data.cpu, unit: "%", trend: node.cpu}));
  const highlighted = disconnected ? [] : (snapshot.ranked || fallback).slice(0, 5);
  const summary = highlighted.length ?
    (highlighted.some(entry => entry.elevated) ? "" : "无持续高负载") :
    (disconnected ? "等待读取监控数据" : "等待首批性能读数");
  const cards = highlighted.map((entry, index) => {
    const kind = entry.key.split("|")[0];
    const label = ({gpu: "GPU 负载", gpuTemp: "GPU 温度"})[kind] || itemTitle(kind);
    return '<button class="load-card' + (entry.elevated ? ' is-high' : '') + '" data-device="' + html(entry.id) +
      '" title="' + html(itemTitle(entry.key)) + '">' +
      '<div class="load-row"><strong>' + html(entry.name) + '</strong><span class="reading">' + html(display(entry.value, entry.unit)) + '</span></div>' +
      '<div class="load-trend"><span class="load-title">' + html(label) + '</span><canvas class="spark" data-load="' + index + '"></canvas></div>' +
    '</button>';
  }).join("");
  return {summary, cards, highlighted};
}

function backupSummary(report) {
  const today = backupDay.format(new Date());
  const when = timestamp => {
    const date = new Date(timestamp * 1000);
    const day = backupDay.format(date);
    return (day === today ? "" : day + " ") + backupTime.format(date);
  };
  let label = "等待结果";
  let detail = "";
  let state = "";
  if (report && Number.isFinite(report.finishedAt) && ["completed", "failed"].includes(report.status)) {
    state = report.status;
    label = state === "completed" ? "成功" : "失败";
    detail = when(report.finishedAt);
    if (state === "failed" && report.problem) detail += " " + (report.problem === "连接异常" ? "异常" : report.problem);
    if (state === "failed" && Number.isFinite(report.lastSuccessAt)) {
      detail += " · 上次 " + when(report.lastSuccessAt);
    }
  }
  return {state, label, detail};
}

function noticeText(notice) {
  if (notice.kind === "storage") {
    const mount = notice.mount;
    const disk = /^[a-z]:$/i.test(mount) ? mount[0].toUpperCase() + "盘" :
      ({"/": "系统盘", "/data": "数据分区", "/System/Volumes/Data": "数据卷"})[mount] || mount;
    return {label: disk + "快满",
      detail: mount + " · 已用 " + display(notice.value, "%") + " · 剩余 " + display(notice.free, "GiB")};
  }
  if (notice.kind === "temperature") {
    const sensor = notice.key.split("|")[0];
    const label = {cpuTemp: "CPU 高温", gpuTemp: "GPU 高温", batteryTemp: "电池高温"}[sensor] || "高温";
    return {label, detail: itemTitle(notice.key) + " " + display(notice.value, "℃")};
  }
  return {label: "备份失败", detail: backupSummary(snapshot.backup).detail};
}

function primaryNotices() {
  if (Array.isArray(snapshot.primaryNotices)) {
    return disconnected ? snapshot.primaryNotices.filter(item => item.kind === "backup") : snapshot.primaryNotices;
  }
  const rows = new Map();
  const local = (snapshot.nodes || []).find(node => node.id === snapshot.localId);
  if (local && snapshot.backup && snapshot.backup.status === "failed") {
    rows.set(local.id, {id: local.id, name: local.name, kind: "backup", level: "warning"});
  }
  for (const item of disconnected ? [] : (snapshot.notices || [])) {
    if (!rows.has(item.id)) rows.set(item.id, item);
  }
  return Array.from(rows.values());
}

function noticesPanel() {
  const rows = primaryNotices();
  const hiddenCount = Math.max(0, rows.length - 2);
  const visible = noticesOpen ? rows : rows.slice(0, 2);
  const action = hiddenCount ? '<button class="notice-more" type="button" data-notices="1" aria-expanded="' +
    noticesOpen + '">' + (noticesOpen ? "收起" : "其余 " + hiddenCount + " 条") + '</button>' :
    (rows.length ? "" : '<small>' + (!disconnected && snapshot.networkAvailable ? "暂无异常" : "等待读数") + '</small>');
  return '<section class="notices"><div class="load-heading"><h2 class="high-h">通知</h2>' + action + '</div>' +
    visible.map(notice => {
      const {label, detail} = noticeText(notice);
      return '<button type="button" class="notice ' + html(notice.level) + '" data-device="' + html(notice.id) +
        '" title="' + html(notice.name + " " + label + " · " + detail) + '">' +
        '<span class="load-row"><strong>' + html(notice.name) + '</strong><span>' + html(label) + '</span></span></button>';
    }).join("") + '</section>';
}

function detailNotices(node) {
  const items = disconnected ? [] : (snapshot.notices || []).filter(item => item.id === node.id);
  if (!items.length) return "";
  const previous = view.querySelector(".detail-notices");
  const opened = previous && previous.open ? " open" : "";
  return '<details class="detail-notices"' + opened + '><summary>当前告警 ' + items.length + ' 条</summary><ul>' +
    items.map(item => {
      const {label, detail} = noticeText(item);
      return '<li>' + html(label + " · " + detail) + '</li>';
    }).join("") + '</ul></details>';
}

function highestReading(data, keys) {
  let highest = null;
  for (const [key, value] of Object.entries(data)) {
    if (keys.test(key) && Number.isFinite(value) && (!highest || value > highest.value)) {
      highest = {key, value};
    }
  }
  return highest;
}

function overviewReading(reading, unit) {
  if (!reading) return '<td class="num overview-reading reading-missing">—</td>';
  const sources = {cpu: "C", cpuTemp: "C", gpu: "G", gpuTemp: "G", batteryTemp: "B"};
  const source = sources[reading.key.split("|")[0]];
  const [yellow, red] = unit === "%" ? [60, 80] : source === "B" ? [38, 45] : [65, 80];
  const value = Number(reading.value.toFixed(1));
  const color = value >= red ? "red" : value >= yellow ? "yellow" : "green";
  return '<td class="num overview-reading" title="' + html(itemTitle(reading.key)) + '">' +
    '<span class="overview-inline"><small>' + source + '</small>' +
    '<strong class="reading-' + color + '">' + value + '</strong></span></td>';
}

function environmentBar() {
  return '<div class="environment" aria-label="三星 Note8 环境读数">' +
    environmentMetrics.map(metric => {
      const content = html(metric.label) + ' <strong id="env-' + metric.key + '" class="num reading-missing">—</strong>';
      const title = ' title="' + html(metric.reference) + '"';
      return metric.key === "sound"
        ? '<button type="button" id="sound-toggle" aria-pressed="false"' + title + '>' + content + '</button>'
        : '<span' + title + '>' + content + '</span>';
    }).join("") + '</div>';
}

function updateEnvironment() {
  const toggle = byId("sound-toggle");
  if (!toggle) return;
  const state = environment.soundState;
  toggle.setAttribute("aria-pressed", String((state === "on" || state === "office")));
  for (const metric of environmentMetrics) {
    const target = byId("env-" + metric.key);
    const sample = environment[metric.key];
    if (Number.isFinite(sample)) {
      const value = Number(sample.toFixed(metric.digits));
      target.textContent = value + " " + metric.unit;
      target.className = "num reading-" + (value < metric.low || value > metric.high ? "yellow" : "green");
    } else {
      target.className = "num reading-missing";
      target.textContent = metric.key === "sound" ?
        ({on: "…", error: "不可用", denied: "未授权"}[state] || "开启") : "—";
    }
  }
}

function overviewTable(nodes, hot) {
  const rows = nodes.map(node => {
    const id = html(node.id);
    const name = html(node.name);
    const isHigh = hot.has(node.id);
    const fresh = statusClass(node) === "online" && node.sampleAt >= snapshot.at - 45;
    const load = fresh ? highestReading(node.data, /^(?:cpu$|gpu\|)/) : null;
    const temperature = fresh ? highestReading(node.data, /^(?:cpuTemp$|gpuTemp\||batteryTemp$)/) : null;
    return '<tr data-device="' + id + '" class="' + (isHigh ? 'is-high' : '') + '">' +
      '<td><button type="button" data-device="' + id + '" title="' + name + '">' + name + '</button></td>' +
      '<td><span class="status ' + statusClass(node) + '">' + html(isHigh ? "高负载" : showStatus(node)) + '</span></td>' +
      overviewReading(load, "%") + overviewReading(temperature, "℃") + '</tr>';
  }).join("");
  return '<table class="overview-table"><colgroup><col><col class="status-col"><col class="reading-col"><col class="reading-col"></colgroup>' +
    '<thead><tr><th scope="col">设备</th><th scope="col">状态</th>' +
    '<th scope="col" class="overview-reading">负载 <small>%</small></th>' +
    '<th scope="col" class="overview-reading">温度 <small>℃</small></th></tr></thead>' +
    '<tbody>' + rows + '</tbody></table>';
}

function updateDeviceCount() {
  if (!snapshot) return;
  const statusKnown = !disconnected && snapshot.networkAvailable;
  byId("device-count-total").textContent = snapshot.nodes.length;
  const online = byId("device-count-online");
  online.textContent = statusKnown ? snapshot.nodes.filter(node => node.status === "online").length : "—";
  online.classList.toggle("is-known", statusKnown);
}

function showHome(nodes) {
  const panels = highCards(nodes);
  const hot = new Set(disconnected ? [] :
    snapshot.high.concat((snapshot.ranked || []).filter(row => row.elevated)).map(row => row.id));
  const split = view.clientWidth >= 735 && nodes.length > 6;
  const middle = Math.ceil(nodes.length / 2);
  const tables = split ? [nodes.slice(0, middle), nodes.slice(middle)] : [nodes];
  const scroll = Array.from(view.querySelectorAll(".load-panel, .overview-panel"), panel => panel.scrollTop);
  view.innerHTML =
    '<div class="home"><section class="load-panel">' +
      noticesPanel() +
      '<div class="load-heading"><h2 class="high-h">高负载</h2>' +
      (panels.summary ? '<small>' + panels.summary + '</small>' : '') + '</div>' + panels.cards +
    '</section><section class="overview-panel">' +
      '<div class="section-head overview-head"><h1>设备一览表</h1>' + environmentBar() +
        '<small class="update-time">更新 ' + html(formatTime(snapshot.networkAt)) + '</small></div>' +
      '<div class="overview-tables ' + (split ? 'two-column' : '') + '">' + tables.map(column => overviewTable(column, hot)).join("") +
      '</div></section></div>';
  view.querySelectorAll(".load-panel, .overview-panel").forEach((panel, index) => {
    panel.scrollTop = scroll[index] || 0;
  });
  updateEnvironment();
  requestAnimationFrame(() => {
    view.querySelectorAll("[data-load]").forEach(element => {
      const entry = panels.highlighted[Number(element.dataset.load)];
      if (entry) drawChart(element, [entry.trend], 300, snapshot.at, entry.unit, entry.elevated);
    });
  });
}

function detailGroups(node, points) {
  const keys = new Set(Object.keys(node.data));
  points.forEach(row => Object.keys(row[1]).forEach(key => keys.add(key)));
  const groups = { "算力与运行": [], "磁盘占用": [], "磁盘读写": [], "网络": [] };
  function add(group, name, units, series, fullName = name) {
    groups[group].push({name, units, series, fullName});
  }
  function matching(prefix) {
    return Array.from(keys).filter(key => key.startsWith(prefix)).sort();
  }
  if (node.id === "tv-konka") {
    add("算力与运行", "屏幕状态", "屏幕", ["tvPower"]);
    if (!keys.has("uptime")) return groups;
  }

  add("算力与运行", "CPU 负载", "%", ["cpu"]);
  add("算力与运行", "CPU 温度", "℃", ["cpuTemp"]);
  add("算力与运行", "内存占用", "%", ["mem"]);
  for (const [prefix, suffix, unit] of [["gpu|", "负载", "%"], ["gpuTemp|", "温度", "℃"]]) {
    const sensors = matching(prefix);
    if (!sensors.length) add("算力与运行", "显卡" + suffix, unit, [prefix]);
    sensors.forEach((key, index) => {
      const label = "显卡" + (sensors.length > 1 ? " " + (index + 1) + " " : "") + suffix;
      add("算力与运行", label, unit, [key], itemTitle(key));
    });
  }
  add("算力与运行", "运行时长", "运行", ["uptime"]);
  if (node.group === "phone") {
    add("算力与运行", "电量", "%", ["battery"]);
    add("算力与运行", "电池温度", "℃", ["batteryTemp"]);
  }

  matching("diskBusy|").forEach(key => add("磁盘占用", "忙碌 " + key.split("|")[1], "%", [key]));
  const diskIDs = new Set(matching("diskRead|").concat(matching("diskWrite|")).map(key => key.split("|")[1]));
  diskIDs.forEach(id => add("磁盘读写", id, "MiB/s", ["diskRead|" + id, "diskWrite|" + id]));
  if (!diskIDs.size) add("磁盘读写", "读写", "MiB/s", ["diskRead|", "diskWrite|"]);

  add("网络", "整机", "Mbps", ["netRx|整机", "netTx|整机"]);
  add("网络", "EasyTier", "Mbps", ["netRx|EasyTier", "netTx|EasyTier"]);
  matching("link|").forEach(key => add("网络", "链路 " + key.split("|")[1], "Mbps", [key]));
  matching("netBusy|").forEach(key => add("网络", "占用 " + key.split("|")[1], "%", [key]));
  add("网络", "专网延迟", "ms", ["latency"]);
  add("网络", "专网丢包", "%", ["loss"]);
  return groups;
}

function storageBar(node) {
  const total = node.data.storageTotal;
  const used = node.data.storageUsed;
  if (!Number.isFinite(total) || total <= 0 || !Number.isFinite(used) || used < 0 || used > total) {
    return '<div class="capacity-summary"><span>总容量</span><span class="metric-unavailable">暂无读数</span></div>';
  }
  const text = size => size >= 1024 ?
    Number((size / 1024).toFixed(2)) + " TiB" : Number(size.toFixed(1)) + " GiB";
  const approximate = node.data.storageApproximate ? "约 " : "";
  const percent = Math.round(used * 1000 / total) / 10;
  return '<div class="capacity"><div class="capacity-summary"><span>总容量</span><strong class="num">' +
    html(approximate + text(total)) + '</strong></div>' +
    '<div class="capacity-track" role="progressbar" aria-label="存储使用率" aria-valuenow="' + percent +
    '" aria-valuemin="0" aria-valuemax="100"><span style="width:' + percent + '%"></span></div>' +
    '<div class="capacity-summary capacity-used"><span>已用 ' + html(approximate + text(used)) +
    '</span><span class="num">' + percent + '%</span></div></div>';
}

function metricValues(node, chart) {
  if (!chart.series.some(key => Number.isFinite(node.data[key]))) {
    return '<span class="metric-unavailable">暂无读数</span>';
  }
  if (chart.series.length === 1) {
    return html(display(node.data[chart.series[0]], chart.units));
  }
  const labels = chart.series.map(key => Number.isFinite(node.data[key]) ? display(node.data[key], "") : "暂无");
  const suffix = " " + chart.units;
  return '<span class="first">' + html(labels[0]) + '</span> <span class="value-separator">/</span> ' +
    '<span class="second">' + html(labels[1]) + '</span><small>' + html(suffix) + '</small>';
}

function showDetail(node) {
  const result = history && history.id === node.id && history.seconds === range ? history : null;
  const points = result && result.points || [];
  const groups = detailGroups(node, points);
  const drawings = [];
  const stale = statusClass(node) !== "online" || snapshot.at - node.sampleAt > 45;
  const when = stale ? "最后读数 " : "读数 ";
  const metadata = (node.sampleAt ? " · " + when + formatTime(node.sampleAt) : "") +
    (node.readings && node.readings.length ? " · " + node.readings.join(" · ") : "");
  const sections = Object.entries(groups).filter(([group, charts]) =>
    charts.length || (group === "磁盘占用" && groups["磁盘读写"].length));
  const backup = backupSummary(snapshot.backup);
  const backupLine = node.id === snapshot.localId ? '<p class="detail-backup">服务器备份 ' +
    html(backup.label + (backup.detail ? " · " + backup.detail : "")) + '</p>' : "";
  view.innerHTML = '<section class="detail-page"><div class="title">' +
    '<button class="back" type="button" data-back="1">返回</button><div class="title-text"><h1>' + html(node.name) +
    '</h1><span class="status ' + statusClass(node) + '">' + html(showStatus(node) + metadata) +
    '</span></div><div class="ranges">' + [[300, "5 分钟"], [3600, "1 小时"], [86400, "24 小时"]].map(option =>
    '<button class="' + (range === option[0] ? 'active' : '') + '" data-range="' + option[0] + '">' + option[1] + '</button>').join("") +
    '</div></div>' + backupLine + detailNotices(node) +
    '<div class="metric-board' + (sections.length === 1 ? ' single' : '') + '">' + sections.map(([group, charts]) => {
      const legend = group === "磁盘读写" ? ["读", "写"] : group === "网络" ? ["下行", "上行"] : null;
      const key = legend ? '<small class="metric-legend"><span class="first">' + legend[0] + '</span> / <span class="second">' + legend[1] + '</span></small>' : "";
      const density = charts.length > 8 ? " dense" : "";
      const rows = charts.length > 8 ? Math.ceil(charts.length / 2) : charts.length;
      return '<section class="metric-panel' + density + '"><div class="metric-heading"><h2>' + group + '</h2>' + key +
        '</div>' + (group === "磁盘占用" ? storageBar(node) : "") +
        (charts.length ? '<div class="metric-lines" style="--rows:' + rows + '">' + charts.map(chart => {
          const index = drawings.push(chart) - 1;
          const present = points.some(row => chart.series.some(name => Number.isFinite(row[1][name])));
          return '<div class="metric-row" title="' + html(chart.fullName) + '"><div class="metric-reading"><h3>' +
            html(chart.name) + '</h3><span class="metric-value num">' + metricValues(node, chart) + '</span></div>' +
            (present ? '<canvas data-chart="' + index + '" aria-label="' + html(chart.fullName + "曲线") + '"></canvas>' : '') + '</div>';
        }).join("") + '</div>' : '') + '</section>';
    }).join("") + '</div></section>';
  requestAnimationFrame(() => view.querySelectorAll("[data-chart]").forEach(element => {
    const chart = drawings[Number(element.dataset.chart)];
    if (chart) {
      const series = chart.series.map(key => points.map(row => [row[0], row[1][key]]));
      drawChart(element, series, range, result && result.at || snapshot.at, chart.units, false);
    }
  }));
}

function canvasSurface(canvas) {
  const size = canvas.getBoundingClientRect();
  if (!size.width || !size.height) return null;
  const ratio = Math.min(window.devicePixelRatio || 1, 3);
  canvas.width = Math.round(size.width * ratio);
  canvas.height = Math.round(size.height * ratio);
  const context = canvas.getContext("2d");
  context.setTransform(ratio, 0, 0, ratio, 0, 0);
  return {context, width: size.width, height: size.height};
}

function drawChart(canvas, series, span, end, units, high) {
  const surface = canvasSurface(canvas);
  if (!surface) return;
  const {context, width, height} = surface;
  const left = 1;
  const top = 1;
  const bottom = Math.max(2, height - 2);
  const right = width - 2;
  const values = [];
  series.forEach(line => line.forEach(point => {
    if (Number.isFinite(point[1])) values.push(point[1]);
  }));
  let low = 0;
  let maximum = 1;
  if (units === "%") maximum = 100;
  else if (units === "屏幕") maximum = 1;
  else if (values.length && units === "℃") {
    low = Math.floor(Math.min(...values) / 5) * 5 - 5;
    maximum = Math.ceil(Math.max(...values) / 5) * 5 + 5;
  } else if (values.length) {
    maximum = Math.max(.01, Math.max(...values) * 1.12);
  }
  context.strokeStyle = "#253942";
  context.lineWidth = 1;
  [top, (top + bottom) / 2, bottom].forEach(y => {
    context.beginPath();
    context.moveTo(left, y);
    context.lineTo(right, y);
    context.stroke();
  });
  context.save();
  context.beginPath();
  context.rect(left, top, right - left, bottom - top + 1);
  context.clip();
  series.forEach((line, index) => {
    const color = [high ? "#f4b777" : "#71dfc4", "#78b1f4"][index % 2];
    context.strokeStyle = context.fillStyle = color;
    context.lineWidth = 1.25;
    let previous = null;
    context.beginPath();
    line.forEach(([at, value]) => {
      if (!Number.isFinite(value) || at < end - span || at > end) {
        previous = null;
        return;
      }
      const x = left + (right - left) * (at - (end - span)) / span;
      const y = bottom - (bottom - top) * (value - low) / (maximum - low);
      if (previous === null || at - previous > Math.max(50, span / 120)) context.moveTo(x, y);
      else context.lineTo(x, y);
      previous = at;
    });
    context.stroke();
    const last = line.filter(point => Number.isFinite(point[1]) && point[0] >= end - span && point[0] <= end).pop();
    if (last) {
      const x = left + (right - left) * (last[0] - (end - span)) / span;
      const y = bottom - (bottom - top) * (last[1] - low) / (maximum - low);
      context.beginPath();
      context.arc(x, y, 1.9, 0, 2 * Math.PI);
      context.fill();
    }
  });
  context.restore();
}

function drawOfficeMeter(canvas) {
  if (!canvas) return;
  const surface = canvasSurface(canvas);
  if (!surface) return;
  const {context, width, height} = surface;
  const blank = [-96, "idle"];
  const points = Array(officeLevelPoints - officeLevels.length).fill(blank).concat(officeLevels);
  const x = index => 1 + index * (width - 2) / (points.length - 1);
  const y = ([level, state]) => state === "clipping" ? 1 :
    height - 1 - (height - 2) * Math.max(0, Math.min(1, (level + 65) / 65));
  context.lineCap = "round";
  context.lineWidth = 1.4;
  for (let i = 1; i < points.length; i++) {
    context.strokeStyle = officeLevelStyle[points[i][1]].color;
    context.beginPath();
    context.moveTo(x(i - 1), y(points[i - 1]));
    context.lineTo(x(i), y(points[i]));
    context.stroke();
  }
  const current = officeLevelStyle[points[points.length - 1][1]];
  canvas.setAttribute("aria-label", "实时声强 · " + current.label);
  canvas.title = current.label;
}

function drawOfficeMeters() {
  drawOfficeMeter(byId("switch-office-meter"));
  drawOfficeMeter(byId("office-meter"));
}

window.setInterval(() => {
  if (document.hidden || !window.Board || !Board.officeLevel) return;
  const reading = Board.officeLevel();
  if (reading) {
    const [level, state] = JSON.parse(reading);
    if (!Number.isFinite(level) || !officeLevelStyle[state]) return;
    officeLevels.push([level, state]);
    if (officeLevels.length > officeLevelPoints) officeLevels.shift();
  } else if (officeLevels.length) {
    officeLevels.length = 0;
  } else {
    return;
  }
  drawOfficeMeters();
}, 125);

function officeEntryHeading(text) {
  return String(text || "").match(/^([^：:\r\n]{1,16})[：:]\s*(\S[\s\S]*)$/);
}

function officeSummaryRows(entries) {
  return '<ul class="report-items">' + entries.map(entry => {
    const heading = officeEntryHeading(entry.text);
    const review = entry.review ? '<span class="report-warning">待核对</span>' : "";
    return heading
      ? "<li><h2>" + html(heading[1]) + review + "</h2><p>" + html(heading[2]) + "</p></li>"
      : '<li><p class="report-full-line">' + html(entry.text) + review + "</p></li>";
  }).join("") + "</ul>";
}

function officeEvidenceGroups(report) {
  const groups = report.entries.map((entry, index) => {
    if (!Array.isArray(entry.source) || !entry.source.length) return "";
    const heading = officeEntryHeading(entry.text);
    const title = heading ? heading[1] : entry.text || entry.id || "事项出处";
    return '<details class="evidence-item" data-office-source-group="' + index + '"><summary><h2>' +
      html(title) + '</h2><small>' + entry.source.length + ' 条出处</small></summary><div></div></details>';
  }).join("");
  const asr = report.asrReview.length
    ? '<details class="evidence-item asr-evidence" data-office-source-group="audio"><summary>待核对录音 ' +
      report.asrReview.length + ' 段</summary><ul></ul></details>' : "";
  return '<div class="report-evidence">' + groups + asr + "</div>";
}

function renderOfficeReport() {
  const report = officeReport;
  const [year, month, day] = officeDate.split("-").map(Number);
  const date = (year !== new Date().getFullYear() ? year + " 年 " : "") + month + " 月 " + day + " 日";
  const structured = report && report.entries.length &&
    report.entries.every(entry => typeof entry.text === "string" && entry.text.trim());
  const meta = date + (structured ? " · " + report.entries.length + " 条摘要" : "");
  const hasSources = report && (report.asrReview.length ||
    report.entries.some(entry => Array.isArray(entry.source) && entry.source.length));
  const action = hasSources
    ? '<button class="back report-sources" data-office-sources="1" type="button">' +
      (showOfficeSources ? "返回正文" : "查看出处") + "</button>" : "";
  const note = structured && report.asrReview.length
    ? '<p class="report-note">录音转写待核对 <strong>' + report.asrReview.length +
      ' 段</strong><span>原音已保留</span></p>' : "";
  let body;
  if (!report || !report.content) {
    body = '<p class="report-note" role="status">' + (report ? "暂时无法读取日报" : "正在打开…") + "</p>";
  } else if (showOfficeSources) {
    body = officeEvidenceGroups(report);
  } else if (structured) {
    body = officeSummaryRows(report.entries) + note;
  } else {
    body = '<article class="office-report">' + html(report.content.replace(/^# [^\r\n]+\r?\n+/, "").trim()) + "</article>";
  }
  view.innerHTML = '<section class="report-frame"><div class="report-toolbar">' +
    '<button class="back report-return" data-office-list="1" type="button"><span aria-hidden="true">‹ </span>日报列表</button>' +
    '<div class="report-heading"><h1>' + (showOfficeSources ? "日报出处" : "办公室日报") + "</h1><small>" +
    html(meta) + "</small></div>" + action + "</div>" + body + "</section>";
}

function renderOffice() {
  if (officeDate) {
    renderOfficeReport();
    return;
  }
  const status = officeStatus.state || "已暂停";
  const dates = Array.isArray(officeStatus.dates) ? officeStatus.dates : [];
  const list = dates.length ? dates.map(date =>
    '<button class="back office-day" data-office-date="' + html(date) + '" type="button">' + html(date) + '</button>'
  ).join("") : '<p class="quiet">暂无已归档日报</p>';
  view.innerHTML = '<section class="detail-page office-page"><div class="section-head">' +
    '<div class="office-title"><button class="back" data-back="1" type="button">返回</button>' +
    '<h1>录音看板</h1><canvas class="office-meter" id="office-meter" role="img"></canvas>' +
    '<small class="office-live' + (officeStatus.listening ? ' is-listening' : '') + '">' +
    html(status) + '</small></div><div class="office-actions">' +
    '<button class="back" id="office-refresh" type="button">同步处理</button>' +
    '<button class="back office-toggle" id="office-toggle" type="button">' +
    (officeStatus.listening ? '暂停监听' : '开启监听') + '</button></div></div>' +
    '<p class="office-state">待转写 ' + html(officeStatus.pending || 0) + ' 段' +
      (officeStatus.review ? ' · 待审核 ' + html(officeStatus.review) + ' 段' : '') +
    '</p><p class="office-state">转写 · ' + html(officeStatus.transcription || '等待状态') +
    '　日报 · ' + html(officeStatus.summary || '等待状态') + '</p>' +
    '<div class="office-dates">' + list + '</div></section>';
  drawOfficeMeter(byId("office-meter"));
}

function render(reset) {
  byId("overview-entry").setAttribute("aria-pressed", String(!officeOpen));
  byId("office-entry").setAttribute("aria-pressed", String(officeOpen));
  const scroll = reset ? 0 : view.scrollTop;
  if (officeOpen) {
    renderOffice();
    view.scrollTop = scroll;
    return;
  }
  if (!snapshot || !snapshot.nodes.length) {
    view.innerHTML = '<section class="board-placeholder"><h1>设备一览表</h1><p class="quiet">' +
      (disconnected ? "监控服务暂未响应" : "正在接收设备状态") + '</p></section>';
    return;
  }
  const nodes = stateNodes();
  const node = nodes.find(candidate => candidate.id === selected);
  if (node) showDetail(node);
  else showHome(nodes);
  view.scrollTop = scroll;
}

function requestHistory() {
  if (selected && window.Board) Board.history(selected, range);
}

function setOfficeDate(date) {
  officeDate = date;
  officeReport = null;
  officeReportScroll = 0;
  showOfficeSources = false;
  render(true);
}

function toggleOfficeSources() {
  if (!showOfficeSources) officeReportScroll = view.scrollTop;
  showOfficeSources = !showOfficeSources;
  render(true);
  if (!showOfficeSources) view.scrollTop = officeReportScroll;
}

function switchBoard(openOffice) {
  if (officeOpen === openOffice && (openOffice ? !officeDate : !selected)) return;
  officeOpen = openOffice;
  selected = null;
  history = null;
  setOfficeDate(null);
}

window.receiveSnapshot = incoming => {
  disconnected = !incoming || Date.now() / 1000 - incoming.at > 60;
  if (incoming) snapshot = incoming;
  updateDeviceCount();
  if (!officeDate) render(false);
  requestHistory();
};
window.receiveHistory = incoming => {
  if (!incoming || incoming.id !== selected || incoming.seconds !== range) return;
  history = incoming;
  render(false);
};
window.receiveEnvironment = incoming => {
  environment = incoming || {};
  updateEnvironment();
};
window.receiveHeader = header => {
  byId("clock").textContent = header.clock;
  byId("date").textContent = header.date;
  byId("weather").textContent = header.weather;
  byId("weather-range").textContent = header.range ? header.range + (header.cached ? " · 缓存" : "") : "";
  byId("battery-value").textContent = "本机 " + (header.battery >= 0 ? header.battery + "%" : "—");
  const charge = byId("charge-icon");
  charge.classList.toggle("is-charging", header.charging === true);
  charge.title = header.charging === true ? "充电中" : "未充电";
  charge.setAttribute("aria-label", charge.title);
  const darkScreen = byId("dark-screen");
  darkScreen.textContent = "暗光熄屏 " + (header.darkScreen ? "开" : "关");
  darkScreen.setAttribute("aria-pressed", String(!!header.darkScreen));
  const icon = byId("weather-icon");
  icon.hidden = !icons[header.icon];
  if (!icon.hidden) icon.src = "../weather/" + icons[header.icon] + ".png";
};
window.receiveOfficeStatus = data => {
  officeStatus = data || {};
  if (!officeStatus.listening && officeLevels.length) {
    officeLevels.length = 0;
    drawOfficeMeter(byId("switch-office-meter"));
  }
  if (officeOpen && !officeDate) render(false);
};
window.receiveOfficeReport = data => {
  if (!officeOpen || !data || data.date !== officeDate) return;
  officeReport = {
    content: typeof data.content === "string" ? data.content : "",
    entries: Array.isArray(data.sources) ? data.sources.filter(Boolean) : [],
    asrReview: Array.isArray(data.asrReview) ? data.asrReview.filter(Boolean) : []
  };
  render(true);
};
window.navigateBack = () => {
  if (officeOpen) {
    if (officeDate) {
      if (showOfficeSources) toggleOfficeSources();
      else setOfficeDate(null);
    } else {
      switchBoard(false);
    }
  } else if (selected) {
    selected = null;
    history = null;
    render(true);
  } else if (window.Board) Board.exit();
};

document.body.addEventListener("click", event => {
  const item = event.target.closest("button, tr[data-device]");
  if (!item) return;
  const data = item.dataset;
  if (item.id === "dark-screen" && window.Board) Board.toggleDarkScreen();
  if (item.id === "backend-settings" && window.Board) Board.openSettings();
  else if (item.id === "sound-toggle" && window.Board) Board.toggleSound();
  else if (item.id === "overview-entry") switchBoard(false);
  else if (item.id === "office-entry") switchBoard(true);
  else if (item.id === "office-toggle" && window.Board) Board.toggleOffice();
  else if (item.id === "office-refresh" && window.Board) Board.refreshOffice();
  else if (data.notices) {
    noticesOpen = !noticesOpen;
    render(false);
  }
  else if (data.officeList) setOfficeDate(null);
  else if (data.officeSources) toggleOfficeSources();
  else if (data.officeDate && window.Board) {
    setOfficeDate(data.officeDate);
    Board.readOfficeReport(officeDate);
  }
  else if (data.device) {
    selected = data.device;
    range = 300;
    history = null;
    render(true);
    requestHistory();
  } else if (data.back) window.navigateBack();
  else if (data.range) {
    range = Number(data.range);
    history = null;
    render(false);
    requestHistory();
  }
});
view.addEventListener("toggle", event => {
  const group = event.target;
  if (group.tagName !== "DETAILS" || !group.open || !officeReport) return;
  const key = group.getAttribute("data-office-source-group");
  if (key === null || group.lastElementChild.childElementCount) return;
  if (key === "audio") {
    group.lastElementChild.innerHTML = officeReport.asrReview.map(row =>
      "<li>" + html(row.start) + " · 原音已保留</li>").join("");
    return;
  }
  const entry = officeReport.entries[Number(key)];
  group.lastElementChild.innerHTML = entry.source.map(source => {
    const microphones = Array.isArray(source.microphones) ? source.microphones : [];
    const times = microphones.map(mic => "麦" + mic.channel + " " + mic.start + "–" + mic.end).join(" / ");
    return '<div class="evidence-quote"><small>' + html(times) + "</small><p>" +
      html(source.text) + "</p></div>";
  }).join("");
}, true);
view.addEventListener("touchstart", event => {
  swipeStart = event.touches.length === 1 ? event.touches[0] : null;
}, {passive: true});
view.addEventListener("touchcancel", () => { swipeStart = null; });
view.addEventListener("touchend", event => {
  const start = swipeStart;
  swipeStart = null;
  const end = event.changedTouches[0];
  if (!start || !end || event.touches.length || end.identifier !== start.identifier) return;
  const dx = end.clientX - start.clientX;
  const dy = end.clientY - start.clientY;
  if (Math.abs(dx) < 64 || Math.abs(dx) < Math.abs(dy) * 1.5) return;
  if (!officeOpen && !selected && dx > 0) switchBoard(true);
  else if (officeOpen && dx < 0) switchBoard(false);
}, {passive: true});
window.addEventListener("resize", () => {
  if (!officeDate) render(false);
  drawOfficeMeter(byId("switch-office-meter"));
});
render(true);
drawOfficeMeter(byId("switch-office-meter"));
