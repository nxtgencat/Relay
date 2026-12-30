"use strict";

const SCOPES = [
  "sms:send",
  "sms:read",
  "devices:read",
  "webhooks:manage",
  "admin",
];
const WEBHOOK_EVENTS = [
  "message.sent",
  "message.delivered",
  "message.failed",
  "message.expired",
  "message.unknown",
  "message.cancelled",
  "message.received",
  "device.online",
  "device.offline",
  "device.revoked",
];

const loginView = document.getElementById("login-view");
const shell = document.getElementById("shell");
const logoutBtn = document.getElementById("logout-btn");
const banner = document.getElementById("banner");
const bannerText = document.getElementById("banner-text");

let pairedTimer = null;
let messagesTimer = null;
let eventsWs = null;
let eventsWsWanted = false;
let eventsWsAttempt = 0;
let eventsWsRetry = null;

function el(tag, cls, text) {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (text !== undefined) node.textContent = text;
  return node;
}

function showBanner(text, isError) {
  bannerText.textContent = text;
  banner.classList.toggle("error", isError === true);
  banner.hidden = false;
}

document.getElementById("banner-dismiss").addEventListener("click", () => {
  banner.hidden = true;
  bannerText.textContent = "";
});

function relativeTime(ts) {
  if (ts === null || ts === undefined) return "never";
  const diffMs = Math.max(0, Date.now() - ts);
  const secs = Math.floor(diffMs / 1000);
  if (secs < 60) return "just now";
  const mins = Math.floor(secs / 60);
  if (mins < 60) return `${mins}m ago`;
  const hours = Math.floor(mins / 60);
  if (hours < 24) return `${hours}h ago`;
  return `${Math.floor(hours / 24)}d ago`;
}

function formatTime(ts) {
  if (ts === null || ts === undefined) return "—";
  return new Date(ts).toLocaleString();
}

function stopPairPoll() {
  if (pairedTimer !== null) {
    clearInterval(pairedTimer);
    pairedTimer = null;
  }
}

function stopMessagesPoll() {
  if (messagesTimer !== null) {
    clearInterval(messagesTimer);
    messagesTimer = null;
  }
}

function closeEventsWs() {
  eventsWsWanted = false;
  if (eventsWsRetry !== null) {
    clearTimeout(eventsWsRetry);
    eventsWsRetry = null;
  }
  if (eventsWs !== null) {
    const ws = eventsWs;
    eventsWs = null;
    try {
      ws.close();
    } catch {
      // already closed
    }
  }
}

function showLogin() {
  stopPairPoll();
  stopMessagesPoll();
  closeEventsWs();
  banner.hidden = true;
  bannerText.textContent = "";
  shell.hidden = true;
  logoutBtn.hidden = true;
  loginView.hidden = false;
}

function connectEventsWs() {
  eventsWsWanted = true;
  const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
  const url = `${proto}//${window.location.host}/v1/events/ws`;
  let ws;
  try {
    ws = new WebSocket(url);
  } catch {
    return;
  }
  eventsWs = ws;
  ws.addEventListener("open", () => {
    eventsWsAttempt = 0;
  });
  ws.addEventListener("message", (event) => {
    let frame;
    try {
      frame = JSON.parse(String(event.data));
    } catch {
      return;
    }
    if (
      frame !== null &&
      typeof frame === "object" &&
      frame.type === "message.updated"
    ) {
      void loadMessages().catch(() => undefined);
    }
  });
  ws.addEventListener("close", () => {
    if (eventsWs === ws) eventsWs = null;
    if (!eventsWsWanted) return;
    const delay = Math.min(30_000, 1000 * 2 ** eventsWsAttempt);
    eventsWsAttempt += 1;
    eventsWsRetry = setTimeout(() => {
      eventsWsRetry = null;
      if (eventsWsWanted) connectEventsWs();
    }, delay);
  });
}

async function api(path, opts) {
  const options = opts ?? {};
  const headers = { ...(options.headers ?? {}) };
  let body;
  if (options.body !== undefined) {
    body = JSON.stringify(options.body);
    headers["content-type"] = "application/json";
  }
  const res = await fetch(path, {
    method: options.method ?? "GET",
    credentials: "same-origin",
    headers,
    body,
  });
  let data = null;
  try {
    data = await res.json();
  } catch {
    // empty/non-JSON body (e.g. 204) — data stays null
  }
  if (res.status === 401 && path !== "/v1/auth/login") {
    showLogin();
  }
  if (!res.ok) {
    const message =
      data !== null && data.error && typeof data.error.message === "string"
        ? data.error.message
        : "request failed";
    throw new Error(message);
  }
  return data;
}

async function guarded(fn) {
  try {
    await fn();
  } catch (err) {
    if (!loginView.hidden) return;
    showBanner(err instanceof Error ? err.message : "request failed", true);
  }
}

function buildCheckboxes(containerId, values, name) {
  const container = document.getElementById(containerId);
  container.replaceChildren();
  for (const value of values) {
    const label = el("label", "checkbox-label");
    const input = document.createElement("input");
    input.type = "checkbox";
    input.name = name;
    input.value = value;
    label.append(input, document.createTextNode(` ${value}`));
    container.append(label);
  }
}

function checkedValues(containerId) {
  const container = document.getElementById(containerId);
  const inputs = container.querySelectorAll("input[type='checkbox']:checked");
  const values = [];
  for (const input of inputs) values.push(input.value);
  return values;
}

async function loadDevices() {
  const data = await api("/v1/devices");
  const list = document.getElementById("device-list");
  list.replaceChildren();
  const select = document.getElementById("send-device");
  select.replaceChildren();
  const anyOpt = el("option", null, "Any device");
  anyOpt.value = "";
  select.append(anyOpt);
  const items = data !== null && Array.isArray(data.items) ? data.items : [];
  if (items.length === 0) {
    list.append(el("p", "muted", "No devices yet."));
  }
  for (const device of items) {
    const online = device.online === true || device.online_state === 1;
    const item = el("div", "item");
    const dot = el("span", online ? "dot online" : "dot");
    const revoked = device.revoked_at ? " · revoked" : "";
    const text = `${device.name ?? "device"}${device.model ? ` — ${device.model}` : ""}${revoked}`;
    item.append(dot, document.createTextNode(` ${text} `));
    item.append(
      el(
        "span",
        "muted",
        `last seen ${relativeTime(device.last_seen_at)} (${formatTime(device.last_seen_at)})`,
      ),
    );
    list.append(item);
    if (!device.revoked_at) {
      const opt = el("option", null, device.name ?? device.id);
      opt.value = device.id;
      select.append(opt);
    }
  }
}

async function startPairing() {
  stopPairPoll();
  const data = await api("/v1/pairings", { method: "POST", body: {} });
  const panel = document.getElementById("pair-panel");
  const img = document.getElementById("qr-img");
  const sas = document.getElementById("sas-code");
  const status = document.getElementById("pair-status");
  if (typeof data.qr_svg === "string") {
    img.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(data.qr_svg)}`;
  }
  sas.textContent = typeof data.sas_code === "string" ? data.sas_code : "";
  // Paste fallback (no new API): the one-time secret is only in the QR
  // payload query string (`relay://pair?v=1&server=…&pairing_id=…&secret=…`);
  // extract it and show the three values the phone's manual-entry fields ask
  // for (Server URL falls back to this dashboard origin when no public URL
  // is configured, so the payload's server param is empty).
  const qrQuery =
    typeof data.qr_payload === "string"
      ? (data.qr_payload.split("?")[1] ?? "")
      : "";
  const qrParams = new URLSearchParams(qrQuery);
  const manualServerEl = document.getElementById("pair-manual-server");
  const manualIdEl = document.getElementById("pair-manual-id");
  const manualSecretEl = document.getElementById("pair-manual-secret");
  if (manualServerEl !== null) {
    manualServerEl.textContent =
      qrParams.get("server") || window.location.origin;
  }
  if (manualIdEl !== null) {
    manualIdEl.textContent =
      typeof data.pairing_id === "string" ? data.pairing_id : "";
  }
  if (manualSecretEl !== null) {
    manualSecretEl.textContent = qrParams.get("secret") ?? "";
  }
  status.textContent = "Waiting for the phone to scan the QR code…";
  panel.hidden = false;
  const pairingId = data.pairing_id;
  pairedTimer = setInterval(() => {
    void (async () => {
      try {
        const poll = await api(`/v1/pairings/${encodeURIComponent(pairingId)}`);
        if (poll.state === "used") {
          stopPairPoll();
          panel.hidden = true;
          showBanner("Device paired.", false);
          await loadDevices();
        } else if (poll.state === "expired") {
          stopPairPoll();
          status.textContent = "Pairing expired — create a new one.";
        }
      } catch (err) {
        if (!loginView.hidden) {
          stopPairPoll();
          return;
        }
        stopPairPoll();
        status.textContent =
          err instanceof Error ? err.message : "pairing poll failed";
      }
    })();
  }, 2000);
}

async function loadMessages() {
  const data = await api("/v1/messages?limit=50");
  const tbody = document.getElementById("message-rows");
  tbody.replaceChildren();
  const items = data !== null && Array.isArray(data.items) ? data.items : [];
  if (items.length === 0) {
    const row = el("tr");
    const cell = el("td", null, "No messages yet.");
    cell.colSpan = 6;
    row.append(cell);
    tbody.append(row);
    return;
  }
  for (const m of items) {
    const row = el("tr");
    const idShort =
      typeof m.id === "string" && m.id.length > 12
        ? `${m.id.slice(0, 12)}…`
        : String(m.id ?? "—");
    row.append(el("td", null, idShort));
    row.append(el("td", null, m.to ?? m.from ?? "—"));
    const stateCell = el("td");
    stateCell.append(el("span", "pill", String(m.state ?? "—")));
    row.append(stateCell);
    row.append(el("td", null, String(m.direction ?? "—")));
    row.append(el("td", null, formatTime(m.created_at)));
    let bodyText;
    if (typeof m.body === "string") {
      bodyText = m.body.length > 60 ? `${m.body.slice(0, 60)}…` : m.body;
    } else if (typeof m.body_hash === "string") {
      bodyText = `— (${m.body_hash.slice(0, 12)}…)`;
    } else {
      bodyText = "—";
    }
    row.append(el("td", null, bodyText));
    tbody.append(row);
  }
}

async function loadKeys() {
  const data = await api("/v1/api-keys");
  const list = document.getElementById("key-list");
  list.replaceChildren();
  const items = data !== null && Array.isArray(data.items) ? data.items : [];
  if (items.length === 0) {
    list.append(el("p", "muted", "No API keys yet."));
    return;
  }
  for (const key of items) {
    const item = el("div", "item");
    const scopes = Array.isArray(key.scopes) ? key.scopes.join(", ") : "";
    const revoked = key.revoked_at ? " · revoked" : "";
    item.append(
      el(
        "span",
        null,
        `${key.name ?? "key"} (${key.prefix ?? "…"}…) [${scopes}]${revoked} `,
      ),
    );
    item.append(el("span", "muted", `created ${formatTime(key.created_at)}`));
    if (!key.revoked_at) {
      const btn = el("button", null, "Revoke");
      btn.type = "button";
      btn.addEventListener("click", () => {
        if (!window.confirm(`Revoke API key "${key.name ?? key.id}"?`)) return;
        void guarded(async () => {
          await api(`/v1/api-keys/${encodeURIComponent(key.id)}`, {
            method: "DELETE",
          });
          await loadKeys();
        });
      });
      item.append(document.createTextNode(" "), btn);
    }
    list.append(item);
  }
}

async function loadDeliveries(webhookId, container, toggleBtn) {
  const data = await api(
    `/v1/webhooks/${encodeURIComponent(webhookId)}/deliveries?limit=20`,
  );
  container.replaceChildren();
  const items = data !== null && Array.isArray(data.items) ? data.items : [];
  if (items.length === 0) {
    container.append(el("p", "muted", "No deliveries yet."));
  }
  for (const d of items) {
    const line = `${d.event_type} · ${d.status} · attempts ${d.attempts} · last ${d.last_status ?? "—"} · next ${formatTime(d.next_attempt_at)}`;
    container.append(el("div", null, line));
  }
  container.hidden = false;
  container.dataset.loaded = "1";
  toggleBtn.textContent = "Hide deliveries";
}

async function loadWebhooks() {
  const data = await api("/v1/webhooks");
  const list = document.getElementById("webhook-list");
  list.replaceChildren();
  const items = data !== null && Array.isArray(data.items) ? data.items : [];
  if (items.length === 0) {
    list.append(el("p", "muted", "No webhooks yet."));
    return;
  }
  for (const hook of items) {
    const item = el("div", "item");
    const events = Array.isArray(hook.events) ? hook.events.join(", ") : "";
    item.append(
      el(
        "span",
        null,
        `${hook.url} [${events}] · ${hook.enabled ? "enabled" : "disabled"}`,
      ),
    );
    const deliveriesBox = el("div", null);
    deliveriesBox.hidden = true;
    const toggleBtn = el("button", null, "Deliveries");
    toggleBtn.type = "button";
    toggleBtn.addEventListener("click", () => {
      if (!deliveriesBox.hidden) {
        deliveriesBox.hidden = true;
        toggleBtn.textContent = "Deliveries";
        return;
      }
      if (deliveriesBox.dataset.loaded === "1") {
        deliveriesBox.hidden = false;
        toggleBtn.textContent = "Hide deliveries";
        return;
      }
      void guarded(async () => {
        await loadDeliveries(hook.id, deliveriesBox, toggleBtn);
      });
    });
    const toggleEnabledBtn = el(
      "button",
      null,
      hook.enabled ? "Disable" : "Enable",
    );
    toggleEnabledBtn.type = "button";
    toggleEnabledBtn.addEventListener("click", () => {
      void guarded(async () => {
        await api(`/v1/webhooks/${encodeURIComponent(hook.id)}`, {
          method: "PATCH",
          body: { enabled: !hook.enabled },
        });
        await loadWebhooks();
      });
    });
    const deleteBtn = el("button", null, "Delete");
    deleteBtn.type = "button";
    deleteBtn.addEventListener("click", () => {
      if (!window.confirm(`Delete webhook ${hook.url}?`)) return;
      void guarded(async () => {
        await api(`/v1/webhooks/${encodeURIComponent(hook.id)}`, {
          method: "DELETE",
        });
        await loadWebhooks();
      });
    });
    item.append(
      document.createTextNode(" "),
      toggleBtn,
      document.createTextNode(" "),
      toggleEnabledBtn,
      document.createTextNode(" "),
      deleteBtn,
    );
    item.append(deliveriesBox);
    list.append(item);
  }
}

function activateTab(tab) {
  const buttons = document.querySelectorAll(".tab[data-tab]");
  for (const btn of buttons) {
    btn.classList.toggle("active", btn.dataset.tab === tab);
  }
  const panels = ["devices", "send", "messages", "keys", "webhooks"];
  for (const name of panels) {
    document.getElementById(`tab-${name}`).hidden = name !== tab;
  }
  if (tab === "devices") void guarded(loadDevices);
  if (tab === "messages") void guarded(loadMessages);
  if (tab === "keys") void guarded(loadKeys);
  if (tab === "webhooks") void guarded(loadWebhooks);
  if (tab === "send") void guarded(loadDevices);
}

function showShell() {
  loginView.hidden = true;
  shell.hidden = false;
  logoutBtn.hidden = false;
  connectEventsWs();
  stopMessagesPoll();
  messagesTimer = setInterval(() => {
    if (shell.hidden) return;
    void guarded(loadMessages);
  }, 10_000);
  activateTab("devices");
}

async function boot() {
  buildCheckboxes("key-scopes", SCOPES, "scope");
  buildCheckboxes("webhook-events", WEBHOOK_EVENTS, "event");
  let status = 0;
  try {
    const res = await fetch("/v1/devices", { credentials: "same-origin" });
    status = res.status;
  } catch {
    // network error — status stays 0, shell shows and loads surface errors
  }
  if (status === 401) {
    showLogin();
  } else {
    showShell();
  }
}

document.getElementById("login-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const passwordInput = document.getElementById("login-password");
  const errorEl = document.getElementById("login-error");
  void (async () => {
    try {
      await api("/v1/auth/login", {
        method: "POST",
        body: { password: passwordInput.value },
      });
      passwordInput.value = "";
      errorEl.hidden = true;
      errorEl.textContent = "";
      showShell();
    } catch (err) {
      errorEl.textContent =
        err instanceof Error ? err.message : "invalid credentials";
      errorEl.hidden = false;
    }
  })();
});

logoutBtn.addEventListener("click", () => {
  void (async () => {
    try {
      await api("/v1/auth/logout", { method: "POST", body: {} });
    } catch {
      // logout always returns to the login view
    }
    showLogin();
  })();
});

const tabButtons = document.querySelectorAll(".tab[data-tab]");
for (const btn of tabButtons) {
  btn.addEventListener("click", () => activateTab(btn.dataset.tab));
}

document.getElementById("pair-btn").addEventListener("click", () => {
  void guarded(startPairing);
});
document.getElementById("pair-cancel").addEventListener("click", () => {
  stopPairPoll();
  document.getElementById("pair-panel").hidden = true;
});
document.getElementById("devices-refresh").addEventListener("click", () => {
  void guarded(loadDevices);
});
document.getElementById("messages-refresh").addEventListener("click", () => {
  void guarded(loadMessages);
});

document.getElementById("send-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const to = document.getElementById("send-to").value.trim();
  const bodyText = document.getElementById("send-body").value;
  const deviceId = document.getElementById("send-device").value;
  const resultEl = document.getElementById("send-result");
  void guarded(async () => {
    const payload = { to, body: bodyText };
    if (deviceId) payload.device_id = deviceId;
    const data = await api("/v1/messages", {
      method: "POST",
      body: payload,
      headers: { "Idempotency-Key": window.crypto.randomUUID() },
    });
    const message = data.message ?? {};
    const text = `Sent: ${message.id ?? ""} (${message.state ?? "queued"})`;
    resultEl.textContent = text;
    resultEl.hidden = false;
    showBanner(text, false);
  });
});

document.getElementById("key-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const name = document.getElementById("key-name").value.trim();
  const scopes = checkedValues("key-scopes");
  void guarded(async () => {
    if (scopes.length === 0) {
      showBanner("Select at least one scope.", true);
      return;
    }
    const data = await api("/v1/api-keys", {
      method: "POST",
      body: { name, scopes },
    });
    showBanner(`API key created (shown once): ${data.key ?? ""}`, false);
    await loadKeys();
  });
});

document.getElementById("webhook-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const url = document.getElementById("webhook-url").value.trim();
  const secretInput = document.getElementById("webhook-secret");
  const events = checkedValues("webhook-events");
  void guarded(async () => {
    if (events.length === 0) {
      showBanner("Select at least one event.", true);
      return;
    }
    const payload = { url, events };
    if (secretInput.value) payload.secret = secretInput.value;
    const data = await api("/v1/webhooks", { method: "POST", body: payload });
    secretInput.value = "";
    if (typeof data.secret === "string" && data.secret) {
      showBanner(`Webhook secret (shown once): ${data.secret}`, false);
    } else {
      showBanner("Webhook created.", false);
    }
    await loadWebhooks();
  });
});

void boot();
