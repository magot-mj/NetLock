import {
  currentGroup,
  desktopMQ,
  devicesByGroup,
  runtime,
  sortedGroupIds,
  state,
  syncDraftsFromGroup,
  wideMQ,
} from "./state.js";
import { ICONS, el } from "./dom.js";
import { doLogout, fetchAudit } from "./api.js";
import { confirmDeleteGroup, openCreateGroupModal } from "./modals.js";
import {
  buildAppsCard,
  buildDnsCard,
  buildKillSwitchCard,
  buildLocksCard,
} from "./view-controls.js";
import {
  buildAuditSection,
  buildDevicesSection,
  buildQueueSection,
  buildSchedulesSection,
} from "./view-workspace.js";

export function buildGroupChips() {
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

export function buildGroupsRail() {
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

  let gridChildren;
  if (wideMQ.matches) {
    const col1 = el("aside", { class: "stack-md" }, [
      buildGroupsRail(),
      buildLocksCard(grp),
    ]);
    const col2 = el("aside", { class: "stack-md" }, [
      buildKillSwitchCard(grp),
      buildAppsCard(grp),
      buildDnsCard(grp),
    ]);
    gridChildren = [col1, col2, rightWorkspace];
  } else {
    const leftRail = el("aside", { class: "stack-md" }, [
      buildKillSwitchCard(grp),
      buildAppsCard(grp),
      buildLocksCard(grp),
      buildDnsCard(grp),
    ]);
    gridChildren = [leftRail, rightWorkspace];
  }

  runtime.dashboardRoot.replaceChildren(
    header,
    el("div", { class: "desk-grid" }, gridChildren)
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
      buildAppsCard(grp),
      buildLocksCard(grp),
      buildDnsCard(grp),
    ]);
  } else if (state.tab === "devices") body = buildDevicesSection();
  else body = buildAuditSection(grp);

  runtime.dashboardRoot.replaceChildren(
    ...[topbar, groupBar, tabs, el("main", { class: "content" }, [body])].filter(Boolean)
  );
}

export function render() {
  const grp = currentGroup();
  if (!grp) return;
  if (desktopMQ.matches) renderDesktop(grp);
  else renderMobile(grp);
}
