import { desktopMQ, runtime, state, wideMQ } from "./state.js";
import { el } from "./dom.js";
import { api, refreshAll, showLogin, showMain, stopLoops } from "./api.js";
import { closeModal } from "./modals.js";
import { render } from "./view-groups.js";

runtime.renderFn = render;

function bindSharedListeners() {
  const onMQChange = () => {
    if (desktopMQ.matches && state.tab === "settings") {
      state.tab = "schedules";
    }
    render();
  };
  const onModalBackdrop = (e) => {
    if (e.target === runtime.modalRoot) closeModal();
  };
  desktopMQ.addEventListener("change", onMQChange);
  wideMQ.addEventListener("change", onMQChange);
  runtime.modalRoot.addEventListener("click", onModalBackdrop);
  return () => {
    desktopMQ.removeEventListener("change", onMQChange);
    wideMQ.removeEventListener("change", onMQChange);
    runtime.modalRoot.removeEventListener("click", onModalBackdrop);
  };
}

export function unmount() {
  stopLoops();
  clearTimeout(state.snackbarTimer);
  if (runtime.activeCleanup) {
    runtime.activeCleanup();
    runtime.activeCleanup = null;
  }
  if (runtime.embedded && runtime.dashboardRoot) {
    runtime.dashboardRoot.replaceChildren();
  }
}

export async function mount(container, opts = {}) {
  unmount();
  runtime.apiBase = opts.apiBase || "/api/apps/netlock";
  runtime.embedded = opts.embedded !== false;
  runtime.toastFn = typeof opts.toast === "function" ? opts.toast : null;

  const shell = el("div", { class: "shell" });
  runtime.dashboardRoot = el("div");
  runtime.modalCard = el("div", { class: "modal-card" });
  runtime.modalRoot = el("div", { class: "modal-backdrop hidden", role: "dialog", "aria-modal": "true" }, [runtime.modalCard]);
  runtime.snackbar = runtime.toastFn ? null : el("div", { class: "snackbar hidden", role: "status", "aria-live": "polite" });
  runtime.loginView = null;
  runtime.mainView = null;

  shell.appendChild(runtime.dashboardRoot);
  container.replaceChildren(...[shell, runtime.modalRoot, runtime.snackbar].filter(Boolean));
  runtime.activeCleanup = bindSharedListeners();

  state.session = { authenticated: true, tier: "loopback" };
  showMain();
  await refreshAll(true);
  return unmount;
}

async function bootStandalone() {
  runtime.apiBase = ".";
  runtime.embedded = false;
  runtime.toastFn = null;
  runtime.loginView = document.getElementById("login-view");
  runtime.loginForm = document.getElementById("login-form");
  runtime.loginPassword = document.getElementById("login-password");
  runtime.loginSubmit = document.getElementById("login-submit");
  runtime.loginStatus = document.getElementById("login-status");
  runtime.mainView = document.getElementById("main-view");
  runtime.dashboardRoot = document.getElementById("dashboard-root");
  runtime.modalRoot = document.getElementById("modal-root");
  runtime.modalCard = document.getElementById("modal-card");
  runtime.snackbar = document.getElementById("snackbar");

  runtime.activeCleanup = bindSharedListeners();

  runtime.loginForm.addEventListener("submit", async (e) => {
    e.preventDefault();
    runtime.loginStatus.classList.add("hidden");
    runtime.loginSubmit.disabled = true;
    try {
      const sess = await api("POST", "/v2/admin/login", { password: runtime.loginPassword.value });
      state.session = sess;
      showMain();
      await refreshAll(true);
    } catch (err) {
      runtime.loginStatus.textContent = err.message;
      runtime.loginStatus.classList.remove("hidden");
    } finally {
      runtime.loginSubmit.disabled = false;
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
