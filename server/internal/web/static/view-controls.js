import {
  KS_PRESETS,
  LOCK_LABELS,
  MAX_KILL_SWITCH_MINUTES,
  nowMs,
  requestRender,
  state,
} from "./state.js";
import { el, buildCustomNumericBox, formatCountdown, formatMinutes, toast } from "./dom.js";
import { api, handleMutationFeedback, refreshAll } from "./api.js";
import { openRestrictedModal, openSuspendedModal } from "./modals.js";

const EXTEND_PRESETS = [15, 30, 60, 120];

const MODE_LABELS = {
  lock: "Lock",
  focus: "Focus",
  blackout: "Blackout",
  freeze: "Freeze",
};

const SCOPE_OPTIONS = [
  ["CUSTOM", "Custom"],
  ["NON_ESSENTIAL", "Non-essential"],
  ["ALL", "All"],
];

const SCOPE_RANK = {
  CUSTOM: 0,
  NON_ESSENTIAL: 1,
  ALL: 2,
};

function formatScopeSuffix(scope) {
  if (scope === "ALL") return "All";
  if (scope === "NON_ESSENTIAL") return "Non-essential";
  return "";
}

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
  const activeScope = lockedSuspend ? (ks.suspendScope || "CUSTOM") : "CUSTOM";
  const activeScopeRank = SCOPE_RANK[activeScope] || 0;
  const draftScopeRank = SCOPE_RANK[state.ksScope] || 0;
  const effectiveScope = !effectiveSuspend ? "CUSTOM" : (draftScopeRank >= activeScopeRank ? state.ksScope : activeScope);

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
    const scopeSuffix = formatScopeSuffix(ks.suspendScope);
    const suspendLabel = scopeSuffix ? `Suspend · ${scopeSuffix}` : "Suspend";
    if (!ksBlocksNet) {
      metaParts.push("Internet on", suspendLabel);
    } else {
      metaParts.push(ks.allowEssentialApps === false ? "All blocked" : "Essential allowed");
      if (ks.suspendNonEssential) metaParts.push(suspendLabel);
    }
  }

  const sendKillSwitch = async (payload) => {
    try {
      const res = await api("POST", `/v2/admin/groups/${encodeURIComponent(grp.id)}/kill-switch`, payload);
      handleMutationFeedback(res);
      await refreshAll(true);
    } catch (err) {
      toast(err.message, true);
    }
  };

  const activeCurrentPayload = (durationMinutes, extend) => ({
    durationMinutes,
    extend,
    blockAllInternet: ksBlocksNet,
    allowEssentialApps: ksBlocksNet ? ks.allowEssentialApps !== false : true,
    suspendNonEssential: Boolean(ks.suspendNonEssential),
    suspendScope: ks.suspendNonEssential ? (ks.suspendScope || "CUSTOM") : "CUSTOM",
  });

  const controls = el("div", { class: "ks-controls" }, [
    el("button", {
      type: "button",
      class: `pill${(active ? (!ksBlocksNet ? "freeze" : (ks.suspendNonEssential ? "focus" : "lock")) : effectiveMode) === "lock" ? " selected" : ""}`,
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
      class: `pill${(active ? (!ksBlocksNet ? "freeze" : (ks.suspendNonEssential ? "focus" : "lock")) : effectiveMode) === "focus" ? " selected" : ""}`,
      disabled: active && ksBlocksNet && Boolean(ks.suspendNonEssential),
      text: "Focus",
      onclick: () => {
        if (active) {
          if (ksBlocksNet && ks.suspendNonEssential) return;
          sendKillSwitch({
            durationMinutes: 1,
            extend: false,
            blockAllInternet: true,
            allowEssentialApps: ksBlocksNet ? ks.allowEssentialApps !== false : true,
            suspendNonEssential: true,
            suspendScope: ks.suspendNonEssential ? (ks.suspendScope || "CUSTOM") : "CUSTOM",
          });
          return;
        }
        state.ksMode = "focus";
        requestRender();
      },
    }),
    el("button", {
      type: "button",
      class: `pill${(active ? (!ksBlocksNet ? "freeze" : (ks.suspendNonEssential ? "focus" : "lock")) : effectiveMode) === "freeze" ? " selected" : ""}`,
      disabled: lockedInternet,
      text: "Freeze",
      onclick: () => {
        if (lockedInternet) return;
        state.ksMode = "freeze";
        requestRender();
      },
    }),
  ]);

  const showScopeRow = active ? Boolean(ks.suspendNonEssential) : effectiveSuspend;
  const displayedScope = active ? (ks.suspendScope || "CUSTOM") : effectiveScope;
  const scopeRow = showScopeRow
    ? el(
        "div",
        { class: "ks-controls" },
        SCOPE_OPTIONS.map(([val, label]) => {
          const rank = SCOPE_RANK[val] || 0;
          const disabled = rank < activeScopeRank;
          return el("button", {
            type: "button",
            class: `pill${displayedScope === val ? " selected" : ""}`,
            disabled,
            text: label,
            onclick: () => {
              if (disabled) return;
              if (active) {
                if (rank === activeScopeRank) return;
                sendKillSwitch({
                  durationMinutes: 1,
                  extend: false,
                  blockAllInternet: ksBlocksNet,
                  allowEssentialApps: ksBlocksNet ? ks.allowEssentialApps !== false : true,
                  suspendNonEssential: true,
                  suspendScope: val,
                });
                return;
              }
              state.ksScope = val;
              requestRender();
            },
          });
        })
      )
    : null;

  const essChecked = active ? (ksBlocksNet ? ks.allowEssentialApps !== false : true) : effectiveAllowEss;
  const essInput = el("input", {
    type: "checkbox",
    checked: essChecked,
    disabled: lockedNoEssential,
    onchange: () => {
      if (lockedNoEssential) {
        essInput.checked = essChecked;
        return;
      }
      if (active) {
        if (essInput.checked) {
          essInput.checked = false;
          return;
        }
        sendKillSwitch({
          durationMinutes: 1,
          extend: false,
          blockAllInternet: true,
          allowEssentialApps: false,
          suspendNonEssential: Boolean(ks.suspendNonEssential),
          suspendScope: ks.suspendNonEssential ? (ks.suspendScope || "CUSTOM") : "CUSTOM",
        });
        return;
      }
      state.ksAllowEssential = essInput.checked;
      requestRender();
    },
  });
  const essRow = (active ? ksBlocksNet : effectiveBlockNet)
    ? el("div", { class: `setting-row${lockedNoEssential ? " disabled" : ""}` }, [
        el("span", { text: "Essential" }),
        el("label", { class: "switch" }, [essInput, el("span", { class: "slider" })]),
      ])
    : null;

  let durationSection;
  let actionSection;
  if (active) {
    const extPresets = el(
      "div",
      { class: "ks-extend-row" },
      EXTEND_PRESETS.map((mins) =>
        el("button", {
          type: "button",
          class: "preset-btn",
          text: `+${formatMinutes(mins)}`,
          onclick: () => sendKillSwitch(activeCurrentPayload(mins, true)),
        })
      )
    );
    const extParsed = state.ksExtendCustom === "" ? null : Number(state.ksExtendCustom);
    const extValid = Number.isInteger(extParsed) && extParsed >= 1 && extParsed <= MAX_KILL_SWITCH_MINUTES;
    const extBtn = el("button", {
      type: "button",
      class: "btn btn-danger-outline",
      disabled: !extValid,
      text: "Extend",
      onclick: async () => {
        const mins = Number(state.ksExtendCustom);
        if (!Number.isInteger(mins) || mins < 1 || mins > MAX_KILL_SWITCH_MINUTES) return;
        state.ksExtendCustom = "";
        await sendKillSwitch(activeCurrentPayload(mins, true));
      },
    });
    const { box: extCustomBox } = buildCustomNumericBox({
      value: state.ksExtendCustom,
      placeholder: "min",
      suffix: "m",
      maxDigits: 5,
      isValid: (n) => Number.isInteger(n) && n >= 1 && n <= MAX_KILL_SWITCH_MINUTES,
      onChange: (digits, valid) => {
        state.ksExtendCustom = digits;
        extBtn.disabled = digits === "" || !valid;
      },
    });
    durationSection = extPresets;
    actionSection = el("div", { class: "ks-extend-custom" }, [extCustomBox, extBtn]);
  } else {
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

    let idleActionLabel = "Lock";
    if (effectiveMode === "freeze") idleActionLabel = "Freeze";
    else if (effectiveMode === "focus") idleActionLabel = effectiveAllowEss ? "Focus" : "Blackout";

    const engageBtn = el("button", {
      type: "button",
      class: "btn full btn-primary",
      disabled: !targetValid,
      text: idleActionLabel,
      onclick: () => {
        const mins = state.ksCustom === "" ? state.ksMinutes : Number(state.ksCustom);
        if (!Number.isInteger(mins) || mins < 1 || mins > MAX_KILL_SWITCH_MINUTES) return;
        return sendKillSwitch({
          durationMinutes: mins,
          extend: false,
          blockAllInternet: effectiveBlockNet,
          allowEssentialApps: effectiveAllowEss,
          suspendNonEssential: effectiveSuspend,
          suspendScope: effectiveScope,
        });
      },
    });

    const { box: customBox } = buildCustomNumericBox({
      value: state.ksCustom,
      placeholder: "min",
      suffix: "m",
      maxDigits: 5,
      isValid: (n) => Number.isInteger(n) && n >= 1 && n <= MAX_KILL_SWITCH_MINUTES,
      onChange: (digits, valid) => {
        state.ksCustom = digits;
        presetRow.querySelectorAll(".preset-btn").forEach((b) => b.classList.remove("selected"));
        if (digits === "") {
          presetRow.querySelectorAll(".preset-btn").forEach((b, idx) => {
            if (KS_PRESETS[idx] === state.ksMinutes) b.classList.add("selected");
          });
        }
        engageBtn.disabled = !valid;
      },
    });
    presetRow.appendChild(customBox);
    durationSection = presetRow;
    actionSection = engageBtn;
  }

  return el("div", { class: "card" }, [
    el("div", { class: "row-between" }, [
      el("span", { class: "card-title", text: "Quick Lock" }),
      headerRight,
    ]),
    metaParts.length > 0 ? el("div", { class: "ks-meta xs muted", text: metaParts.join(" · ") }) : null,
    controls,
    scopeRow,
    essRow,
    durationSection,
    actionSection,
  ]);
}

export function buildAppsCard(grp) {
  const restrictedCount = (grp.policy.restrictedPackages || []).length;
  const suspendedCount = (grp.policy.suspendedPackages || []).length;
  return el("div", { class: "card card-compact", style: "gap:6px" }, [
    el("div", { class: "row-between", style: "padding:2px 0" }, [
      el("div", { class: "row", style: "gap:6px" }, [
        el("span", { style: "font-size:13px;font-weight:500", text: "Restrict" }),
        el("span", { class: "xs mono dim", text: String(restrictedCount) }),
      ]),
      el("button", {
        type: "button",
        class: "btn btn-link",
        text: "Edit",
        onclick: () => openRestrictedModal(grp),
      }),
    ]),
    el("hr", { class: "divider" }),
    el("div", { class: "row-between", style: "padding:2px 0" }, [
      el("div", { class: "row", style: "gap:6px" }, [
        el("span", { style: "font-size:13px;font-weight:500", text: "Suspend" }),
        el("span", { class: "xs mono dim", text: String(suspendedCount) }),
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
