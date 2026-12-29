const DAY_LABELS = [
  [1, "M"],
  [2, "T"],
  [3, "W"],
  [4, "T"],
  [5, "F"],
  [6, "S"],
  [7, "S"],
];
const DAY_SHORT = { 1: "Mon", 2: "Tue", 3: "Wed", 4: "Thu", 5: "Fri", 6: "Sat", 7: "Sun" };
const DELAY_PRESETS = [15, 60, 180, 360, 1440];
const KS_PRESETS = [15, 30, 60, 120, 240];
const MAX_KILL_SWITCH_MINUTES = 43200;
const EXPIRY_PRESETS = [7, 30, 60, 90];
const DAY_MS = 86_400_000;
const LOCK_LABELS = [
  ["lockVpn", "Lock VPN"],
  ["lockPrivateDns", "Private DNS"],
  ["lockDateTime", "Date & Time"],
  ["blockSafeBoot", "Safe Mode"],
  ["blockAddUser", "New Users"],
  ["blockDebugging", "USB Debugging"],
  ["blockFactoryReset", "Factory Reset"],
];

const desktopMQ = window.matchMedia("(min-width: 700px)");

const state = {
  session: null,
  status: null,
  auditEvents: [],
  auditScope: "group",
  groupId: "default",
  tab: "schedules",
  serverOffsetMs: 0,
  delaySelected: 15,
  delayCustom: "",
  ksMinutes: 60,
  ksCustom: "",
  ksFocus: false,
  ksAllowEssential: true,
  dnsMode: "SYSTEM_DEFAULT",
  dnsHost: "",
  snackbarTimer: null,
  tickerTimer: null,
  pollTimer: null,
};

let runtime = {
  apiBase: ".",
  embedded: false,
  toastFn: null,
};

let loginView = null;
let loginForm = null;
let loginPassword = null;
let loginSubmit = null;
let loginStatus = null;
let mainView = null;
let dashboardRoot = null;
let modalRoot = null;
let modalCard = null;
let snackbar = null;
let activeCleanup = null;

function el(tag, attrs = {}, children = []) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v === null || v === undefined || v === false) continue;
    if (k === "class") node.className = v;
    else if (k === "text") node.textContent = v;
    else if (k.startsWith("on") && typeof v === "function") node.addEventListener(k.slice(2), v);
    else if (k === "checked" || k === "disabled" || k === "selected") node[k] = Boolean(v);
    else node.setAttribute(k, String(v));
  }
  for (const child of Array.isArray(children) ? children : [children]) {
    if (child === null || child === undefined || child === false) continue;
    node.appendChild(typeof child === "string" ? document.createTextNode(child) : child);
  }
  return node;
}

function svgIcon(paths, size = 17) {
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("width", String(size));
  svg.setAttribute("height", String(size));
  svg.setAttribute("fill", "none");
  svg.setAttribute("stroke", "currentColor");
  svg.setAttribute("stroke-width", "1.9");
  svg.setAttribute("stroke-linecap", "round");
  svg.setAttribute("stroke-linejoin", "round");
  for (const def of paths) {
    const child = document.createElementNS(ns, def.tag || "path");
    for (const [k, v] of Object.entries(def)) {
      if (k !== "tag") child.setAttribute(k, String(v));
    }
    svg.appendChild(child);
  }
  return svg;
}

const ICONS = {
  plus: () => svgIcon([{ d: "M12 5v14M5 12h14" }], 16),
  edit: () => svgIcon([{ d: "M12 20h9" }, { d: "M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z" }], 16),
  trash: () => svgIcon([{ d: "M3 6h18" }, { d: "M8 6V4h8v2" }, { d: "M19 6l-1 14H6L5 6" }], 16),
  refresh: () => svgIcon([{ d: "M21 12a9 9 0 1 1-2.64-6.36" }, { d: "M21 3v6h-6" }], 16),
  close: () => svgIcon([{ d: "M18 6L6 18M6 6l12 12" }], 16),
  logout: () =>
    svgIcon(
      [
        { d: "M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4" },
        { tag: "polyline", points: "16 17 21 12 16 7" },
        { tag: "line", x1: "21", y1: "12", x2: "9", y2: "12" },
      ],
      18
    ),
};

async function api(method, path, body = undefined) {
  const headers = { "X-NetLock-UI": "1" };
  const opts = { method, headers, credentials: "same-origin" };
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    opts.body = JSON.stringify(body);
  }
  const base = runtime.apiBase.replace(/\/+$/, "");
  const url = path.startsWith("/") ? `${base}${path}` : path;
  const resp = await fetch(url, opts);
  let data = null;
  const text = await resp.text();
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = { error: text };
    }
  }
  if (!resp.ok) {
    const err = new Error((data && data.error) || `HTTP ${resp.status}`);
    err.status = resp.status;
    throw err;
  }
  return data;
}

function toast(msg, isError = false) {
  if (runtime.toastFn) {
    runtime.toastFn(msg, isError);
    return;
  }
  if (!snackbar) return;
  snackbar.textContent = msg;
  snackbar.classList.toggle("error", isError);
  snackbar.classList.remove("hidden");
  clearTimeout(state.snackbarTimer);
  state.snackbarTimer = setTimeout(() => snackbar.classList.add("hidden"), 3200);
}

function nowMs() {
  return Date.now() + state.serverOffsetMs;
}

function formatMinutes(mins) {
  const h = Math.floor(mins / 60);
  const m = mins % 60;
  if (h > 0 && m > 0) return `${h}h ${m}m`;
  if (h > 0) return `${h}h`;
  return `${m}m`;
}

function formatMinHHMM(min) {
  const h = String(Math.floor(min / 60)).padStart(2, "0");
  const m = String(min % 60).padStart(2, "0");
  return `${h}:${m}`;
}

function parseHHMM(raw) {
  const m = /^(\d{1,2}):(\d{2})$/.exec((raw || "").trim());
  if (!m) return null;
  const h = Number(m[1]);
  const min = Number(m[2]);
  if (h < 0 || h > 23 || min < 0 || min > 59) return null;
  return h * 60 + min;
}

function formatCountdown(ms) {
  const total = Math.max(0, Math.floor(ms / 1000));
  const d = Math.floor(total / 86400);
  const rem = total % 86400;
  const h = String(Math.floor(rem / 3600)).padStart(2, "0");
  const m = String(Math.floor((rem % 3600) / 60)).padStart(2, "0");
  const s = String(rem % 60).padStart(2, "0");
  return d > 0 ? `${d}d ${h}:${m}:${s}` : `${h}:${m}:${s}`;
}

function formatEffectiveTime(ms, tz) {
  try {
    const eff = new Date(ms);
    const now = new Date(nowMs());
    const dateFmt = new Intl.DateTimeFormat("en-CA", {
      timeZone: tz || undefined,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
    });
    const timeFmt = new Intl.DateTimeFormat("en-GB", {
      timeZone: tz || undefined,
      hour: "2-digit",
      minute: "2-digit",
      hour12: false,
    });
    const hm = timeFmt.format(eff);
    if (dateFmt.format(eff) === dateFmt.format(now)) return hm;
    const day = new Intl.DateTimeFormat("en-US", {
      timeZone: tz || undefined,
      weekday: "short",
    }).format(eff);
    return `${day} ${hm}`;
  } catch {
    return new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false });
  }
}

function formatRelative(ms) {
  if (!ms) return "-";
  const diff = Math.max(0, nowMs() - ms);
  const mins = Math.floor(diff / 60_000);
  if (mins < 1) return "just now";
  if (mins < 60) return `${mins}m ago`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return `${hrs}h ago`;
  return `${Math.floor(hrs / 24)}d ago`;
}

function formatAuditTime(ms) {
  if (!ms) return "";
  const d = new Date(ms);
  const mo = String(d.getMonth() + 1).padStart(2, "0");
  const da = String(d.getDate()).padStart(2, "0");
  const h = String(d.getHours()).padStart(2, "0");
  const m = String(d.getMinutes()).padStart(2, "0");
  return `${mo}-${da} ${h}:${m}`;
}

function isScheduleActive(s, tz) {
  if (!s.enabled || !Array.isArray(s.daysOfWeek) || s.daysOfWeek.length === 0) return false;
  if (s.expiresAtMs > 0 && nowMs() >= s.expiresAtMs) return false;
  try {
    const parts = new Intl.DateTimeFormat("en-US", {
      timeZone: tz || undefined,
      weekday: "short",
      hour: "2-digit",
      minute: "2-digit",
      hour12: false,
    }).formatToParts(new Date(nowMs()));
    const wdMap = { Mon: 1, Tue: 2, Wed: 3, Thu: 4, Fri: 5, Sat: 6, Sun: 7 };
    const wd = wdMap[parts.find((p) => p.type === "weekday")?.value] || 1;
    const hr = Number(parts.find((p) => p.type === "hour")?.value || 0) % 24;
    const mn = Number(parts.find((p) => p.type === "minute")?.value || 0);
    const mod = hr * 60 + mn;
    const yesterday = ((wd + 5) % 7) + 1;
    if (s.startMin === s.endMin) return s.daysOfWeek.includes(wd);
    if (s.startMin < s.endMin) return s.daysOfWeek.includes(wd) && mod >= s.startMin && mod < s.endMin;
    return (s.daysOfWeek.includes(wd) && mod >= s.startMin) || (s.daysOfWeek.includes(yesterday) && mod < s.endMin);
  } catch {
    return false;
  }
}

function formatScheduleSummary(s) {
  const days = [...(s.daysOfWeek || [])].sort((a, b) => a - b);
  let dayText;
  if (days.join(",") === "1,2,3,4,5,6,7") dayText = "Daily";
  else if (days.join(",") === "1,2,3,4,5") dayText = "Weekdays";
  else if (days.join(",") === "6,7") dayText = "Weekends";
  else dayText = days.map((d) => DAY_SHORT[d]).filter(Boolean).join(" ");

  const parts = [dayText];
  if (s.blockAllInternet) parts.push("Internet");
  if ((s.blockAllInternet || s.suspendNonEssential) && s.allowEssentialApps) parts.push("Essential");
  if (s.suspendNonEssential) parts.push("Suspend");
  const n = (s.blockedPackages || []).length;
  if (n > 0) parts.push(n === 1 ? "1 app" : `${n} apps`);
  if (s.expiresAtMs > nowMs()) {
    const daysLeft = Math.ceil((s.expiresAtMs - nowMs()) / DAY_MS);
    parts.push(`${daysLeft}d`);
  }
  return parts.join(" · ");
}

function currentGroup() {
  const groups = state.status?.groups || {};
  if (!groups[state.groupId]) {
    state.groupId = groups.default ? "default" : Object.keys(groups)[0] || "default";
  }
  return groups[state.groupId] || null;
}

function syncDraftsFromGroup() {
  const grp = currentGroup();
  if (!grp) return;
  state.delaySelected = grp.policy.delayMinutes;
  state.delayCustom = "";
  const ks = grp.policy.remoteKillSwitch;
  if (ks && ks.expiresAtMs > nowMs()) {
    state.ksFocus = Boolean(ks.suspendNonEssential);
    state.ksAllowEssential = ks.allowEssentialApps !== false;
  } else {
    state.ksFocus = false;
    state.ksAllowEssential = true;
  }
  state.dnsMode = grp.policy.dns?.mode || "SYSTEM_DEFAULT";
  state.dnsHost = grp.policy.dns?.hostname || "";
}

function handleMutationFeedback(res) {
  if (!res) return;
  if (res.pending) {
    const grp = currentGroup();
    if (res.pending.status === "LOCKED_IN" && res.pending.effectiveAtMs) {
      toast(`${formatEffectiveTime(res.pending.effectiveAtMs, grp?.timezone)} · ${res.pending.summary}`);
      return;
    }
    toast(`Queued · ${res.pending.summary}`);
    return;
  }
  if (res.outcome === "cancelled") {
    toast("Cancelled");
    return;
  }
  if (res.outcome === "unchanged") {
    toast("Unchanged");
    return;
  }
  toast("Saved");
}

function showLogin(passwordConfigured, statusMsg = "") {
  stopLoops();
  if (runtime.embedded) {
    toast(statusMsg || "NetLock session unauthorized", true);
    return;
  }
  mainView.classList.add("hidden");
  loginView.classList.remove("hidden");
  loginPassword.value = "";
  loginPassword.disabled = !passwordConfigured;
  loginSubmit.disabled = !passwordConfigured;
  if (!passwordConfigured) {
    loginStatus.textContent = "Password not set";
    loginStatus.classList.remove("hidden");
  } else if (statusMsg) {
    loginStatus.textContent = statusMsg;
    loginStatus.classList.remove("hidden");
  } else {
    loginStatus.classList.add("hidden");
  }
}

function showMain() {
  if (loginView) loginView.classList.add("hidden");
  if (mainView) mainView.classList.remove("hidden");
  startLoops();
}

function startLoops() {
  stopLoops();
  state.tickerTimer = setInterval(updateLiveCountdowns, 1000);
  state.pollTimer = setInterval(() => {
    if (!document.hidden && modalRoot.classList.contains("hidden")) {
      refreshAll(false);
    }
  }, 15_000);
}

function stopLoops() {
  clearInterval(state.tickerTimer);
  clearInterval(state.pollTimer);
  state.tickerTimer = null;
  state.pollTimer = null;
}

function updateLiveCountdowns() {
  const nodes = dashboardRoot.querySelectorAll("[data-countdown-ms]");
  let expired = false;
  nodes.forEach((node) => {
    const target = Number(node.getAttribute("data-countdown-ms"));
    const rem = Math.max(0, target - nowMs());
    node.textContent = formatCountdown(rem);
    if (rem === 0) {
      node.removeAttribute("data-countdown-ms");
      expired = true;
    }
  });
  if (expired) {
    refreshAll(false);
  }
}

async function doLogout() {
  try {
    await api("POST", "/v2/admin/logout");
  } catch {
    // ignore
  }
  state.status = null;
  const sess = await api("GET", "/v2/admin/session").catch(() => ({ passwordConfigured: true }));
  showLogin(Boolean(sess.passwordConfigured));
}

async function refreshAll(syncDrafts = true) {
  try {
    const prevGroupId = state.groupId;
    const status = await api("GET", "/v2/admin/status");
    state.status = status;
    state.serverOffsetMs = (status.serverTimeMs || Date.now()) - Date.now();
    if (!status.groups[state.groupId]) {
      state.groupId = status.groups.default ? "default" : Object.keys(status.groups)[0] || "default";
    }
    if (syncDrafts || prevGroupId !== state.groupId) {
      syncDraftsFromGroup();
    }
    if (state.tab === "audit") {
      await fetchAudit();
    }
    render();
  } catch (err) {
    if (err.status === 401) {
      const sess = await api("GET", "/v2/admin/session").catch(() => ({ passwordConfigured: true }));
      showLogin(Boolean(sess.passwordConfigured));
      return;
    }
    toast(err.message, true);
  }
}

async function fetchAudit() {
  const q = new URLSearchParams({ limit: "80" });
  if (state.auditScope === "group" && state.groupId) {
    q.set("group", state.groupId);
  }
  const resp = await api("GET", `/v2/admin/audit?${q.toString()}`);
  state.auditEvents = (resp.events || []).slice().reverse();
}

function sortedGroupIds() {
  const groups = state.status?.groups || {};
  return Object.keys(groups).sort((a, b) => {
    if (a === "default") return -1;
    if (b === "default") return 1;
    return a.localeCompare(b);
  });
}

function devicesByGroup() {
  const byGroup = {};
  for (const dev of Object.values(state.status?.devices || {})) {
    const gid = dev.groupId || "default";
    if (!byGroup[gid]) byGroup[gid] = [];
    byGroup[gid].push(dev);
  }
  for (const list of Object.values(byGroup)) {
    list.sort((a, b) => (a.name || a.id).localeCompare(b.name || b.id));
  }
  return byGroup;
}

function buildGroupChips() {
  const wrap = el("div", { class: "row", style: "gap:6px;flex-wrap:wrap" });
  const groups = state.status?.groups || {};
  const ids = sortedGroupIds();

  for (const id of ids) {
    const grp = groups[id];
    wrap.appendChild(
      el("button", {
        class: `group-chip${id === state.groupId ? " active" : ""}`,
        text: grp.name || id,
        onclick: async () => {
          state.groupId = id;
          syncDraftsFromGroup();
          if (state.tab === "audit" && state.auditScope === "group") {
            await fetchAudit().catch(() => {});
          }
          render();
        },
      })
    );
  }

  wrap.appendChild(
    el("button", {
      class: "group-chip group-chip-add",
      title: "New group",
      "aria-label": "New group",
      onclick: openCreateGroupModal,
    }, [ICONS.plus()])
  );

  const cur = currentGroup();
  if (cur && cur.id !== "default") {
    const hasDevices = Object.values(state.status?.devices || {}).some((d) => d.groupId === cur.id);
    if (!hasDevices) {
      wrap.appendChild(
        el("button", {
          class: "icon-btn",
          title: `Delete ${cur.name}`,
          "aria-label": `Delete ${cur.name}`,
          onclick: () => confirmDeleteGroup(cur),
        }, [ICONS.trash()])
      );
    }
  }
  return wrap;
}

function buildGroupsRail() {
  const groups = state.status?.groups || {};
  const ids = sortedGroupIds();
  const byGroup = devicesByGroup();

  const header = el("div", { class: "row-between" }, [
    el("span", { class: "card-title", text: "Groups" }),
    el("button", {
      type: "button",
      class: "group-chip group-chip-add",
      title: "New group",
      "aria-label": "New group",
      onclick: openCreateGroupModal,
    }, [ICONS.plus()]),
  ]);

  const list = el("div", { class: "groups-list", role: "tablist", "aria-label": "Groups" });
  for (const id of ids) {
    const grp = groups[id];
    const devs = byGroup[id] || [];
    const count = devs.length;
    const isActive = id === state.groupId;
    const canDelete = id !== "default" && count === 0;
    const row = el("div", { class: "group-row" }, [
      el("button", {
        type: "button",
        class: `group-item${isActive ? " active" : ""}`,
        role: "tab",
        onclick: async () => {
          state.groupId = id;
          syncDraftsFromGroup();
          if (state.tab === "audit" && state.auditScope === "group") {
            await fetchAudit().catch(() => {});
          }
          render();
        },
      }, [
        el("span", { class: "group-item-name", text: grp.name || id }),
        el("span", { class: "group-item-count", text: String(count) }),
      ]),
      isActive && canDelete
        ? el("button", {
            type: "button",
            class: "icon-btn group-del-btn",
            title: `Delete ${grp.name}`,
            "aria-label": `Delete ${grp.name}`,
            onclick: () => confirmDeleteGroup(grp),
          }, [ICONS.trash()])
        : null,
    ]);

    const block = el("div", { class: "group-block" }, [row]);
    if (devs.length > 0) {
      const devList = el("div", { class: "group-devices" });
      for (const dev of devs) {
        const name = dev.name || dev.id;
        devList.appendChild(
          el("button", {
            type: "button",
            class: "group-dev-item",
            title: name,
            text: name,
            onclick: () => {
              state.groupId = id;
              syncDraftsFromGroup();
              state.tab = "devices";
              render();
            },
          })
        );
      }
      block.appendChild(devList);
    }
    list.appendChild(block);
  }

  return el("aside", { class: "card groups-rail", "aria-label": "Groups" }, [header, list]);
}

function groupAppCatalog(grpId) {
  const allDevices = Object.values(state.status?.devices || {});
  const inGroup = allDevices.filter((d) => (d.groupId || "default") === grpId);
  const source = inGroup.some((d) => Array.isArray(d.installedApps) && d.installedApps.length > 0)
    ? inGroup
    : allDevices;
  const byPkg = new Map();
  for (const dev of source) {
    for (const app of dev.installedApps || []) {
      const pkg = (app.packageName || "").trim();
      if (!pkg) continue;
      const label = (app.label || "").trim();
      const prev = byPkg.get(pkg);
      if (!prev || (!prev.label && label)) {
        byPkg.set(pkg, { packageName: pkg, label });
      }
    }
  }
  const list = [...byPkg.values()].sort((a, b) =>
    (a.label || a.packageName).toLowerCase().localeCompare((b.label || b.packageName).toLowerCase())
  );
  return { list, byPkg };
}

function resolveAppInput(raw, catalog) {
  const val = (raw || "").trim();
  if (!val) return "";
  if (catalog.byPkg.has(val)) return val;
  const m = /\(([^()\s]+)\)\s*$/.exec(val);
  if (m && catalog.byPkg.has(m[1])) return m[1];
  const lower = val.toLowerCase();
  const byLabel = catalog.list.find((a) => a.label && a.label.toLowerCase() === lower);
  if (byLabel) return byLabel.packageName;
  return val;
}

function buildAppDatalist(id, catalog, excludedPkgs) {
  const excluded = new Set(excludedPkgs || []);
  const dl = el("datalist", { id });
  for (const app of catalog.list) {
    if (excluded.has(app.packageName)) continue;
    const display = app.label ? `${app.label} (${app.packageName})` : app.packageName;
    dl.appendChild(el("option", { value: display }));
  }
  return dl;
}

function buildAppRowInfo(pkg, catalog) {
  const info = catalog.byPkg.get(pkg);
  if (info && info.label && info.label !== pkg) {
    return el("div", { class: "app-item-info" }, [
      el("span", { class: "app-label", text: info.label }),
      el("span", { class: "app-pkg", text: pkg }),
    ]);
  }
  return el("div", { class: "app-item-info" }, [
    el("span", { class: "app-pkg app-pkg-only", text: pkg }),
  ]);
}

function buildKillSwitchCard(grp) {
  const ks = grp.policy.remoteKillSwitch || {};
  const active = Boolean(ks.expiresAtMs && ks.expiresAtMs > nowMs());
  const lockedFocus = active && Boolean(ks.suspendNonEssential);
  const lockedNoEssential = active && ks.allowEssentialApps === false;

  const effectiveFocus = lockedFocus || state.ksFocus;
  const effectiveAllowEss = lockedNoEssential ? false : state.ksAllowEssential;

  const customParsed = state.ksCustom === "" ? null : Number(state.ksCustom);
  const customValid =
    state.ksCustom === "" || (Number.isInteger(customParsed) && customParsed >= 1 && customParsed <= MAX_KILL_SWITCH_MINUTES);
  const targetMins = customParsed !== null ? customParsed : state.ksMinutes;
  const targetValid = customValid && targetMins >= 1 && targetMins <= MAX_KILL_SWITCH_MINUTES;

  const headerRight = active
    ? el("div", { class: "row", style: "gap:8px" }, [
        el("span", { class: "status-active", text: ks.suspendNonEssential ? "Focus" : "Lock" }),
        el("span", {
          class: "ks-countdown mono",
          "data-countdown-ms": String(ks.expiresAtMs),
          text: formatCountdown(ks.expiresAtMs - nowMs()),
        }),
      ])
    : el("span", { class: "xs dim", text: "Off" });

  const metaParts = [];
  if (active) {
    metaParts.push(ks.allowEssentialApps === false ? "All blocked" : "Essential allowed");
    if (ks.suspendNonEssential) metaParts.push("Non-essential frozen");
  }

  const presetRow = el("div", { class: "preset-row" });
  for (const mins of KS_PRESETS) {
    const selected = state.ksCustom === "" && state.ksMinutes === mins;
    presetRow.appendChild(
      el("button", {
        type: "button",
        class: `preset-btn${selected ? " selected" : ""}`,
        text: formatMinutes(mins),
        onclick: () => {
          state.ksMinutes = mins;
          state.ksCustom = "";
          render();
        },
      })
    );
  }

  const customInput = el("input", {
    type: "text",
    inputmode: "numeric",
    maxlength: "5",
    class: "custom-input",
    placeholder: "min",
    value: state.ksCustom,
    oninput: () => {
      const digits = customInput.value.replace(/\D/g, "").slice(0, 5);
      state.ksCustom = digits;
      customInput.value = digits;
      const n = Number(digits);
      const valid = digits === "" || (Number.isInteger(n) && n >= 1 && n <= MAX_KILL_SWITCH_MINUTES);
      customBox.className = `custom-box${digits ? (valid ? " active" : " invalid") : ""}`;
      presetRow.querySelectorAll(".preset-btn").forEach((b) => b.classList.remove("selected"));
      engageBtn.disabled = !valid || (digits !== "" && n < 1);
    },
  });
  const customBox = el("div", {
    class: `custom-box${state.ksCustom ? (customValid ? " active" : " invalid") : ""}`,
  }, [customInput]);
  presetRow.appendChild(customBox);

  const controls = el("div", { class: "ks-controls" }, [
    el("button", {
      type: "button",
      class: `pill${!effectiveFocus ? " selected" : ""}`,
      disabled: lockedFocus,
      text: "Lock",
      onclick: () => {
        if (lockedFocus) return;
        state.ksFocus = false;
        render();
      },
    }),
    el("button", {
      type: "button",
      class: `pill${effectiveFocus ? " selected" : ""}`,
      text: "Focus",
      onclick: () => {
        state.ksFocus = true;
        render();
      },
    }),
    el("button", {
      type: "button",
      class: `pill${effectiveAllowEss ? " selected" : ""}`,
      disabled: lockedNoEssential,
      text: "Essential",
      title: "Allow essential apps during lock",
      onclick: () => {
        if (lockedNoEssential) return;
        state.ksAllowEssential = !state.ksAllowEssential;
        render();
      },
    }),
  ]);

  const engageBtn = el("button", {
    type: "button",
    class: `btn full${active ? " btn-danger-outline" : " btn-primary"}`,
    disabled: !targetValid,
    text: active ? "Extend / Tighten" : "Engage",
    onclick: async () => {
      try {
        const res = await api("POST", `/v2/admin/groups/${encodeURIComponent(grp.id)}/kill-switch`, {
          durationMinutes: targetMins,
          allowEssentialApps: effectiveAllowEss,
          suspendNonEssential: effectiveFocus,
        });
        handleMutationFeedback(res);
        await refreshAll(true);
      } catch (err) {
        toast(err.message, true);
      }
    },
  });

  return el("div", { class: "card" }, [
    el("div", { class: "row-between" }, [
      el("span", { class: "card-title", text: "Kill Switch" }),
      headerRight,
    ]),
    metaParts.length > 0 ? el("div", { class: "ks-meta xs muted", text: metaParts.join(" · ") }) : null,
    presetRow,
    controls,
    engageBtn,
  ]);
}

function buildEssentialCard(grp) {
  const count = (grp.policy.allowedPackages || []).length;
  return el("div", { class: "card card-compact" }, [
    el("div", { class: "row-between", style: "padding:2px 0" }, [
      el("div", { class: "row", style: "gap:6px" }, [
        el("span", { style: "font-size:13px;font-weight:500", text: "Essential" }),
        el("span", { class: "xs mono dim", text: String(count) }),
      ]),
      el("button", {
        type: "button",
        class: "btn btn-link",
        text: "Edit",
        onclick: () => openEssentialModal(grp),
      }),
    ]),
  ]);
}

function buildSuspendedCard(grp) {
  const count = (grp.policy.suspendedPackages || []).length;
  return el("div", { class: "card card-compact" }, [
    el("div", { class: "row-between", style: "padding:2px 0" }, [
      el("div", { class: "row", style: "gap:6px" }, [
        el("span", { style: "font-size:13px;font-weight:500", text: "Frozen" }),
        el("span", { class: "xs mono dim", text: String(count) }),
      ]),
      el("button", {
        type: "button",
        class: "btn btn-link",
        text: "Edit",
        onclick: () => openSuspendedModal(grp),
      }),
    ]),
  ]);
}

function buildLocksCard(grp) {
  const locksCard = el("div", { class: "card", style: "gap:4px" }, [
    el("span", { class: "card-title", style: "margin-bottom:4px", text: "Locks" }),
  ]);

  const lanInput = el("input", {
    type: "checkbox",
    checked: Boolean(grp.policy.allowLan),
    onchange: async () => {
      try {
        const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(grp.id)}/lan`, {
          allowLan: lanInput.checked,
        });
        handleMutationFeedback(res);
        await refreshAll(false);
      } catch (err) {
        lanInput.checked = Boolean(grp.policy.allowLan);
        toast(err.message, true);
      }
    },
  });
  locksCard.appendChild(
    el("div", { class: "setting-row" }, [
      el("span", { text: "Allow LAN" }),
      el("label", { class: "switch" }, [lanInput, el("span", { class: "slider" })]),
    ])
  );

  for (const [key, label] of LOCK_LABELS) {
    const h = grp.policy.hardening || {};
    const inp = el("input", {
      type: "checkbox",
      checked: Boolean(h[key]),
      onchange: async () => {
        const updated = { ...h, [key]: inp.checked };
        try {
          const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(grp.id)}/hardening`, updated);
          handleMutationFeedback(res);
          await refreshAll(false);
        } catch (err) {
          inp.checked = Boolean(h[key]);
          toast(err.message, true);
        }
      },
    });
    locksCard.appendChild(el("hr", { class: "divider" }));
    locksCard.appendChild(
      el("div", { class: "setting-row" }, [
        el("span", { text: label }),
        el("label", { class: "switch" }, [inp, el("span", { class: "slider" })]),
      ])
    );
  }
  return locksCard;
}

function buildDnsCard(grp) {
  const dnsCard = el("div", { class: "card" }, [el("span", { class: "card-title", text: "Private DNS" })]);
  const modes = [
    ["SYSTEM_DEFAULT", "Default"],
    ["OFF", "Off"],
    ["LOCKED_HOST", "Custom"],
  ];
  const seg = el("div", { class: "segmented" });
  const hostInput = el("input", {
    type: "text",
    class: "field field-mono",
    placeholder: "dns.quad9.net",
    value: state.dnsHost,
    oninput: () => {
      state.dnsHost = hostInput.value;
    },
  });
  const hostWrap = el("form", {
    class: `row${state.dnsMode === "LOCKED_HOST" ? "" : " hidden"}`,
    onsubmit: async (e) => {
      e.preventDefault();
      try {
        const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(grp.id)}/dns`, {
          mode: "LOCKED_HOST",
          hostname: state.dnsHost.trim(),
        });
        handleMutationFeedback(res);
        await refreshAll(true);
      } catch (err) {
        toast(err.message, true);
      }
    },
  }, [hostInput, el("button", { type: "submit", class: "btn btn-primary", text: "Save" })]);

  for (const [mode, label] of modes) {
    seg.appendChild(
      el("button", {
        class: `pill${state.dnsMode === mode ? " selected" : ""}`,
        text: label,
        onclick: async () => {
          state.dnsMode = mode;
          if (mode === "LOCKED_HOST") {
            render();
            hostInput.focus();
            return;
          }
          try {
            const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(grp.id)}/dns`, {
              mode,
              hostname: "",
            });
            handleMutationFeedback(res);
            await refreshAll(true);
          } catch (err) {
            toast(err.message, true);
          }
        },
      })
    );
  }
  dnsCard.appendChild(seg);
  dnsCard.appendChild(hostWrap);
  return dnsCard;
}

function buildSchedulesSection(grp, inlineAdd) {
  const wrap = el("div", { class: "stack-md" });
  const schedMap = grp.policy.schedules || {};
  const list = Object.values(schedMap).sort((a, b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase()));

  if (list.length === 0) {
    wrap.appendChild(el("div", { class: "empty-state", text: "No schedules" }));
  } else {
    for (const sched of list) {
      const active = isScheduleActive(sched, grp.timezone);
      const expired = !sched.enabled && sched.expiresAtMs > 0 && sched.expiresAtMs <= nowMs();

      const toggleInput = el("input", {
        type: "checkbox",
        checked: sched.enabled,
        onchange: async () => {
          const action = sched.enabled ? "disable" : "enable";
          try {
            const res = await api(
              "POST",
              `/v2/admin/groups/${encodeURIComponent(grp.id)}/schedules/${encodeURIComponent(sched.id)}/${action}`
            );
            handleMutationFeedback(res);
            await refreshAll(false);
          } catch (err) {
            toggleInput.checked = sched.enabled;
            toast(err.message, true);
          }
        },
      });

      const actions = [];
      if (expired) {
        actions.push(
          el("button", {
            class: "icon-btn accent",
            title: "Reactivate",
            "aria-label": "Reactivate",
            onclick: async () => {
              try {
                const res = await api(
                  "POST",
                  `/v2/admin/groups/${encodeURIComponent(grp.id)}/schedules/${encodeURIComponent(sched.id)}/enable`
                );
                handleMutationFeedback(res);
                await refreshAll(false);
              } catch (err) {
                toast(err.message, true);
              }
            },
          }, [ICONS.refresh()])
        );
      }
      actions.push(
        el("button", {
          class: "icon-btn",
          title: "Edit",
          "aria-label": "Edit",
          onclick: () => openScheduleModal(grp, sched),
        }, [ICONS.edit()]),
        el("button", {
          class: "icon-btn",
          title: "Delete",
          "aria-label": "Delete",
          onclick: async () => {
            try {
              const res = await api(
                "DELETE",
                `/v2/admin/groups/${encodeURIComponent(grp.id)}/schedules/${encodeURIComponent(sched.id)}`
              );
              handleMutationFeedback(res);
              await refreshAll(false);
            } catch (err) {
              toast(err.message, true);
            }
          },
        }, [ICONS.trash()])
      );

      wrap.appendChild(
        el("div", { class: "card card-compact" }, [
          el("div", { class: "row-between" }, [
            el("div", { class: "stack-sm", style: "gap:2px" }, [
              el("div", { class: "row" }, [
                el("span", { class: "card-title", text: sched.name }),
                active ? el("span", { class: "status-active", text: "ACTIVE" }) : null,
                !active && expired ? el("span", { class: "status-expired", text: "EXPIRED" }) : null,
              ]),
              el("div", { class: "window-text", text: `${formatMinHHMM(sched.startMin)} – ${formatMinHHMM(sched.endMin)}` }),
            ]),
            el("label", { class: "switch" }, [toggleInput, el("span", { class: "slider" })]),
          ]),
          el("div", { class: "row-between" }, [
            el("span", { class: "xs muted", text: formatScheduleSummary(sched) }),
            el("div", { class: "row", style: "gap:2px" }, actions),
          ]),
        ])
      );
    }
  }

  wrap.appendChild(
    el("div", { class: "fab-row" }, [
      inlineAdd
        ? el("button", {
            class: "btn btn-primary",
            onclick: () => openScheduleModal(grp, null),
          }, [ICONS.plus(), "Schedule"])
        : el("button", {
            class: "fab",
            title: "New schedule",
            "aria-label": "New schedule",
            onclick: () => openScheduleModal(grp, null),
          }, [ICONS.plus()]),
    ])
  );
  return wrap;
}

function buildQueueSection(grp) {
  const wrap = el("div", { class: "stack-md" });
  const currentDelay = grp.policy.delayMinutes;
  const customParsed = state.delayCustom === "" ? null : Number(state.delayCustom);
  const customValid =
    state.delayCustom === "" || (Number.isInteger(customParsed) && customParsed >= 0 && customParsed <= 1440);
  const targetDelay = customParsed !== null ? customParsed : state.delaySelected;
  const targetValid = customValid && targetDelay >= 0 && targetDelay <= 1440;
  const isIncreasing = targetDelay > currentDelay || currentDelay === 0;

  const presetRow = el("div", { class: "preset-row" });
  for (const val of DELAY_PRESETS) {
    const selected = state.delayCustom === "" && state.delaySelected === val;
    presetRow.appendChild(
      el("button", {
        class: `preset-btn${selected ? " selected" : ""}`,
        text: formatMinutes(val),
        onclick: () => {
          state.delaySelected = val;
          state.delayCustom = "";
          render();
        },
      })
    );
  }

  const customInput = el("input", {
    type: "text",
    inputmode: "numeric",
    maxlength: "4",
    class: "custom-input",
    placeholder: "m",
    value: state.delayCustom ? `${state.delayCustom}m` : "",
  });
  const customBox = el(
    "div",
    { class: `custom-box${state.delayCustom ? (customValid ? " active" : " invalid") : ""}` },
    [customInput]
  );
  customInput.addEventListener("focus", () => {
    customInput.value = state.delayCustom;
  });
  customInput.addEventListener("blur", () => {
    customInput.value = state.delayCustom ? `${state.delayCustom}m` : "";
  });
  customInput.addEventListener("input", () => {
    const digits = customInput.value.replace(/\D/g, "").slice(0, 4);
    state.delayCustom = digits;
    customInput.value = digits;
    const valid = digits === "" || (Number(digits) >= 0 && Number(digits) <= 1440);
    customBox.className = `custom-box${digits ? (valid ? " active" : " invalid") : ""}`;
    const btn = document.getElementById("delay-submit-btn");
    const target = digits === "" ? state.delaySelected : Number(digits);
    const ok = valid && target !== currentDelay;
    if (btn) {
      btn.disabled = !ok;
      btn.textContent = target > currentDelay || currentDelay === 0 ? `Set ${formatMinutes(target)}` : `Queue ${formatMinutes(target)}`;
    }
    presetRow.querySelectorAll(".preset-btn").forEach((b) => b.classList.remove("selected"));
    if (digits === "") {
      presetRow.querySelectorAll(".preset-btn").forEach((b, idx) => {
        if (DELAY_PRESETS[idx] === state.delaySelected) b.classList.add("selected");
      });
    }
  });
  presetRow.appendChild(customBox);

  const submitBtn = el("button", {
    id: "delay-submit-btn",
    class: "btn btn-primary full",
    disabled: !targetValid || targetDelay === currentDelay,
    text: isIncreasing ? `Set ${formatMinutes(targetDelay)}` : `Queue ${formatMinutes(targetDelay)}`,
    onclick: async () => {
      const val = state.delayCustom === "" ? state.delaySelected : Number(state.delayCustom);
      try {
        const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(grp.id)}/delay`, {
          delayMinutes: val,
        });
        handleMutationFeedback(res);
        await refreshAll(true);
      } catch (err) {
        toast(err.message, true);
      }
    },
  });

  wrap.appendChild(
    el("div", { class: "card" }, [
      el("div", { class: "row-between" }, [
        el("span", { class: "card-title", text: "Delay" }),
        el("span", { class: "card-title mono", style: "color:var(--accent)", text: formatMinutes(currentDelay) }),
      ]),
      presetRow,
      submitBtn,
    ])
  );

  wrap.appendChild(el("div", { class: "section-label", text: "Queue" }));

  const q = grp.pendingQueue || [];
  if (q.length === 0) {
    wrap.appendChild(el("div", { class: "small dim", style: "padding:0 2px", text: "None" }));
    return wrap;
  }

  for (const item of q) {
    let timeEl;
    if (item.status === "LOCKED_IN" && item.effectiveAtMs) {
      timeEl = el("span", {
        class: "small mono",
        style: "color:var(--accent)",
        text: formatEffectiveTime(item.effectiveAtMs, grp.timezone),
      });
    } else if (item.status === "ACTIVE" && item.effectiveAtMs) {
      timeEl = el("span", {
        class: "small mono",
        style: "color:var(--accent)",
        "data-countdown-ms": String(item.effectiveAtMs),
        text: formatCountdown(item.effectiveAtMs - nowMs()),
      });
    } else {
      timeEl = el("span", { class: "small mono muted", text: "Queued" });
    }

    wrap.appendChild(
      el("div", { class: "card card-compact" }, [
        el("div", { class: "row-between" }, [
          el("div", { class: "stack-sm grow", style: "gap:2px" }, [
            el("span", { style: "font-weight:500", text: item.summary }),
            timeEl,
          ]),
          el("button", {
            class: "icon-btn",
            title: "Cancel",
            "aria-label": "Cancel",
            onclick: async () => {
              try {
                const res = await api(
                  "DELETE",
                  `/v2/admin/groups/${encodeURIComponent(grp.id)}/pending/${encodeURIComponent(item.id)}`
                );
                handleMutationFeedback(res);
                await refreshAll(false);
              } catch (err) {
                toast(err.message, true);
              }
            },
          }, [ICONS.close()]),
        ]),
      ])
    );
  }
  return wrap;
}

function buildDevicesSection() {
  const wrap = el("div", { class: "stack-md" });
  const devices = Object.values(state.status?.devices || {}).sort((a, b) =>
    (a.name || a.id).localeCompare(b.name || b.id)
  );
  const groupIds = Object.keys(state.status?.groups || {}).sort();

  if (devices.length === 0) {
    wrap.appendChild(el("div", { class: "empty-state", text: "No devices" }));
    return wrap;
  }

  for (const dev of devices) {
    const sel = el("select", { class: "field" });
    for (const gid of groupIds) {
      sel.appendChild(
        el("option", {
          value: gid,
          text: state.status.groups[gid].name || gid,
          selected: gid === dev.groupId,
        })
      );
    }
    const moveBtn = el("button", {
      class: "btn btn-primary",
      disabled: true,
      text: "Move",
      onclick: async () => {
        try {
          const res = await api(
            "PUT",
            `/v2/admin/devices/${encodeURIComponent(dev.id)}/group`,
            { groupId: sel.value }
          );
          handleMutationFeedback(res);
          await refreshAll(false);
        } catch (err) {
          toast(err.message, true);
        }
      },
    });
    sel.addEventListener("change", () => {
      moveBtn.disabled = sel.value === dev.groupId;
    });

    wrap.appendChild(
      el("div", { class: "card card-compact" }, [
        el("div", { class: "row-between" }, [
          el("div", { class: "stack-sm grow", style: "gap:2px" }, [
            el("span", { class: "card-title", text: dev.name || dev.id }),
            el("span", {
              class: "xs mono muted",
              text: `v${dev.appVersion || "?"} · rev ${dev.lastPulledRevision ?? 0} · ${formatRelative(dev.lastSeenMs)}`,
            }),
          ]),
          el("div", { class: "row", style: "gap:6px" }, [sel, moveBtn]),
        ]),
      ])
    );
  }
  return wrap;
}

function buildAuditSection(grp) {
  const wrap = el("div", { class: "stack-sm" });
  const scopeRow = el("div", { class: "row" }, [
    el("button", {
      class: `pill${state.auditScope === "group" ? " selected" : ""}`,
      text: grp.name || grp.id,
      onclick: async () => {
        state.auditScope = "group";
        await fetchAudit().catch(() => {});
        render();
      },
    }),
    el("button", {
      class: `pill${state.auditScope === "all" ? " selected" : ""}`,
      text: "All",
      onclick: async () => {
        state.auditScope = "all";
        await fetchAudit().catch(() => {});
        render();
      },
    }),
  ]);
  wrap.appendChild(scopeRow);

  if (state.auditEvents.length === 0) {
    wrap.appendChild(el("div", { class: "empty-state", text: "No events" }));
    return wrap;
  }

  for (const ev of state.auditEvents) {
    const outClass = `audit-outcome-${ev.outcome || "applied"}`;
    const groupSuffix = state.auditScope === "all" && ev.groupId ? ` · ${ev.groupId}` : "";
    wrap.appendChild(
      el("div", { class: "audit-row" }, [
        el("div", { class: "audit-head" }, [
          el("span", { text: `${formatAuditTime(ev.timestampMs)} · ${ev.actor}${groupSuffix}` }),
          el("span", { class: outClass, text: ev.outcome }),
        ]),
        el("div", { class: "small", text: ev.detail || ev.action }),
      ])
    );
  }
  return wrap;
}

function renderDesktop(grp) {
  const qLen = grp.pendingQueue?.length || 0;
  const isSession = !runtime.embedded && state.session?.tier === "session";

  const header = runtime.embedded
    ? el("div", { class: "row-between", style: "margin-bottom:8px" }, [
        el("div", { class: "desk-header-groups" }, [buildGroupChips()]),
        el("span", { class: "xs mono dim", text: `rev ${grp.revision ?? 0}` }),
      ])
    : el("header", { class: "desk-header" }, [
        el("div", { class: "row wrap", style: "gap:14px" }, [
          el("h1", { class: "desk-brand", text: "NetLock" }),
          el("div", { class: "desk-header-groups" }, [buildGroupChips()]),
        ]),
        el("div", { class: "row", style: "gap:10px" }, [
          el("span", { class: "xs mono dim", text: `rev ${grp.revision ?? 0}` }),
          isSession
            ? el("button", {
                class: "icon-btn",
                title: "Sign out",
                "aria-label": "Sign out",
                onclick: doLogout,
              }, [ICONS.logout()])
            : null,
        ]),
      ]);

  if (state.tab === "settings") {
    state.tab = "schedules";
  }

  const leftRail = el("aside", { class: "stack-md" }, [
    buildKillSwitchCard(grp),
    buildEssentialCard(grp),
    buildSuspendedCard(grp),
    buildLocksCard(grp),
    buildDnsCard(grp),
  ]);

  const tabStrip = el("nav", { class: "tabs-4", role: "tablist", "aria-label": "Workspace" },
    [
      ["schedules", "Schedules"],
      ["queue", "Queue"],
      ["devices", "Devices"],
      ["audit", "Audit"],
    ].map(([id, label]) =>
      el("button", {
        class: `tab${state.tab === id ? " active" : ""}`,
        role: "tab",
        onclick: async () => {
          state.tab = id;
          if (id === "audit") await fetchAudit().catch(() => {});
          render();
        },
      }, [
        label,
        id === "queue" && qLen > 0 ? el("span", { class: "badge", text: String(qLen) }) : null,
      ])
    )
  );

  let tabContent;
  if (state.tab === "schedules") tabContent = buildSchedulesSection(grp, true);
  else if (state.tab === "queue") tabContent = buildQueueSection(grp);
  else if (state.tab === "devices") tabContent = buildDevicesSection();
  else tabContent = buildAuditSection(grp);

  const rightWorkspace = el("main", { class: "stack-md" }, [tabStrip, tabContent]);

  dashboardRoot.replaceChildren(
    header,
    el("div", { class: "desk-grid" }, [buildGroupsRail(), leftRail, rightWorkspace])
  );
}

function renderMobile(grp) {
  const qLen = grp.pendingQueue?.length || 0;
  const isSession = !runtime.embedded && state.session?.tier === "session";

  const topbar = runtime.embedded
    ? null
    : el("header", { class: "topbar" }, [
        el("div", { class: "topbar-spacer" }),
        el("h1", { class: "brand", text: "NetLock" }),
        el("div", { class: "topbar-right" }, [
          isSession
            ? el("button", {
                class: "icon-btn",
                title: "Sign out",
                "aria-label": "Sign out",
                onclick: doLogout,
              }, [ICONS.logout()])
            : null,
        ]),
      ]);

  const groupBar = el("div", { class: "group-bar", role: "tablist", "aria-label": "Groups" }, [
    buildGroupChips(),
  ]);

  const tabs = el("nav", { class: "tabs", role: "tablist", "aria-label": "Sections" },
    [
      ["schedules", "Schedules"],
      ["queue", "Queue"],
      ["settings", "Settings"],
      ["devices", "Devices"],
      ["audit", "Audit"],
    ].map(([id, label]) =>
      el("button", {
        class: `tab${state.tab === id ? " active" : ""}`,
        role: "tab",
        onclick: async () => {
          state.tab = id;
          if (id === "audit") await fetchAudit().catch(() => {});
          render();
        },
      }, [
        label,
        id === "queue" && qLen > 0 ? el("span", { class: "badge", text: String(qLen) }) : null,
      ])
    )
  );

  let body;
  if (state.tab === "schedules") body = buildSchedulesSection(grp, false);
  else if (state.tab === "queue") body = buildQueueSection(grp);
  else if (state.tab === "settings") {
    body = el("div", { class: "stack-md" }, [
      buildKillSwitchCard(grp),
      buildEssentialCard(grp),
      buildSuspendedCard(grp),
      buildLocksCard(grp),
      buildDnsCard(grp),
    ]);
  } else if (state.tab === "devices") body = buildDevicesSection();
  else body = buildAuditSection(grp);

  dashboardRoot.replaceChildren(
    ...[topbar, groupBar, tabs, el("main", { class: "content" }, [body])].filter(Boolean)
  );
}

function render() {
  const grp = currentGroup();
  if (!grp) return;
  if (desktopMQ.matches) renderDesktop(grp);
  else renderMobile(grp);
}

function closeModal() {
  modalRoot.classList.add("hidden");
  modalCard.replaceChildren();
}

function openModal(children) {
  modalCard.replaceChildren(...(Array.isArray(children) ? children : [children]));
  modalRoot.classList.remove("hidden");
}

function openEssentialModal(grp) {
  const renderModal = () => {
    const liveGrp = state.status?.groups?.[grp.id] || grp;
    const pkgs = liveGrp.policy.allowedPackages || [];
    const catalog = groupAppCatalog(liveGrp.id);
    const list = el("div", { class: "modal-list" });
    if (pkgs.length === 0) {
      list.appendChild(el("div", { class: "xs dim", style: "padding:4px 0", text: "None" }));
    } else {
      for (const pkg of pkgs) {
        list.appendChild(
          el("div", { class: "app-item" }, [
            buildAppRowInfo(pkg, catalog),
            el("button", {
              class: "icon-btn",
              style: "width:24px;height:24px;flex-shrink:0",
              title: `Remove ${pkg}`,
              onclick: async () => {
                try {
                  const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/apps`, {
                    mode: "remove",
                    packages: [pkg],
                  });
                  handleMutationFeedback(res);
                  await refreshAll(false);
                  renderModal();
                } catch (err) {
                  toast(err.message, true);
                }
              },
            }, [ICONS.close()]),
          ])
        );
      }
    }

    const dlId = "netlock-essential-apps-dl";
    const pkgInput = el("input", {
      type: "text",
      class: "field field-mono grow",
      list: dlId,
      placeholder: "App name or package",
    });

    const addForm = el("form", {
      class: "row",
      onsubmit: async (e) => {
        e.preventDefault();
        const pkg = resolveAppInput(pkgInput.value, catalog);
        if (!pkg) return;
        try {
          const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/apps`, {
            mode: "add",
            packages: [pkg],
          });
          handleMutationFeedback(res);
          await refreshAll(false);
          renderModal();
        } catch (err) {
          toast(err.message, true);
        }
      },
    }, [pkgInput, buildAppDatalist(dlId, catalog, pkgs), el("button", { type: "submit", class: "btn btn-primary", text: "Add" })]);

    openModal([
      el("div", { class: "row-between" }, [
        el("span", { class: "card-title", text: `Essential · ${pkgs.length}` }),
        el("button", { class: "icon-btn", onclick: closeModal, "aria-label": "Close" }, [ICONS.close()]),
      ]),
      list,
      addForm,
      el("div", { class: "row-end" }, [
        el("button", { class: "btn btn-primary", text: "Done", onclick: closeModal }),
      ]),
    ]);
  };

  renderModal();
}

function openSuspendedModal(grp) {
  const renderModal = () => {
    const liveGrp = state.status?.groups?.[grp.id] || grp;
    const pkgs = liveGrp.policy.suspendedPackages || [];
    const catalog = groupAppCatalog(liveGrp.id);
    const list = el("div", { class: "modal-list" });
    if (pkgs.length === 0) {
      list.appendChild(el("div", { class: "xs dim", style: "padding:4px 0", text: "None" }));
    } else {
      for (const pkg of pkgs) {
        list.appendChild(
          el("div", { class: "app-item" }, [
            buildAppRowInfo(pkg, catalog),
            el("button", {
              class: "icon-btn",
              style: "width:24px;height:24px;flex-shrink:0",
              title: `Unfreeze ${pkg}`,
              onclick: async () => {
                try {
                  const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/suspended-apps`, {
                    mode: "remove",
                    packages: [pkg],
                  });
                  handleMutationFeedback(res);
                  await refreshAll(false);
                  renderModal();
                } catch (err) {
                  toast(err.message, true);
                }
              },
            }, [ICONS.close()]),
          ])
        );
      }
    }

    const dlId = "netlock-frozen-apps-dl";
    const pkgInput = el("input", {
      type: "text",
      class: "field field-mono grow",
      list: dlId,
      placeholder: "App name or package",
    });

    const addForm = el("form", {
      class: "row",
      onsubmit: async (e) => {
        e.preventDefault();
        const pkg = resolveAppInput(pkgInput.value, catalog);
        if (!pkg) return;
        try {
          const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/suspended-apps`, {
            mode: "add",
            packages: [pkg],
          });
          handleMutationFeedback(res);
          await refreshAll(false);
          renderModal();
        } catch (err) {
          toast(err.message, true);
        }
      },
    }, [pkgInput, buildAppDatalist(dlId, catalog, pkgs), el("button", { type: "submit", class: "btn btn-primary", text: "Freeze" })]);

    openModal([
      el("div", { class: "row-between" }, [
        el("span", { class: "card-title", text: `Frozen Apps · ${pkgs.length}` }),
        el("button", { class: "icon-btn", onclick: closeModal, "aria-label": "Close" }, [ICONS.close()]),
      ]),
      el("div", { class: "xs dim", text: "Freezing applies immediately; unfreezing queues behind delay." }),
      list,
      addForm,
      el("div", { class: "row-end" }, [
        el("button", { class: "btn btn-primary", text: "Done", onclick: closeModal }),
      ]),
    ]);
  };

  renderModal();
}

function openCreateGroupModal() {
  const idInput = el("input", { type: "text", class: "field field-mono", placeholder: "phones" });
  const nameInput = el("input", { type: "text", class: "field", placeholder: "Phones" });
  const cloneSel = el("select", { class: "field full" });
  const groupIds = Object.keys(state.status?.groups || {}).sort();
  cloneSel.appendChild(el("option", { value: "", text: "Default policy" }));
  for (const gid of groupIds) {
    cloneSel.appendChild(el("option", { value: gid, text: `Clone ${state.status.groups[gid].name || gid}` }));
  }
  const tzInput = el("input", {
    type: "text",
    class: "field field-mono",
    placeholder: currentGroup()?.timezone || "America/Vancouver",
  });

  openModal([
    el("span", { class: "card-title", text: "New group" }),
    el("div", { class: "stack-sm" }, [
      el("label", { class: "xs muted", text: "Id" }),
      idInput,
      el("label", { class: "xs muted", text: "Name" }),
      nameInput,
      el("label", { class: "xs muted", text: "Base" }),
      cloneSel,
      el("label", { class: "xs muted", text: "Timezone" }),
      tzInput,
    ]),
    el("div", { class: "row-end" }, [
      el("button", { class: "btn btn-text", text: "Cancel", onclick: closeModal }),
      el("button", {
        class: "btn btn-primary",
        text: "Create",
        onclick: async () => {
          const id = idInput.value.trim().toLowerCase();
          if (!id) return;
          try {
            const created = await api("POST", "/v2/admin/groups", {
              id,
              name: nameInput.value.trim() || id,
              cloneFrom: cloneSel.value,
              timezone: tzInput.value.trim(),
            });
            state.groupId = created.id;
            closeModal();
            toast("Saved");
            await refreshAll(true);
          } catch (err) {
            toast(err.message, true);
          }
        },
      }),
    ]),
  ]);
  idInput.focus();
}

function confirmDeleteGroup(grp) {
  openModal([
    el("span", { class: "card-title", text: `Delete ${grp.name}?` }),
    el("div", { class: "row-end" }, [
      el("button", { class: "btn btn-text", text: "Cancel", onclick: closeModal }),
      el("button", {
        class: "btn btn-danger-outline",
        text: "Delete",
        onclick: async () => {
          try {
            await api("DELETE", `/v2/admin/groups/${encodeURIComponent(grp.id)}`);
            state.groupId = "default";
            closeModal();
            toast("Deleted");
            await refreshAll(true);
          } catch (err) {
            toast(err.message, true);
          }
        },
      }),
    ]),
  ]);
}

function openScheduleModal(grp, existing) {
  const isNew = !existing;
  const draft = existing
    ? {
        ...existing,
        daysOfWeek: [...(existing.daysOfWeek || [])],
        blockedPackages: [...(existing.blockedPackages || [])],
      }
    : {
        id: `s-${Math.random().toString(16).slice(2, 10)}`,
        name: "",
        enabled: true,
        daysOfWeek: [1, 2, 3, 4, 5, 6, 7],
        startMin: 22 * 60 + 30,
        endMin: 7 * 60,
        blockAllInternet: true,
        allowEssentialApps: true,
        suspendNonEssential: false,
        blockedPackages: [],
        expiresAtMs: 0,
      };

  let expiryDays =
    existing && existing.expiresAtMs > nowMs()
      ? Math.min(90, Math.max(1, Math.ceil((existing.expiresAtMs - nowMs()) / DAY_MS)))
      : 30;
  let customExpiry = "";
  let expiryTouched = isNew;

  const nameInput = el("input", {
    type: "text",
    class: "field",
    placeholder: "Name",
    value: draft.name,
  });

  const dayRow = el("div", { class: "day-row" });
  const renderDays = () => {
    dayRow.replaceChildren();
    for (const [iso, label] of DAY_LABELS) {
      const sel = draft.daysOfWeek.includes(iso);
      dayRow.appendChild(
        el("button", {
          type: "button",
          class: `day-circle${sel ? " selected" : ""}`,
          text: label,
          onclick: () => {
            if (sel) draft.daysOfWeek = draft.daysOfWeek.filter((d) => d !== iso);
            else draft.daysOfWeek = [...draft.daysOfWeek, iso].sort((a, b) => a - b);
            renderDays();
            updateSaveState();
          },
        })
      );
    }
  };
  renderDays();

  const startInput = el("input", {
    type: "text",
    class: "field time-input",
    value: formatMinHHMM(draft.startMin),
    placeholder: "22:30",
  });
  const endInput = el("input", {
    type: "text",
    class: "field time-input",
    value: formatMinHHMM(draft.endMin),
    placeholder: "07:00",
  });

  const netSwitch = el("input", {
    type: "checkbox",
    checked: draft.blockAllInternet,
    onchange: () => {
      draft.blockAllInternet = netSwitch.checked;
      essBtn.disabled = !draft.blockAllInternet && !draft.suspendNonEssential;
      updateSaveState();
    },
  });

  const essBtn = el("button", {
    type: "button",
    class: `pill${draft.allowEssentialApps ? " selected" : ""}`,
    text: "Essential",
    disabled: !draft.blockAllInternet && !draft.suspendNonEssential,
    onclick: () => {
      draft.allowEssentialApps = !draft.allowEssentialApps;
      essBtn.classList.toggle("selected", draft.allowEssentialApps);
    },
  });

  const suspBtn = el("button", {
    type: "button",
    class: `pill${draft.suspendNonEssential ? " selected" : ""}`,
    text: "Suspend",
    onclick: () => {
      draft.suspendNonEssential = !draft.suspendNonEssential;
      suspBtn.classList.toggle("selected", draft.suspendNonEssential);
      essBtn.disabled = !draft.blockAllInternet && !draft.suspendNonEssential;
      updateSaveState();
    },
  });

  const expRow = el("div", { class: "preset-row-4" });
  const expCustomInput = el("input", {
    type: "text",
    inputmode: "numeric",
    maxlength: "2",
    class: "custom-input",
    placeholder: "d",
    value: "",
  });
  const expCustomBox = el("div", { class: "custom-box" }, [expCustomInput]);
  const renderExpPresets = () => {
    expRow.replaceChildren();
    for (const d of EXPIRY_PRESETS) {
      const sel = customExpiry === "" && expiryDays === d;
      expRow.appendChild(
        el("button", {
          type: "button",
          class: `preset-btn${sel ? " selected" : ""}`,
          text: `${d}d`,
          onclick: () => {
            expiryDays = d;
            customExpiry = "";
            expiryTouched = true;
            expCustomInput.value = "";
            expCustomBox.className = "custom-box";
            renderExpPresets();
            updateSaveState();
          },
        })
      );
    }
    expRow.appendChild(expCustomBox);
  };
  expCustomInput.addEventListener("focus", () => {
    expCustomInput.value = customExpiry;
  });
  expCustomInput.addEventListener("blur", () => {
    expCustomInput.value = customExpiry ? `${customExpiry}d` : "";
  });
  expCustomInput.addEventListener("input", () => {
    const digits = expCustomInput.value.replace(/\D/g, "").slice(0, 2);
    customExpiry = digits;
    expCustomInput.value = digits;
    expiryTouched = true;
    const valid = digits === "" || (Number(digits) >= 1 && Number(digits) <= 90);
    expCustomBox.className = `custom-box${digits ? (valid ? " active" : " invalid") : ""}`;
    expRow.querySelectorAll(".preset-btn").forEach((b) => b.classList.remove("selected"));
    updateSaveState();
  });
  renderExpPresets();

  const saveBtn = el("button", {
    type: "button",
    class: "btn btn-primary",
    text: "Save",
    onclick: async () => {
      const sm = parseHHMM(startInput.value);
      const em = parseHHMM(endInput.value);
      if (sm === null || em === null) return;
      const expVal = customExpiry === "" ? expiryDays : Number(customExpiry);
      const payload = {
        id: draft.id,
        name: nameInput.value.trim(),
        enabled: draft.enabled,
        daysOfWeek: draft.daysOfWeek,
        startMin: sm,
        endMin: em,
        blockAllInternet: draft.blockAllInternet,
        allowEssentialApps: draft.allowEssentialApps,
        suspendNonEssential: draft.suspendNonEssential,
        blockedPackages: draft.blockedPackages,
        expiresAtMs: expiryTouched || isNew ? nowMs() + expVal * DAY_MS : existing.expiresAtMs,
      };
      try {
        const res = await api(
          "PUT",
          `/v2/admin/groups/${encodeURIComponent(grp.id)}/schedules/${encodeURIComponent(payload.id)}`,
          payload
        );
        closeModal();
        handleMutationFeedback(res);
        await refreshAll(false);
      } catch (err) {
        toast(err.message, true);
      }
    },
  });

  const updateSaveState = () => {
    const sm = parseHHMM(startInput.value);
    const em = parseHHMM(endInput.value);
    const expVal = customExpiry === "" ? expiryDays : Number(customExpiry);
    const expValid = !expiryTouched || (Number.isInteger(expVal) && expVal >= 1 && expVal <= 90);
    const hasAction = draft.blockAllInternet || draft.suspendNonEssential || draft.blockedPackages.length > 0;
    saveBtn.disabled = !nameInput.value.trim() || draft.daysOfWeek.length === 0 || sm === null || em === null || !hasAction || !expValid;
  };
  nameInput.addEventListener("input", updateSaveState);
  startInput.addEventListener("input", updateSaveState);
  endInput.addEventListener("input", updateSaveState);
  updateSaveState();

  openModal([
    nameInput,
    dayRow,
    el("div", { class: "time-grid" }, [startInput, el("span", { class: "muted center", text: "–" }), endInput]),
    el("hr", { class: "divider" }),
    el("div", { class: "setting-row" }, [
      el("span", { text: "Internet" }),
      el("label", { class: "switch" }, [netSwitch, el("span", { class: "slider" })]),
    ]),
    el("div", { class: "row" }, [essBtn, suspBtn]),
    el("hr", { class: "divider" }),
    el("span", { class: "xs muted", text: "Expires" }),
    expRow,
    el("div", { class: "row-end" }, [
      el("button", { type: "button", class: "btn btn-text", text: "Cancel", onclick: closeModal }),
      saveBtn,
    ]),
  ]);
  nameInput.focus();
}

function bindSharedListeners() {
  const onMQChange = () => {
    if (desktopMQ.matches && state.tab === "settings") {
      state.tab = "schedules";
    }
    render();
  };
  const onModalBackdrop = (e) => {
    if (e.target === modalRoot) closeModal();
  };
  desktopMQ.addEventListener("change", onMQChange);
  modalRoot.addEventListener("click", onModalBackdrop);
  return () => {
    desktopMQ.removeEventListener("change", onMQChange);
    modalRoot.removeEventListener("click", onModalBackdrop);
  };
}

export function unmount() {
  stopLoops();
  clearTimeout(state.snackbarTimer);
  if (activeCleanup) {
    activeCleanup();
    activeCleanup = null;
  }
  if (runtime.embedded && dashboardRoot) {
    dashboardRoot.replaceChildren();
  }
}

export async function mount(container, opts = {}) {
  unmount();
  runtime = {
    apiBase: opts.apiBase || "/api/apps/netlock",
    embedded: opts.embedded !== false,
    toastFn: typeof opts.toast === "function" ? opts.toast : null,
  };

  const shell = el("div", { class: "shell" });
  dashboardRoot = el("div");
  modalCard = el("div", { class: "modal-card" });
  modalRoot = el("div", { class: "modal-backdrop hidden", role: "dialog", "aria-modal": "true" }, [modalCard]);
  snackbar = runtime.toastFn ? null : el("div", { class: "snackbar hidden", role: "status", "aria-live": "polite" });
  loginView = null;
  mainView = null;

  shell.appendChild(dashboardRoot);
  container.replaceChildren(...[shell, modalRoot, snackbar].filter(Boolean));
  activeCleanup = bindSharedListeners();

  state.session = { authenticated: true, tier: "loopback" };
  showMain();
  await refreshAll(true);
  return unmount;
}

async function bootStandalone() {
  runtime = { apiBase: ".", embedded: false, toastFn: null };
  loginView = document.getElementById("login-view");
  loginForm = document.getElementById("login-form");
  loginPassword = document.getElementById("login-password");
  loginSubmit = document.getElementById("login-submit");
  loginStatus = document.getElementById("login-status");
  mainView = document.getElementById("main-view");
  dashboardRoot = document.getElementById("dashboard-root");
  modalRoot = document.getElementById("modal-root");
  modalCard = document.getElementById("modal-card");
  snackbar = document.getElementById("snackbar");

  activeCleanup = bindSharedListeners();

  loginForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    loginStatus.classList.add("hidden");
    loginSubmit.disabled = true;
    try {
      const sess = await api("POST", "/v2/admin/login", { password: loginPassword.value });
      state.session = sess;
      showMain();
      await refreshAll(true);
    } catch (err) {
      loginStatus.textContent = err.message;
      loginStatus.classList.remove("hidden");
    } finally {
      loginSubmit.disabled = false;
    }
  });

  try {
    const sess = await api("GET", "/v2/admin/session");
    state.session = sess;
    if (sess.authenticated) {
      showMain();
      await refreshAll(true);
    } else {
      showLogin(Boolean(sess.passwordConfigured));
    }
  } catch (err) {
    showLogin(false, err.message);
  }
}

if (document.getElementById("dashboard-root")) {
  bootStandalone();
}
