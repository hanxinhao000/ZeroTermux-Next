// Terminal page — mirrors terminal/TerminalScreen.kt: xterm.js over the
// WebSocket protocol in doc/remote-access.md (snapshot + live output, JSON
// control frames, input/resize upstream), the repeatable extra-keys row with
// sticky CTRL/ALT, the session switcher, the AI side panel, and the menu's
// terminal actions (login shell, plugin actions, reset, keep-screen-on,
// close session).

import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";

import {
  h, appIcon, textButton, dialog, sheet, confirmDialog, toast,
  actionRow, choiceRow,
} from "../ui.js";
import { t, facts } from "../i18n.js";
import { store, onInvalidate } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import { appearance, onAppearanceChange } from "../theme.js";
import { resolveColors, xtermTheme } from "../term-theme.js";
import { onPageLeave } from "../lifecycle.js";
import { mountPage, sshEndpoint, loggedFallback } from "./common.js";

const backend = () => store.backend;
const WIDE = () => window.matchMedia("(min-width: 840px)").matches;

// --- transports ---------------------------------------------------------------

function encodeInput(text) {
  const bytes = new TextEncoder().encode(text);
  let binary = "";
  for (let i = 0; i < bytes.length; i += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(binary);
}

/** Live WebSocket attach for the tools/REST transports. */
function socketTransport(sessionKey, handlers) {
  const ws = new WebSocket(backend().terminalUrl(sessionKey));
  ws.binaryType = "arraybuffer";
  let closed = false;
  const send = (frame) => {
    if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(frame));
  };
  ws.addEventListener("message", (event) => {
    if (typeof event.data === "string") {
      let frame;
      try {
        frame = JSON.parse(event.data);
      } catch (_) {
        return;
      }
      if (frame?.type === "attached") handlers.onAttached?.(frame);
      else if (frame?.type === "exit") handlers.onExit?.(frame.status);
      else if (frame?.type === "end") handlers.onEnd?.(frame.reason);
      return;
    }
    handlers.onOutput?.(new Uint8Array(event.data));
  });
  ws.addEventListener("close", (event) => {
    if (!closed) handlers.onClose?.(event);
  });
  ws.addEventListener("error", () => handlers.onError?.());
  return {
    sendInput: (text) => send({ type: "input", data: encodeInput(text) }),
    resize: (columns, rows) => send({ type: "resize", columns, rows }),
    close() {
      closed = true;
      try {
        ws.close();
      } catch (_) {
        // already gone
      }
    },
    get ready() {
      return ws.readyState === WebSocket.OPEN;
    },
  };
}

/** In-page scripted shell for ?mock= previews — same surface as the socket. */
function mockTransport(sessionKey) {
  const script = backend().terminalScript(sessionKey);
  const encoder = new TextEncoder();
  let line = "";
  let exited = false;
  let handlers = {};
  const write = (text) => handlers.onOutput?.(encoder.encode(text));
  const respond = () => {
    const out = script.respond(line);
    line = "";
    for (const l of out) {
      if (l === "__EXIT__") {
        exited = true;
        handlers.onExit?.(0);
        continue;
      }
      write(`${l}\r\n`);
    }
  };
  return {
    attachHandlers(h) {
      handlers = h;
    },
    sendInput(text) {
      if (exited) return;
      for (const ch of text) {
        if (ch === "\r" || ch === "\n") {
          write("\r\n");
          respond();
        } else if (ch === "\x7f" || ch === "\b") {
          if (line.length) {
            line = line.slice(0, -1);
            write("\b \b");
          }
        } else if (ch === "\x03") {
          line = "";
          write("^C\r\n");
          respond();
        } else if (ch >= " ") {
          line += ch;
          write(ch);
        }
      }
    },
    resize() {},
    close() {
      exited = true;
    },
    get ready() {
      return !exited;
    },
    get motd() {
      return script.motd ?? [];
    },
  };
}

// --- extra keys ---------------------------------------------------------------

const BUILTIN_KEY_ROWS = [
  ["ESC", "/", "-", "HOME", "UP", "END", "PGUP"],
  ["TAB", "CTRL", "ALT", "LEFT", "DOWN", "RIGHT", "PGDN"],
];

const KEY_SEQUENCES = {
  ESC: "\x1b",
  TAB: "\t",
  SPACE: " ",
  BKSP: "\x7f",
  DEL: "\x1b[3~",
  HOME: "\x1b[1~",
  END: "\x1b[4~",
  PGUP: "\x1b[5~",
  PGDN: "\x1b[6~",
  UP: "\x1b[A",
  DOWN: "\x1b[B",
  RIGHT: "\x1b[C",
  LEFT: "\x1b[D",
};
const ARROW_MODS = { UP: "A", DOWN: "B", RIGHT: "C", LEFT: "D" };
const REPEATABLE = new Set(["UP", "DOWN", "LEFT", "RIGHT", "PGUP", "PGDN", "HOME", "END"]);

const CTRL_CHARS = {
  "[": "\x1b", "\\": "\x1c", "]": "\x1d", "^": "\x1e", "_": "\x1f", "?": "\x7f", "@": "\x00", " ": "\x00",
};

function ctrlByte(ch) {
  const lower = ch.toLowerCase();
  if (lower >= "a" && lower <= "z") return String.fromCharCode(lower.charCodeAt(0) - 96);
  return CTRL_CHARS[ch] ?? ch;
}

function keySequence(key, { ctrl, alt }) {
  const arrow = ARROW_MODS[key];
  if (arrow) {
    const mod = ctrl && alt ? 7 : ctrl ? 5 : alt ? 3 : 1;
    return mod === 1 ? `\x1b[${arrow}` : `\x1b[1;${mod}${arrow}`;
  }
  const base = KEY_SEQUENCES[key] ?? (key.length === 1 ? key : null);
  if (base == null) return null;
  if (ctrl || alt) {
    const tilde = /^\x1b\[(\d+)~$/.exec(base);
    if (tilde) {
      const mod = ctrl && alt ? 7 : ctrl ? 5 : alt ? 3 : 1;
      return `\x1b[${tilde[1]};${mod}~`;
    }
    let out = ctrl ? ctrlByte(base) : base;
    if (alt) out = `\x1b${out}`;
    return out;
  }
  return base;
}

// --- ai panel -----------------------------------------------------------------

function aiEntryNode(entry) {
  switch (entry.kind) {
    case "human":
      return h("div", { class: "zt-ai-msg is-human" }, h("div", { class: "zt-ai-bubble", text: entry.text }));
    case "ai":
      return h("div", { class: "zt-ai-msg is-ai" },
        h("div", { class: "zt-ai-bubble zt-ai-text", text: entry.text }));
    case "command": {
      const step = entry.step ?? {};
      return h("div", { class: "zt-ai-msg is-command" },
        h("div", { class: "zt-ai-step" },
          h("div", { class: "zt-ai-step-head" },
            appIcon("ic_terminal", "zt-icon is-small"),
            h("code", { class: "zt-mono", text: step.command ?? "" }),
            h("span", { class: `zt-ai-step-state ${entry.ran ? "is-ran" : "is-skipped"}`, text: entry.ran ? t("ai_step_ran") : t("ai_step_skipped") })),
          step.description ? h("div", { class: "zt-ai-step-desc", text: step.description }) : null,
          entry.output?.length ? h("pre", { class: "zt-ai-step-output zt-mono", text: entry.output.join("\n") }) : null));
    }
    case "compacted":
      return h("div", { class: "zt-ai-divider", text: t("ai_compacted_mark") });
    case "model":
      return h("div", { class: "zt-ai-divider", text: t("ai_model_switched", entry.model ?? "") });
    case "failed":
      return h("div", { class: "zt-ai-msg is-failed" },
        h("div", { class: "zt-ai-bubble", text: entry.failure ?? t("ai_fail_unexpected") }));
    default:
      return null;
  }
}

function aiStatusText(chat) {
  if (chat?.status === "awaiting") return t("ai_waiting_confirmation");
  if (chat?.status === "thinking") return t("ai_agent_thinking");
  if (chat?.status === "compacting") return t("ai_compacting");
  return "";
}

async function openAiPanel(sessionKey, { onClose } = {}) {
  if (!supports(backend(), "ai/chat")) return;
  let settings;
  try {
    settings = await backend().aiRead();
  } catch (_) {
    return;
  }
  if (!settings?.enabled || !settings.connection) return;

  const region = document.getElementById("dialogRegion");
  if (!region) return;

  let chat = { entries: [], status: "idle", awaiting: null };
  let models = [];
  try {
    chat = await backend().aiChatHistory(sessionKey);
    models = await backend().aiModels().catch(loggedFallback([]));
  } catch (_) {
    // A history failure still opens the panel with an empty transcript.
  }

  const transcript = h("div", { class: "zt-ai-transcript" });
  const statusLine = h("div", { class: "zt-ai-status" });
  const awaitingBox = h("div", { class: "zt-ai-awaiting" });
  const input = h("input", {
    class: "field-input zt-ai-input",
    type: "text",
    placeholder: t("ai_chat_hint"),
    attrs: { "aria-label": t("ai_chat_hint") },
  });
  const sendBtn = textButton(t("ai_chat_send"), null, { tone: "primary" });
  const offInvalidate = onInvalidate("ai", refresh);

  function renderTranscript() {
    transcript.replaceChildren(
      ...(chat.entries ?? []).map(aiEntryNode).filter(Boolean),
      chat.entries?.length ? null : h("div", { class: "zt-ai-empty", text: t("ai_enable_body") }));
    transcript.scrollTop = transcript.scrollHeight;
  }

  function renderAwaiting() {
    awaitingBox.replaceChildren();
    if (chat.awaiting) {
      const step = chat.awaiting;
      awaitingBox.append(
        h("div", { class: "zt-ai-awaiting-card" },
          h("div", { class: "zt-ai-step-head" },
            appIcon("ic_ai", "zt-icon is-small"),
            h("span", { class: "zt-ai-awaiting-title", text: t("ai_waiting_confirmation") })),
          h("code", { class: "zt-mono zt-ai-awaiting-cmd", text: step.command ?? "" }),
          step.description ? h("div", { class: "zt-ai-step-desc", text: step.description }) : null,
          h("div", { class: "zt-ai-awaiting-actions" },
            textButton(t("ai_skip"), () => answer(false), { tone: "muted" }),
            textButton(t("ai_run"), () => answer(true), { tone: "primary" }))));
    }
  }

  function renderStatus() {
    statusLine.textContent = aiStatusText(chat);
    statusLine.className = `zt-ai-status ${chat.status && chat.status !== "idle" ? "is-active" : ""}`;
    input.disabled = chat.status === "awaiting";
    sendBtn.disabled = chat.status === "awaiting" || !input.value.trim();
  }

  function refresh() {
    renderTranscript();
    renderAwaiting();
    renderStatus();
  }

  async function send() {
    const text = input.value.trim();
    if (!text) return;
    input.value = "";
    try {
      chat = await backend().aiChatSend(sessionKey, text);
      refresh();
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
    }
  }

  async function answer(approved) {
    try {
      chat = await backend().aiChatAnswer(sessionKey, approved);
      refresh();
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
    }
  }

  input.addEventListener("input", renderStatus);
  input.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      send();
    }
  });
  sendBtn.addEventListener("click", send);

  const modelChip = h("button", {
    class: "zt-ai-model", type: "button",
    text: settings.connection.model ?? settings.connection.format ?? "",
  });
  const panel = h("div", { class: "zt-ai-panel", role: "complementary", attrs: { "aria-label": t("ai_assistant") } },
    h("div", { class: "zt-ai-head" },
      h("span", { class: "zt-ai-title" }, appIcon("ic_ai"), h("span", { text: t("ai_assistant") })),
      modelChip,
      (() => {
        const closeBtn = h("button", { class: "icon-button", type: "button", attrs: { "aria-label": t("close") } }, appIcon("ic_close"));
        closeBtn.addEventListener("click", close);
        return closeBtn;
      })()),
    h("div", { class: "zt-ai-body" },
      statusLine, awaitingBox, transcript,
      h("div", { class: "zt-ai-composer" }, input, sendBtn)));

  const backdrop = h("div", { class: `zt-ai-backdrop ${WIDE() ? "is-docked" : ""}`, role: "presentation" }, panel);
  function close() {
    offInvalidate();
    backdrop.remove();
    onClose?.();
  }
  backdrop.addEventListener("click", (e) => {
    if (!WIDE() && e.target === backdrop) close();
  });
  document.addEventListener("keydown", function onKey(e) {
    if (e.key === "Escape") {
      document.removeEventListener("keydown", onKey);
      close();
    }
  });
  region.append(backdrop);
  refresh();
  input.focus();

  if (models.length > 1) {
    modelChip.addEventListener("click", () => {
      dialog({
        title: t("ai_model"),
        wide: true,
        body: () => h("div", { class: "zt-dialog-body" },
          models.map((m) => choiceRow({
            label: m,
            selected: m === (settings.connection.model ?? models[0]),
            onClick: async () => {
              try {
                settings = await backend().aiModify({ connection: { model: m } });
                modelChip.textContent = m;
              } catch (error) {
                toast(error?.message || t("err_generic"), { error: true });
              }
            },
          }))),
        actions: [{ label: t("cancel"), onClick: () => false }],
      });
    });
  }
}

// --- session switcher ---------------------------------------------------------

function fromPath(queryFrom) {
  if (!queryFrom) return "/sessions";
  if (queryFrom.startsWith("env:")) return `/environments/${queryFrom.slice(4)}`;
  if (queryFrom === "home") return "/environments";
  return `/${queryFrom}`;
}

async function openSessionSwitcher(params) {
  const b = backend();
  const sessionKey = params.key;
  const sessions = await b.listSessions().catch(loggedFallback([]));
  const current = sessions.find((s) => s.key === sessionKey);
  const siblings = sessions
    .filter((s) => current?.kind === "ssh"
      ? s.kind === "ssh" && s.sshHostId === current.sshHostId
      : s.kind === "environment" && s.environmentId === current?.environmentId)
    .sort((a, b2) => a.number - b2.number);

  let heading = t("sessions");
  if (current?.kind === "environment" && can(b, "environments")) {
    const env = (await b.listEnvironments().catch(loggedFallback([]))).find((e) => e.id === current.environmentId);
    if (env) heading = facts(env.name, t("session_number", current.number));
  } else if (current?.kind === "ssh" && can(b, "ssh")) {
    const host = (await b.listSshHosts().catch(loggedFallback([]))).find((x) => x.id === current.sshHostId);
    if (host) heading = facts(host.name || sshEndpoint(host), t("session_number", current.number));
  }

  const from = params.query?.from ?? "sessions";
  const list = h("div", { class: "zt-sheet-list" });
  for (const s of siblings) {
    const row = h("div", { class: "zt-session-pick", role: "button", tabindex: 0 },
      h("div", { class: "zt-env-row-main" },
        h("div", { class: "zt-env-row-name", text: facts(t("session_number", s.number), s.title) }),
        h("div", { class: "zt-env-row-meta zt-mono", text: s.directory ?? "" }),
        s.runningProgram ? h("div", { class: "zt-env-row-meta", text: s.runningProgram }) : null),
      s.key === sessionKey ? appIcon("ic_check", "zt-icon is-small") : null);
    const open = () => navigate(`/terminal/${encodeURIComponent(s.key)}?from=${encodeURIComponent(from)}`);
    row.addEventListener("click", open);
    list.append(row);
  }
  if (!siblings.length) list.append(h("div", { class: "zt-empty-body", text: t("no_sessions") }));

  const actions = [];
  if (current?.kind === "environment" && supports(b, "sessions/new")) {
    actions.push({
      label: t("new_session"), primary: true,
      onClick: async () => {
        try {
          const opened = await b.openSession(current.environmentId, { fresh: true });
          const key = opened?.sessionKey ?? opened?.key ?? opened?.session?.sessionKey ?? opened?.session?.key;
          if (key != null) navigate(`/terminal/${encodeURIComponent(key)}?from=${encodeURIComponent(from)}`);
        } catch (error) {
          toast(error?.message || t("err_generic"), { error: true });
        }
      },
    });
  }
  sheet({ title: heading, body: list, actions });
}

// --- terminal menu ------------------------------------------------------------

// --- page ---------------------------------------------------------------------

function terminalPage(params) {
  const sessionKey = params.key;
  return mountPage(async () => {
    const b = backend();
    const sessions = await b.listSessions();
    const session = sessions.find((s) => s.key === sessionKey);
    if (!session) {
      const err = new Error(t("session_ended"));
      err.kind = "not_found";
      throw err;
    }
    const [env, host, aiAvailable] = await Promise.all([
      session.kind === "environment" && session.environmentId != null && can(b, "environments")
        ? b.environmentDetails(session.environmentId).catch(loggedFallback(null))
        : Promise.resolve(null),
      session.kind === "ssh" && can(b, "ssh")
        ? b.listSshHosts().then((hosts) => hosts.find((x) => x.id === session.sshHostId) ?? null).catch(loggedFallback(null))
        : Promise.resolve(null),
      supports(b, "ai/chat")
        ? b.aiRead().then((s) => s?.enabled === true && s?.connection != null).catch(() => false)
        : Promise.resolve(false),
    ]);
    const title = env?.name ?? (host ? (host.name || sshEndpoint(host)) : t("terminal"));
    aiReady = aiAvailable;
    setTopbarTitle(title);
    setTopbarActions(buildTopbarActions(params, session));
    renderShell();
    return buildTerminalDom({ session, env, host, params });
  });
}

let aiReady = false;

function buildTopbarActions(params, session) {
  const wrap = h("div", { class: "zt-topbar-actions-inner" });
  if (aiReady) {
    const aiBtn = h("button", {
      class: "icon-button", type: "button",
      attrs: { "aria-label": t("ai_assistant") },
    }, appIcon("ic_ai"));
    aiBtn.addEventListener("click", () => {
      openAiPanel(params.key);
    });
    wrap.append(aiBtn);
  }
  const sessionsBtn = h("button", {
    class: "icon-button", type: "button",
    attrs: { "aria-label": t("sessions") },
  }, appIcon("ic_layers"));
  sessionsBtn.addEventListener("click", () => openSessionSwitcher(params));
  const moreBtn = h("button", {
    class: "icon-button", type: "button",
    attrs: { "aria-label": t("more_options") },
  }, appIcon("ic_more_vert"));
  moreBtn.addEventListener("click", () => openTerminalMenu(params, session));
  wrap.append(sessionsBtn, moreBtn);
  return wrap;
}

async function openTerminalMenu(params, session) {
  const b = backend();
  const items = [];
  if (aiReady) {
    items.push({ label: t("ai_assistant"), iconName: "ic_ai", onClick: () => openAiPanel(params.key) });
  }
  items.push({
    label: t("paste"), iconName: "ic_paste",
    onClick: () => navigator.clipboard.readText()
      .then((text) => { if (text) lastTransport?.sendInput(text); })
      .catch(() => toast(t("paste_failed"), { error: true })),
  });
  items.push({
    label: t("reset_terminal"), iconName: "ic_refresh",
    onClick: () => { lastTerm?.reset(); lastTransport?.sendInput(""); },
  });

  const envId = session.environmentId;

  if (supports(b, "plugins/run")) {
    try {
      const contrib = await b.pluginContributions?.();
      for (const action of contrib?.terminalActions ?? []) {
        items.push({
          label: action.title,
          iconName: "ic_plugins",
          onClick: () => b.runPlugin(action.pluginId, action.contributionId ?? action.id, envId ?? null, {})
            .then(() => toast(t("plugin_done")))
            .catch((e) => toast(e?.message || t("err_generic"), { error: true })),
        });
      }
    } catch (_) {
      // contributions unavailable — no plugin entries
    }
  }

  if ("wakeLock" in navigator) {
    items.push({
      label: t("keep_screen_on"), iconName: "ic_eye",
      checked: wakeLock.isHeld(),
      onClick: () => wakeLock.toggle(),
    });
  }

  items.push({
    label: t("close_session"), iconName: "ic_close", danger: true,
    onClick: async () => {
      const number = t("session_number", session.number);
      const confirmed = await confirmDialog({
        title: t("close_session_confirm", number),
        body: session.runningProgram ? t("close_session_running", session.runningProgram) : null,
        confirmLabel: t("close_session"),
        danger: true,
      });
      if (!confirmed) return;
      try {
        await b.closeSession(session.key);
        navigate(fromPath(params.query?.from));
      } catch (error) {
        toast(error?.message || t("err_generic"), { error: true });
      }
    },
  });

  await dialog({
    title: session.title ?? t("terminal"),
    body: () => h("div", { class: "zt-dialog-body zt-menu-list" },
      items.map((item) => actionRow({
        label: item.label,
        iconName: item.iconName,
        danger: item.danger,
        trailing: item.checked != null ? (item.checked ? appIcon("ic_check", "zt-icon is-small") : null) : null,
        onClick: () => { item.onClick?.(); },
      }))),
    actions: [{ label: t("close"), onClick: () => false }],
  });
}

// Wake-lock singleton for the terminal page.
const wakeLock = (() => {
  let sentinel = null;
  return {
    isHeld: () => sentinel != null,
    async toggle() {
      if (sentinel) {
        await sentinel.release().catch(() => {});
        sentinel = null;
        return;
      }
      try {
        sentinel = await navigator.wakeLock.request("screen");
        sentinel.addEventListener("release", () => { sentinel = null; });
      } catch (_) {
        toast(t("wake_lock_failed"), { error: true });
      }
    },
    async release() {
      if (sentinel) {
        await sentinel.release().catch(() => {});
        sentinel = null;
      }
    },
  };
})();

// The attach targets the live DOM node; the page registers its disposer so a
// navigation away always closes the socket and frees the terminal.
let lastTerm = null;
let lastTransport = null;

function buildTerminalDom({ session, env, host, params }) {
  const page = h("div", { class: "zt-page zt-terminal-page" });
  const termHost = h("div", { class: "zt-terminal-host" });
  const statusStrip = h("div", { class: "zt-term-status" });
  const sshStrip = h("div", { class: "zt-term-ssh" });
  const keysRow = h("div", { class: "zt-extra-keys" });
  page.append(termHost, statusStrip, sshStrip, keysRow);

  requestAnimationFrame(() => attachTerminal(termHost, statusStrip, sshStrip, keysRow, { session, env, host, params }));
  return page;
}

function attachTerminal(termHost, statusStrip, sshStrip, keysRow, { session, env, host, params }) {
  const b = backend();
  const isMock = typeof b.terminalScript === "function";
  const encoder = new TextEncoder();

  let pluginSchemes = [];
  let keyRows = BUILTIN_KEY_ROWS;
  if (supports(b, "plugins/ui")) {
    Promise.resolve(b.pluginContributions?.())
      .then((contrib) => {
        pluginSchemes = contrib?.colorSchemes ?? [];
        const layoutKey = appearance().keyLayout;
        const layout = (contrib?.keyLayouts ?? []).find((l) => l.key === layoutKey || l.name === layoutKey);
        if (layout?.rows?.length) keyRows = layout.rows.map((row) => row.map(String));
        term.options.theme = xtermTheme(resolveColors(appearance().terminalScheme, pluginSchemes));
        renderKeys();
      })
      .catch(() => {});
  }

  const term = new Terminal({
    fontFamily: appearance().fontFamily || "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace",
    fontSize: appearance().fontSize,
    cursorBlink: appearance().cursorBlink,
    scrollback: appearance().scrollback,
    theme: xtermTheme(resolveColors(appearance().terminalScheme, pluginSchemes)),
    allowProposedApi: true,
  });
  const fit = new FitAddon();
  term.loadAddon(fit);
  term.open(termHost);
  lastTerm = term;

  // --- connection state -------------------------------------------------------
  const transportRef = { current: null };
  let ended = false;
  let reconnectTimer = null;
  let reconnectAttempts = 0;

  function setStatus(text, { tone = "", action } = {}) {
    statusStrip.replaceChildren();
    if (!text) {
      statusStrip.className = "zt-term-status";
      statusStrip.style.display = "none";
      return;
    }
    statusStrip.style.display = "";
    statusStrip.className = `zt-term-status ${tone}`;
    statusStrip.append(h("span", { class: "zt-term-status-text", text }));
    if (action) statusStrip.append(action);
  }

  function showEnded(kind) {
    ended = true;
    const btn = textButton(t("close"), () => navigate(fromPath(params.query?.from)), { tone: "primary" });
    setStatus(kind === "overflowed" ? t("term_overflowed") : t("session_ended"), { tone: "is-ended", action: btn });
  }

  const handlers = {
    onOutput(bytes) {
      term.write(bytes);
    },
    onAttached() {
      reconnectAttempts = 0;
      setStatus("");
    },
    onExit(status) {
      term.write(`\r\n\x1b[90m[${t("process_exited", status ?? "?")}]\x1b[0m\r\n`);
      showEnded("exit");
    },
    onEnd(reason) {
      if (reason === "overflowed") {
        // The server dropped only this observer; a fresh attach replays the
        // snapshot, so reconnect silently after a beat.
        setStatus(t("ssh_reconnecting"), { tone: "is-warn" });
        scheduleReconnect();
      } else {
        showEnded("session_ended");
      }
    },
    onClose() {
      if (ended) return;
      setStatus(t("ssh_reconnecting"), { tone: "is-warn", action: reconnectButton() });
      scheduleReconnect();
    },
    onError() {
      if (ended) return;
      setStatus(t("ssh_reconnecting"), { tone: "is-warn", action: reconnectButton() });
      scheduleReconnect();
    },
  };
  if (!isMock) {
    // socketTransport was constructed with an empty handlers bag; rebind by
    // recreating is wasteful — instead the transport accepts handlers late.
  }

  function reconnectButton() {
    return textButton(t("ssh_reconnect"), () => {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
      reconnectAttempts = 0;
      attach();
    }, { tone: "muted" });
  }

  function scheduleReconnect() {
    if (reconnectTimer || ended) return;
    const delay = Math.min(8000, 1000 * 2 ** reconnectAttempts);
    reconnectAttempts += 1;
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      attach();
    }, delay);
  }

  // attach() is the single place a transport comes alive — first connect and
  // every reconnect go through it so the snapshot always replays cleanly. The
  // socket binds handlers at construction; the mock takes them late.
  function attach() {
    transportRef.current?.close();
    const tr = isMock ? mockTransport(session.key) : socketTransport(session.key, handlers);
    if (isMock) {
      tr.attachHandlers(handlers);
      for (const line of tr.motd ?? []) {
        handlers.onOutput(encoder.encode(`${line}\r\n`));
      }
    }
    transportRef.current = tr;
    lastTransport = tr;
    setStatus(isMock ? "" : t("ssh_connecting"));
    fitAndResize(tr);
  }

  // input
  term.onData((data) => transportRef.current?.sendInput(data));

  // sizing
  function fitAndResize(tr) {
    try {
      fit.fit();
    } catch (_) {
      // hidden container — retry on next resize
    }
    tr?.resize?.(term.cols, term.rows);
  }
  const ro = new ResizeObserver(() => fitAndResize(transportRef.current));
  ro.observe(termHost);

  attach();

  // --- extra keys -------------------------------------------------------------
  let ctrlLatched = false;
  let altLatched = false;

  function renderKeys() {
    keysRow.replaceChildren();
    for (const rowKeys of keyRows) {
      const row = h("div", { class: "zt-extra-key-row" });
      for (const key of rowKeys) {
        const label = key === "CTRL" ? "Ctrl" : key === "ALT" ? "Alt" : key;
        const btn = h("button", {
          class: `zt-extra-key ${key === "CTRL" && ctrlLatched ? "is-latched" : ""} ${key === "ALT" && altLatched ? "is-latched" : ""}`,
          type: "button",
          text: label,
        });
        const send = () => {
          if (key === "CTRL") {
            ctrlLatched = !ctrlLatched;
            renderKeys();
            return;
          }
          if (key === "ALT") {
            altLatched = !altLatched;
            renderKeys();
            return;
          }
          const seq = keySequence(key, { ctrl: ctrlLatched, alt: altLatched });
          ctrlLatched = false;
          altLatched = false;
          if (seq != null) transportRef.current?.sendInput(seq);
          renderKeys();
        };
        btn.addEventListener("click", send);
        if (REPEATABLE.has(key)) {
          let timer = null;
          btn.addEventListener("pointerdown", () => {
            send();
            timer = setTimeout(() => {
              timer = setInterval(send, 90);
            }, 350);
          });
          const stop = () => {
            clearTimeout(timer);
            clearInterval(timer);
            timer = null;
          };
          btn.addEventListener("pointerup", stop);
          btn.addEventListener("pointerleave", stop);
          btn.addEventListener("pointercancel", stop);
        }
        row.append(btn);
      }
      keysRow.append(row);
    }
  }
  renderKeys();

  // The SSH strip names the host inside the page — the topbar stays clean.
  if (session.kind === "ssh" && host) {
    sshStrip.style.display = "";
    sshStrip.append(
      appIcon("ic_server", "zt-icon is-small"),
      h("span", { class: "zt-term-status-text zt-mono", text: sshEndpoint(host) }),
      session.connection ? h("span", { class: "zt-term-ssh-state", text: session.connection }) : null);
  }

  // appearance changes re-theme the live terminal
  const offAppearance = onAppearanceChange((next) => {
    term.options.fontSize = next.fontSize;
    term.options.fontFamily = next.fontFamily || "ui-monospace, SFMono-Regular, Menlo, Consolas, monospace";
    term.options.cursorBlink = next.cursorBlink;
    term.options.scrollback = next.scrollback;
    term.options.theme = xtermTheme(resolveColors(next.terminalScheme, pluginSchemes));
    fitAndResize(transportRef.current);
  });

  onPageLeave(() => {
    clearTimeout(reconnectTimer);
    ro.disconnect();
    offAppearance();
    transportRef.current?.close();
    wakeLock.release();
    term.dispose();
    lastTerm = null;
    lastTransport = null;
  });
}

export const terminalRoute = {
  title: () => t("terminal"),
  parent: (params) => fromPath(params.query?.from),
  render: terminalPage,
};
