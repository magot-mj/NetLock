import { DAY_LABELS, DAY_MS, EXPIRY_PRESETS, currentGroup, nowMs, runtime, state } from "./state.js";
import {
  ICONS,
  buildAppDatalist,
  buildAppRowInfo,
  buildCustomNumericBox,
  el,
  formatMinHHMM,
  groupAppCatalog,
  parseHHMM,
  resolveAppInput,
  toast,
} from "./dom.js";
import { api, handleMutationFeedback, refreshAll } from "./api.js";

export function closeModal() {
  runtime.modalRoot.classList.add("hidden");
  runtime.modalCard.replaceChildren();
}

export function openModal(children) {
  runtime.modalCard.replaceChildren(...(Array.isArray(children) ? children : [children]));
  runtime.modalRoot.classList.remove("hidden");
}

function openPackageListModal({ grp, titlePrefix, datalistId, field, endpointSuffix }) {
  const renderModal = () => {
    const liveGrp = state.status?.groups?.[grp.id] || grp;
    const pkgs = liveGrp.policy[field] || [];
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
                  const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/${endpointSuffix}`, {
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

    const pkgInput = el("input", {
      type: "text",
      class: "field field-mono grow",
      list: datalistId,
      placeholder: "App name or package",
    });

    const addForm = el("form", {
      class: "row",
      onsubmit: async (e) => {
        e.preventDefault();
        const pkg = resolveAppInput(pkgInput.value, catalog);
        if (!pkg) return;
        try {
          const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/${endpointSuffix}`, {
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
    }, [pkgInput, buildAppDatalist(datalistId, catalog, pkgs), el("button", { type: "submit", class: "btn btn-primary", text: "Add" })]);

    const footerActions = [];
    if (pkgs.length > 0) {
      footerActions.push(
        el("button", {
          type: "button",
          class: "btn btn-danger-outline",
          text: "Clear",
          onclick: async () => {
            try {
              const res = await api("PUT", `/v2/admin/groups/${encodeURIComponent(liveGrp.id)}/${endpointSuffix}`, {
                mode: "replace",
                packages: [],
              });
              handleMutationFeedback(res);
              await refreshAll(false);
              renderModal();
            } catch (err) {
              toast(err.message, true);
            }
          },
        })
      );
    }
    footerActions.push(el("button", { class: "btn btn-primary", text: "Done", onclick: closeModal }));

    openModal([
      el("div", { class: "row-between" }, [
        el("span", { class: "card-title", text: `${titlePrefix} · ${pkgs.length}` }),
        el("button", { class: "icon-btn", onclick: closeModal, "aria-label": "Close" }, [ICONS.close()]),
      ]),
      list,
      addForm,
      el("div", { class: "row-end" }, footerActions),
    ]);
  };

  renderModal();
}

export function openRestrictedModal(grp) {
  openPackageListModal({
    grp,
    titlePrefix: "Restrict",
    datalistId: "netlock-restricted-apps-dl",
    field: "restrictedPackages",
    endpointSuffix: "restricted-apps",
  });
}

export function openSuspendedModal(grp) {
  openPackageListModal({
    grp,
    titlePrefix: "Suspend",
    datalistId: "netlock-suspended-apps-dl",
    field: "suspendedPackages",
    endpointSuffix: "suspended-apps",
  });
}

export function openCreateGroupModal() {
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

export function confirmDeleteGroup(grp) {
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

export function openScheduleModal(grp, existing) {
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
        suspendScope: "CUSTOM",
        blockedPackages: [],
        expiresAtMs: 0,
      };
  if (!draft.suspendScope) draft.suspendScope = "CUSTOM";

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

  let mode = !draft.blockAllInternet && draft.suspendNonEssential
    ? "freeze"
    : (draft.blockAllInternet && draft.suspendNonEssential ? "focus" : "lock");

  const modeRow = el("div", { class: "ks-controls" });
  const scopeRow = el("div", { class: "ks-controls" });
  const essInput = el("input", {
    type: "checkbox",
    checked: Boolean(draft.allowEssentialApps),
    onchange: () => {
      draft.allowEssentialApps = essInput.checked;
    },
  });
  const essRow = el("div", { class: "setting-row" }, [
    el("span", { text: "Essential" }),
    el("label", { class: "switch" }, [essInput, el("span", { class: "slider" })]),
  ]);

  const applyMode = (nextMode) => {
    mode = nextMode;
    draft.blockAllInternet = mode !== "freeze";
    draft.suspendNonEssential = mode !== "lock";
    renderModeControls();
    updateSaveState();
  };

  const renderModeControls = () => {
    modeRow.replaceChildren(
      el("button", {
        type: "button",
        class: `pill${mode === "lock" ? " selected" : ""}`,
        text: "Lock",
        onclick: () => applyMode("lock"),
      }),
      el("button", {
        type: "button",
        class: `pill${mode === "focus" ? " selected" : ""}`,
        text: "Focus",
        onclick: () => applyMode("focus"),
      }),
      el("button", {
        type: "button",
        class: `pill${mode === "freeze" ? " selected" : ""}`,
        text: "Freeze",
        onclick: () => applyMode("freeze"),
      })
    );
    scopeRow.replaceChildren(
      ...([
        ["CUSTOM", "Custom"],
        ["NON_ESSENTIAL", "Non-essential"],
        ["ALL", "All"],
      ].map(([val, label]) =>
        el("button", {
          type: "button",
          class: `pill${(draft.suspendScope || "CUSTOM") === val ? " selected" : ""}`,
          text: label,
          onclick: () => {
            draft.suspendScope = val;
            renderModeControls();
          },
        })
      ))
    );
    scopeRow.classList.toggle("hidden", mode === "lock");
    essInput.checked = Boolean(draft.allowEssentialApps);
    essRow.classList.toggle("hidden", mode === "freeze");
  };
  renderModeControls();

  const expRow = el("div", { class: "preset-row-4" });
  const expCustom = buildCustomNumericBox({
    value: "",
    placeholder: "days",
    suffix: "d",
    maxDigits: 2,
    isValid: (n) => Number.isInteger(n) && n >= 1 && n <= 90,
    onChange: (digits) => {
      customExpiry = digits;
      expiryTouched = true;
      expRow.querySelectorAll(".preset-btn").forEach((b) => b.classList.remove("selected"));
      if (digits === "") {
        expRow.querySelectorAll(".preset-btn").forEach((b, idx) => {
          if (EXPIRY_PRESETS[idx] === expiryDays) b.classList.add("selected");
        });
      }
      updateSaveState();
    },
  });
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
            expCustom.setValue("");
            renderExpPresets();
            updateSaveState();
          },
        })
      );
    }
    expRow.appendChild(expCustom.box);
  };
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
        allowEssentialApps: draft.blockAllInternet ? draft.allowEssentialApps : true,
        suspendNonEssential: draft.suspendNonEssential,
        suspendScope: draft.suspendNonEssential ? (draft.suspendScope || "CUSTOM") : "CUSTOM",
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
    modeRow,
    scopeRow,
    essRow,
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
