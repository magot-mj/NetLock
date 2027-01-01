export const DAY_LABELS = [
  [1, "M"],
  [2, "T"],
  [3, "W"],
  [4, "T"],
  [5, "F"],
  [6, "S"],
  [7, "S"],
];
export const DAY_SHORT = { 1: "Mon", 2: "Tue", 3: "Wed", 4: "Thu", 5: "Fri", 6: "Sat", 7: "Sun" };
export const DELAY_PRESETS = [15, 60, 180, 360, 1440];
export const KS_PRESETS = [15, 30, 60, 120, 240];
export const MAX_KILL_SWITCH_MINUTES = 43200;
export const EXPIRY_PRESETS = [7, 30, 60, 90];
export const DAY_MS = 86_400_000;
export const LOCK_LABELS = [
  ["lockVpn", "Lock VPN"],
  ["lockPrivateDns", "Private DNS"],
  ["lockDateTime", "Date & Time"],
  ["blockSafeBoot", "Safe Mode"],
  ["blockAddUser", "New Users"],
  ["blockDebugging", "USB Debugging"],
  ["blockFactoryReset", "Factory Reset"],
];

export const desktopMQ = window.matchMedia("(min-width: 700px)");
export const wideMQ = window.matchMedia("(min-width: 960px)");

export const state = {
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
  ksExtendCustom: "",
  ksMode: "lock",
  ksScope: "CUSTOM",
  ksAllowEssential: true,
  dnsMode: "SYSTEM_DEFAULT",
  dnsHost: "",
  snackbarTimer: null,
  tickerTimer: null,
  pollTimer: null,
  eventSource: null,
};

export const runtime = {
  apiBase: ".",
  embedded: false,
  toastFn: null,
  loginView: null,
  loginForm: null,
  loginPassword: null,
  loginSubmit: null,
  loginStatus: null,
  mainView: null,
  dashboardRoot: null,
  modalRoot: null,
  modalCard: null,
  snackbar: null,
  activeCleanup: null,
  renderFn: null,
};

export function requestRender() {
  if (runtime.renderFn) runtime.renderFn();
}

export function nowMs() {
  return Date.now() + state.serverOffsetMs;
}

export function currentGroup() {
  const groups = state.status?.groups || {};
  if (!groups[state.groupId]) {
    state.groupId = groups.default ? "default" : Object.keys(groups)[0] || "default";
  }
  return groups[state.groupId] || null;
}

export function sortedGroupIds() {
  const groups = state.status?.groups || {};
  return Object.keys(groups).sort((a, b) => {
    if (a === "default") return -1;
    if (b === "default") return 1;
    return a.localeCompare(b);
  });
}

export function devicesByGroup() {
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

export function syncDraftsFromGroup() {
  const grp = currentGroup();
  if (!grp) return;
  state.delaySelected = grp.policy.delayMinutes;
  state.delayCustom = "";
  const ks = grp.policy.remoteKillSwitch;
  if (ks && ks.expiresAtMs > nowMs()) {
    if (ks.blockAllInternet === false) {
      state.ksMode = "freeze";
      state.ksAllowEssential = true;
    } else {
      state.ksMode = ks.suspendNonEssential ? "focus" : "lock";
      state.ksAllowEssential = ks.allowEssentialApps !== false;
    }
    state.ksScope = ks.suspendNonEssential ? (ks.suspendScope || "CUSTOM") : "CUSTOM";
  } else {
    state.ksMode = "lock";
    state.ksScope = "CUSTOM";
    state.ksAllowEssential = true;
  }
  state.dnsMode = grp.policy.dns?.mode || "SYSTEM_DEFAULT";
  state.dnsHost = grp.policy.dns?.hostname || "";
}
