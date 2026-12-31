import { DELAY_PRESETS, nowMs, requestRender, state } from "./state.js";
import {
  ICONS,
  el,
  formatAuditTime,
  formatCountdown,
  formatEffectiveTime,
  formatMinHHMM,
  formatMinutes,
  formatRelative,
  formatScheduleSummary,
  isScheduleActive,
  toast,
} from "./dom.js";
import { api, fetchAudit, handleMutationFeedback, refreshAll } from "./api.js";
import { openScheduleModal } from "./modals.js";

export function buildSchedulesSection(grp, inlineAdd) {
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

export function buildQueueSection(grp) {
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
          requestRender();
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

export function buildDevicesSection() {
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

export function buildAuditSection(grp) {
  const wrap = el("div", { class: "stack-sm" });
  const scopeRow = el("div", { class: "row" }, [
    el("button", {
      class: `pill${state.auditScope === "group" ? " selected" : ""}`,
      text: grp.name || grp.id,
      onclick: async () => {
        state.auditScope = "group";
        await fetchAudit().catch(() => {});
        requestRender();
      },
    }),
    el("button", {
      class: `pill${state.auditScope === "all" ? " selected" : ""}`,
      text: "All",
      onclick: async () => {
        state.auditScope = "all";
        await fetchAudit().catch(() => {});
        requestRender();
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
