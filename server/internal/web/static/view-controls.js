import {
  KS_PRESETS,
  LOCK_LABELS,
  MAX_KILL_SWITCH_MINUTES,
  nowMs,
  requestRender,
  state,
} from "./state.js";
import { el, formatCountdown, formatMinutes, toast } from "./dom.js";
import { api, handleMutationFeedback, refreshAll } from "./api.js";
import { openRestrictedModal, openSuspendedModal } from "./modals.js";

const MODE_LABELS = {
  lock: "Lock",
  focus: "Focus",
  blackout: "Blackout",
  freeze: "Freeze",
};

export function buildKillSwitchCard(grp) {
  const ks = grp.policy.remoteKillSwitch || {};
  const active = Boolean(ks.expiresAtMs && ks.expiresAtMs > nowMs());
  const ksBlocksNet = ks.blockAllInternet !== false;
  const lockedInternet = active && ksBlocksNet;
  const lockedSuspend = active && Boolean(ks.suspendNonEssential);
  const lockedNoEssential = active && ksBlocksNet && ks.allowEssentialApps === false;

  let effectiveMode = state.ksMode;
  if (lockedInternet && effectiveMode === "freeze") {
    effectiveMode = lockedSuspend ? "focus" : "lock";
  }
  if (lockedSuspend && effectiveMode === "lock") {
    effectiveMode = lockedInternet ? "focus" : "freeze";
  }
  const effectiveBlockNet = effectiveMode !== "freeze";
  const effectiveSuspend = effectiveMode !== "lock";
  const effectiveAllowEss = !effectiveBlockNet ? true : (lockedNoEssential ? false : state.ksAllowEssential);

  const customParsed = state.ksCustom === "" ? null : Number(state.ksCustom);
  const customValid =
    state.ksCustom === "" || (Number.isInteger(customParsed) && customParsed >= 1 && customParsed <= MAX_KILL_SWITCH_MINUTES);
  const targetMins = customParsed !== null ? customParsed : state.ksMinutes;
  const targetValid = customValid && targetMins >= 1 && targetMins <= MAX_KILL_SWITCH_MINUTES;

  const serverMode = state.status?.activeKillSwitchModes?.[grp.id];
  let activeLabel = MODE_LABELS[serverMode] || "";
  if (!activeLabel && active) {
    if (!ksBlocksNet) activeLabel = "Freeze";
    else if (ks.suspendNonEssential && ks.allowEssentialApps === false) activeLabel = "Blackout";
    else if (ks.suspendNonEssential) activeLabel = "Focus";
    else activeLabel = "Lock";
  }

  const headerRight = active
    ? el("div", { class: "row", style: "gap:8px" }, [
        el("span", { class: "status-active", text: activeLabel }),
        el("span", {
          class: "ks-countdown mono",
          "data-countdown-ms": String(ks.expiresAtMs),
          text: formatCountdown(ks.expiresAtMs - nowMs()),
        }),
      ])
    : el("span", { class: "xs dim", text: "Off" });

  const metaParts = [];
  if (active) {
    if (!ksBlocksNet) {
      metaParts.push("Internet on", "Suspend");
    } else {
      metaParts.push(ks.allowEssentialApps === false ? "All blocked" : "Essential allowed");
      if (ks.suspendNonEssential) metaParts.push("Suspend");
    }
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
          requestRender();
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
      class: `pill${effectiveMode === "lock" ? " selected" : ""}`,
      disabled: lockedSuspend,
      text: "Lock",
      onclick: () => {
        if (lockedSuspend) return;
        state.ksMode = "lock";
        requestRender();
      },
    }),
    el("button", {
      type: "button",
      class: `pill${effectiveMode === "focus" ? " selected" : ""}`,
      text: "Focus",
      onclick: () => {
        state.ksMode = "focus";
        requestRender();
      },
    }),
    el("button", {
      type: "button",
      class: `pill${effectiveMode === "freeze" ? " selected" : ""}`,
      disabled: lockedInternet,
      text: "Freeze",
      onclick: () => {
        if (lockedInternet) return;
        state.ksMode = "freeze";
        requestRender();
      },
    }),
  ]);

  const essInput = el("input", {
    type: "checkbox",
    checked: effectiveAllowEss,
    disabled: lockedNoEssential,
    onchange: () => {
      if (lockedNoEssential) {
        essInput.checked = effectiveAllowEss;
        return;
      }
      state.ksAllowEssential = essInput.checked;
      requestRender();
    },
  });
  const essRow = effectiveBlockNet
    ? el("div", { class: `setting-row${lockedNoEssential ? " disabled" : ""}` }, [
        el("span", { text: "Essential" }),
        el("label", { class: "switch" }, [essInput, el("span", { class: "slider" })]),
      ])
    : null;

  let idleActionLabel = "Lock";
  if (effectiveMode === "freeze") idleActionLabel = "Freeze";
  else if (effectiveMode === "focus") idleActionLabel = effectiveAllowEss ? "Focus" : "Blackout";

  const engageBtn = el("button", {
    type: "button",
    class: `btn full${active ? " btn-danger-outline" : " btn-primary"}`,
    disabled: !targetValid,
    text: active ? "Extend / Tighten" : idleActionLabel,
    onclick: async () => {
      try {
        const res = await api("POST", `/v2/admin/groups/${encodeURIComponent(grp.id)}/kill-switch`, {
          durationMinutes: targetMins,
          blockAllInternet: effectiveBlockNet,
          allowEssentialApps: effectiveAllowEss,
          suspendNonEssential: effectiveSuspend,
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
    essRow,
    engageBtn,
  ]);
}

export function buildRestrictedCard(grp) {
  const count = (grp.policy.restrictedPackages || []).length;
  return el("div", { class: "card card-compact" }, [
    el("div", { class: "row-between", style: "padding:2px 0" }, [
      el("div", { class: "row", style: "gap:6px" }, [
        el("span", { style: "font-size:13px;font-weight:500", text: "Restricted" }),
        el("span", { class: "xs mono dim", text: String(count) }),
      ]),
      el("button", {
        type: "button",
        class: "btn btn-link",
        text: "Edit",
        onclick: () => openRestrictedModal(grp),
      }),
    ]),
  ]);
}

export function buildSuspendedCard(grp) {
  const count = (grp.policy.suspendedPackages || []).length;
  return el("div", { class: "card card-compact" }, [
    el("div", { class: "row-between", style: "padding:2px 0" }, [
      el("div", { class: "row", style: "gap:6px" }, [
        el("span", { style: "font-size:13px;font-weight:500", text: "Suspend" }),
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

export function buildLocksCard(grp) {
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

export function buildDnsCard(grp) {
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
            requestRender();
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
