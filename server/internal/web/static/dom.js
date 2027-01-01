import { DAY_MS, DAY_SHORT, nowMs, runtime, state } from "./state.js";

export function el(tag, attrs = {}, children = []) {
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

export function svgIcon(paths, size = 17) {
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

export const ICONS = {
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

export function toast(msg, isError = false) {
  if (runtime.toastFn) {
    runtime.toastFn(msg, isError);
    return;
  }
  if (!runtime.snackbar) return;
  runtime.snackbar.textContent = msg;
  runtime.snackbar.classList.toggle("error", isError);
  runtime.snackbar.classList.remove("hidden");
  clearTimeout(state.snackbarTimer);
  state.snackbarTimer = setTimeout(() => runtime.snackbar.classList.add("hidden"), 3200);
}

export function formatMinutes(mins) {
  const h = Math.floor(mins / 60);
  const m = mins % 60;
  if (h > 0 && m > 0) return `${h}h ${m}m`;
  if (h > 0) return `${h}h`;
  return `${m}m`;
}

export function formatMinHHMM(min) {
  const h = String(Math.floor(min / 60)).padStart(2, "0");
  const m = String(min % 60).padStart(2, "0");
  return `${h}:${m}`;
}

export function formatWindow(startMin, endMin) {
  return startMin === endMin ? "24h" : `${formatMinHHMM(startMin)} – ${formatMinHHMM(endMin)}`;
}

export function buildCustomNumericBox({
  value = "",
  placeholder = "min",
  suffix = "m",
  maxDigits = 5,
  isValid = () => true,
  onChange = () => {},
}) {
  const initialDigits = String(value ?? "").replace(/\D/g, "").slice(0, maxDigits);
  const input = el("input", {
    type: "text",
    inputmode: "numeric",
    maxlength: String(maxDigits),
    class: "custom-input",
    placeholder,
    value: initialDigits,
    style: initialDigits ? `width:${Math.max(1, initialDigits.length)}ch` : "width:100%",
  });
  const suffixSpan = el("span", {
    class: `custom-suffix${initialDigits ? "" : " hidden"}`,
    text: suffix,
  });
  const box = el("div", {
    class: `custom-box${initialDigits ? (isValid(Number(initialDigits), initialDigits) ? " active" : " invalid") : ""}`,
    onclick: () => input.focus(),
  }, [input, suffixSpan]);

  const syncVisuals = (raw) => {
    const digits = String(raw ?? "").replace(/\D/g, "").slice(0, maxDigits);
    const hasVal = digits !== "";
    input.value = digits;
    input.style.width = hasVal ? `${Math.max(1, digits.length)}ch` : "100%";
    suffixSpan.classList.toggle("hidden", !hasVal);
    const valid = !hasVal || isValid(Number(digits), digits);
    box.className = `custom-box${hasVal ? (valid ? " active" : " invalid") : ""}`;
    return { digits, valid };
  };

  input.addEventListener("input", () => {
    const { digits, valid } = syncVisuals(input.value);
    onChange(digits, valid);
  });

  return {
    box,
    input,
    setValue(nextVal) {
      return syncVisuals(nextVal);
    },
  };
}

export function parseHHMM(raw) {
  const m = /^(\d{1,2}):(\d{2})$/.exec((raw || "").trim());
  if (!m) return null;
  const h = Number(m[1]);
  const min = Number(m[2]);
  if (h < 0 || h > 23 || min < 0 || min > 59) return null;
  return h * 60 + min;
}

export function formatCountdown(ms) {
  const total = Math.max(0, Math.floor(ms / 1000));
  const d = Math.floor(total / 86400);
  const rem = total % 86400;
  const h = String(Math.floor(rem / 3600)).padStart(2, "0");
  const m = String(Math.floor((rem % 3600) / 60)).padStart(2, "0");
  const s = String(rem % 60).padStart(2, "0");
  return d > 0 ? `${d}d ${h}:${m}:${s}` : `${h}:${m}:${s}`;
}

export function formatEffectiveTime(ms, tz) {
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

export function formatRelative(ms) {
  if (!ms) return "-";
  const diff = Math.max(0, nowMs() - ms);
  const mins = Math.floor(diff / 60_000);
  if (mins < 1) return "just now";
  if (mins < 60) return `${mins}m ago`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return `${hrs}h ago`;
  return `${Math.floor(hrs / 24)}d ago`;
}

export function formatAuditTime(ms) {
  if (!ms) return "";
  const d = new Date(ms);
  const mo = String(d.getMonth() + 1).padStart(2, "0");
  const da = String(d.getDate()).padStart(2, "0");
  const h = String(d.getHours()).padStart(2, "0");
  const m = String(d.getMinutes()).padStart(2, "0");
  return `${mo}-${da} ${h}:${m}`;
}

export function isScheduleActive(s, tz) {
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

export function formatScheduleSummary(s) {
  const days = [...(s.daysOfWeek || [])].sort((a, b) => a - b);
  let dayText;
  if (days.join(",") === "1,2,3,4,5,6,7") dayText = "Daily";
  else if (days.join(",") === "1,2,3,4,5") dayText = "Weekdays";
  else if (days.join(",") === "6,7") dayText = "Weekends";
  else dayText = days.map((d) => DAY_SHORT[d]).filter(Boolean).join(" ");

  const parts = [dayText];
  if (s.blockAllInternet && s.suspendNonEssential && !s.allowEssentialApps) {
    parts.push("Blackout");
  } else if (s.blockAllInternet && s.suspendNonEssential) {
    parts.push("Focus", "Essential");
  } else if (s.blockAllInternet && s.allowEssentialApps) {
    parts.push("Lock", "Essential");
  } else if (s.blockAllInternet) {
    parts.push("Lock");
  } else if (s.suspendNonEssential) {
    parts.push("Freeze");
  }
  if (s.suspendNonEssential) {
    if (s.suspendScope === "ALL") parts.push("All");
    else if (s.suspendScope === "NON_ESSENTIAL") parts.push("Non-essential");
  }
  const n = (s.blockedPackages || []).length;
  if (n > 0) parts.push(n === 1 ? "1 app" : `${n} apps`);
  if (s.expiresAtMs > nowMs()) {
    const daysLeft = Math.ceil((s.expiresAtMs - nowMs()) / DAY_MS);
    parts.push(`${daysLeft}d`);
  }
  return parts.join(" · ");
}

export function groupAppCatalog(grpId) {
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

export function resolveAppInput(raw, catalog) {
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

export function buildAppDatalist(id, catalog, excludedPkgs) {
  const excluded = new Set(excludedPkgs || []);
  const dl = el("datalist", { id });
  for (const app of catalog.list) {
    if (excluded.has(app.packageName)) continue;
    const display = app.label ? `${app.label} (${app.packageName})` : app.packageName;
    dl.appendChild(el("option", { value: display }));
  }
  return dl;
}

export function buildAppRowInfo(pkg, catalog) {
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
