import { currentGroup, nowMs, requestRender, runtime, state, syncDraftsFromGroup } from "./state.js";
import { formatCountdown, formatEffectiveTime, toast } from "./dom.js";

export async function api(method, path, body = undefined) {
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

export function handleMutationFeedback(res) {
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

export function showLogin(passwordConfigured, statusMsg = "") {
  stopLoops();
  if (runtime.embedded) {
    toast(statusMsg || "Unauthorized", true);
    return;
  }
  runtime.mainView.classList.add("hidden");
  runtime.loginView.classList.remove("hidden");
  runtime.loginPassword.value = "";
  runtime.loginPassword.disabled = !passwordConfigured;
  runtime.loginSubmit.disabled = !passwordConfigured;
  if (!passwordConfigured) {
    runtime.loginStatus.textContent = "Password not set";
    runtime.loginStatus.classList.remove("hidden");
  } else if (statusMsg) {
    runtime.loginStatus.textContent = statusMsg;
    runtime.loginStatus.classList.remove("hidden");
  } else {
    runtime.loginStatus.classList.add("hidden");
  }
}

export function showMain() {
  if (runtime.loginView) runtime.loginView.classList.add("hidden");
  if (runtime.mainView) runtime.mainView.classList.remove("hidden");
  startLoops();
}

export function startLoops() {
  stopLoops();
  state.tickerTimer = setInterval(updateLiveCountdowns, 1000);
  if (typeof EventSource !== "undefined") {
    const base = runtime.apiBase.replace(/\/+$/, "");
    const es = new EventSource(`${base}/v2/admin/events`, { withCredentials: true });
    es.addEventListener("sync", (event) => {
      try {
        const data = JSON.parse(event.data || "{}");
        if (
          typeof data.revision === "number" &&
          data.revision !== state.status?.revision &&
          !document.hidden &&
          runtime.modalRoot.classList.contains("hidden")
        ) {
          refreshAll(false);
        }
      } catch {
        // ignore malformed event frames
      }
    });
    state.eventSource = es;
  }
  state.pollTimer = setInterval(() => {
    if (!document.hidden && runtime.modalRoot.classList.contains("hidden")) {
      refreshAll(false);
    }
  }, 60_000);
}

export function stopLoops() {
  clearInterval(state.tickerTimer);
  clearInterval(state.pollTimer);
  state.tickerTimer = null;
  state.pollTimer = null;
  if (state.eventSource) {
    state.eventSource.close();
    state.eventSource = null;
  }
}

export function updateLiveCountdowns() {
  const nodes = runtime.dashboardRoot.querySelectorAll("[data-countdown-ms]");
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

export async function doLogout() {
  try {
    await api("POST", "/v2/admin/logout");
  } catch {
    // ignore
  }
  state.status = null;
  const sess = await api("GET", "/v2/admin/session").catch(() => ({ passwordConfigured: true }));
  showLogin(Boolean(sess.passwordConfigured));
}

export async function refreshAll(syncDrafts = true) {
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
    requestRender();
  } catch (err) {
    if (err.status === 401) {
      const sess = await api("GET", "/v2/admin/session").catch(() => ({ passwordConfigured: true }));
      showLogin(Boolean(sess.passwordConfigured));
      return;
    }
    toast(err.message, true);
  }
}

export async function fetchAudit() {
  const q = new URLSearchParams({ limit: "80" });
  if (state.auditScope === "group" && state.groupId) {
    q.set("group", state.groupId);
  }
  const resp = await api("GET", `/v2/admin/audit?${q.toString()}`);
  state.auditEvents = (resp.events || []).slice().reverse();
}
