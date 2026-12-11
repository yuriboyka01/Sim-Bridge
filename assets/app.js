// SimBridge frontend
"use strict";

let cfg = {};
const timeFormatter = new Intl.DateTimeFormat([], { hour: "2-digit", minute: "2-digit" });
function displayTime(timestamp) {
  const date = new Date(timestamp);
  return Number.isFinite(date.getTime()) ? timeFormatter.format(date) : "";
}

let dialVal = "";
let contactTarget = "dial";
let speakerOn = false;
let currentPendingUpi = "";
let selectedUpiApp = "gpay";
let allContacts = [];
let pinnedPayees = [];
let upiHistory = [];
let sheetBaseUri = "";
let sheetAmount = "";

let cachedSms = [];
let cachedCallLogs = [];
let cachedSims = [];
let selectedSimSlot = -1;
let smsFilter = "all";
let smsThreadNumber = "";
let missedOnly = false;
let currentCallState = "IDLE";
let currentCallerNum = "";
let stateEpoch = "";
let stateRevision = -1;

// Async Native Bridge dispatcher
const _pending = new Map();
let _reqSeq = 1;

window.__onNativeResult = function(reqId, result) {
  const entry = _pending.get(reqId);
  if (!entry) return;
  _pending.delete(reqId);
  clearTimeout(entry.timer);
  if (typeof result === "string") {
    try { result = JSON.parse(result); }
    catch (_) { result = { ok: false, error: "Invalid gateway response" }; }
  }
  entry.resolve(result || { ok: false, error: "Empty response" });
};

function api(method, path, payload) {
  return nativeRequest(reqId => Native.apiCallAsync(reqId, method, path, payload ? JSON.stringify(payload) : "{}"));
}

function nativeRequest(run, timeout = 6500) {
  return new Promise(resolve => {
    const reqId = "r" + (_reqSeq++);
    const timer = setTimeout(() => {
      if (_pending.has(reqId)) {
        _pending.delete(reqId);
        resolve({ ok: false, error: "Request timeout" });
      }
    }, timeout);
    _pending.set(reqId, { resolve, timer });
    try {
      run(reqId);
    } catch (e) {
      _pending.delete(reqId);
      clearTimeout(timer);
      resolve({ ok: false, error: "Bridge error" });
    }
  });
}

// Live event push from Java BridgeStore
window.onBridgeEvent = function(type, payloadStr) {
  let obj;
  try { obj = typeof payloadStr === "string" ? JSON.parse(payloadStr) : payloadStr; }
  catch (e) { return; }
  if (!obj) return;

  if (["call", "sms", "sms_status", "speaker"].includes(type) && Number.isSafeInteger(obj.revision)) {
    if (obj.sessionEpoch !== stateEpoch || obj.revision <= stateRevision) return;
    stateRevision = obj.revision;
  }

  if (type === "call") {
    renderCallBanner(obj.callState, obj.callerNumber);
  } else if (type === "sms") {
    cachedSms = [obj, ...cachedSms.filter(s => s.id !== obj.id)].slice(0, 100);
    renderSmsFiltered();
  } else if (type === "sms_status") {
    if (cachedSms.some(s => s.id === obj.id)) cachedSms = cachedSms.map(s => s.id === obj.id ? { ...s, ...obj } : s);
    renderSmsFiltered();
  } else if (type === "telemetry") {
    updateTelemetryBar(obj);
  } else if (type === "speaker") {
    updateSpeaker(!!obj.speakerOn);
  } else if (type === "link") {
    updateTransportBadge(obj.state);

  } else if (type === "log") {
    if (cfg.mode === "gateway") updateGatewayLogs();
  } else if (type === "gateway_status") {
    if (cfg.mode === "gateway") updateGatewayStatusUi();
  } else if (type === "pairing_status" && cfg.mode === "client") {
    refreshPairingUi();
  } else if (type === "state") {
    applyFullState(obj, false);
  }
};

const T9_MAP = {a:'2',b:'2',c:'2',d:'3',e:'3',f:'3',g:'4',h:'4',i:'4',j:'5',k:'5',l:'5',m:'6',n:'6',o:'6',p:'7',q:'7',r:'7',s:'7',t:'8',u:'8',v:'8',w:'9',x:'9',y:'9',z:'9'};
function toT9(str) {
  let out = "";
  for (const ch of (str || "").toLowerCase()) out += T9_MAP[ch] || "";
  return out;
}

function esc(s) {
  return String(s || "").replace(/[&<>"'\\]/g, c => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;", "'": "&#39;", "\\": "&#92;"
  }[c]));
}

function haptic(lvl) { try { Native.haptic(lvl || "light"); } catch (e) {} }

function toast(msg) {
  const t = document.getElementById("toast");
  t.textContent = msg;
  t.style.display = "block";
  clearTimeout(window._tt);
  window._tt = setTimeout(() => { t.style.display = "none"; }, 2600);
}

function gwAlias() { return cfg.gatewayAlias || "M02"; }
function clAlias() { return cfg.clientAlias || "F29"; }

// ---- CONFIG ----
function loadConfig() {
  try { cfg = JSON.parse(Native.getConfig()); }
  catch (e) { cfg = { mode: "client", gatewayIp: "", upiApp: "gpay" }; }

  document.getElementById("btnModeClient").textContent = clAlias();
  document.getElementById("btnModeGateway").textContent = gwAlias();
  document.getElementById("cfgIp").value = cfg.gatewayIp || "";
  document.getElementById("cfgGwAlias").value = gwAlias();
  document.getElementById("cfgClientAlias").value = clAlias();
  document.getElementById("cfgTransport").value = cfg.transportPref || "auto";
  selectedSimSlot = typeof cfg.defaultSimSlot === "number" ? cfg.defaultSimSlot : -1;

  selectedUpiApp = cfg.upiApp || "gpay";
  highlightUpiChip(selectedUpiApp);

  document.getElementById("autoPushSwitch").classList.toggle("on", cfg.autoPushUpi !== false);
  document.getElementById("autoCopyOtpSwitch").classList.toggle("on", cfg.autoCopyOtp === true);
  document.getElementById("autoBootGwSwitch").classList.toggle("on", cfg.autoBootGateway !== false);
  document.getElementById("autoBootClientSwitch").classList.toggle("on", !!cfg.autoBootClient);
  document.getElementById("confirmCallSwitch").classList.toggle("on", !!cfg.confirmBeforeCall);
  document.getElementById("clientDevName").textContent = cfg.deviceName || "";

  updatePairingPill();

  applyModeUi(cfg.mode || "client");
  updateGatewayStatusUi();
  updateClientSyncBtn();
  updateClientPermPills();
  refreshBtDevices();
  loadContactsCache();
  loadPinnedPayees();
  loadUpiHistory();
  setupDelegatedListeners();
  if (cfg.pendingUpiUri) onIncomingUpi(cfg.pendingUpiUri, true);
}

function setupDelegatedListeners() {
  document.getElementById("pinnedPayeesList").addEventListener("click", e => {
    const del = e.target.closest("[data-del-payee]");
    if (del) {
      e.stopPropagation();
      removePinnedPayee(Number(del.dataset.delPayee));
      return;
    }
    const chip = e.target.closest("[data-open-payee]");
    if (chip) openPinnedPayee(Number(chip.dataset.openPayee));
  });

  document.getElementById("t9Tray").addEventListener("click", e => {
    const row = e.target.closest("[data-dial]");
    if (row) dialNumber(row.dataset.dial);
  });

  document.getElementById("callLogsList").addEventListener("click", e => {
    const row = e.target.closest("[data-dial]");
    if (!row) return;
    const num = row.dataset.dial;
    dialNumber(num);
  });

  document.getElementById("smsList").addEventListener("click", e => {
    const otp = e.target.closest("[data-copy-otp]");
    if (otp) {
      haptic("medium");
      Native.copyText(otp.dataset.copyOtp);
      return;
    }
    const address = e.target.closest("[data-sms-thread]");
    if (address) setSmsThread(address.dataset.smsThread);
  });

  document.getElementById("upiHistoryList").addEventListener("click", e => {
    const row = e.target.closest("[data-replay-uri]");
    if (row) onIncomingUpi(row.dataset.replayUri);
  });
}

function loadContactsCache() {
  try {
    const raw = JSON.parse(Native.getContactsJson());
    allContacts = raw.map(c => ({ n: c.n, p: c.p, t9: toT9(c.n) }));
  } catch (e) { allContacts = []; }
}

function loadPinnedPayees() {
  try { pinnedPayees = JSON.parse(Native.getPinnedPayees()) || []; } catch (e) { pinnedPayees = []; }
  renderPinnedPayees();
}

function renderPinnedPayees() {
  const box = document.getElementById("pinnedPayeesList");
  if (!pinnedPayees.length) {
    box.innerHTML = '<div style="font-size:12px;color:var(--dim);">Pin frequent UPI IDs below for 1-tap pay.</div>';
    return;
  }
  box.innerHTML = pinnedPayees.map((p, idx) =>
    `<div class="payee-chip" data-open-payee="${idx}">
      <span>${esc(p.name)}</span>
      <span class="payee-del" data-del-payee="${idx}">&times;</span>
    </div>`
  ).join("");
}

function pinCurrentPayee() {
  haptic("medium");
  const vpa = document.getElementById("upiVpa").value.trim();
  const name = document.getElementById("upiName").value.trim() || vpa.split("@")[0] || "Payee";
  if (!vpa || !vpa.includes("@")) return toast("Enter a valid UPI ID (name@bank) to pin");
  pinnedPayees = pinnedPayees.filter(p => p.vpa !== vpa);
  pinnedPayees.unshift({ name, vpa });
  if (pinnedPayees.length > 10) pinnedPayees.pop();
  Native.savePinnedPayees(JSON.stringify(pinnedPayees));
  renderPinnedPayees();
  toast("Pinned " + name);
}

function removePinnedPayee(idx) {
  haptic("light");
  pinnedPayees.splice(idx, 1);
  Native.savePinnedPayees(JSON.stringify(pinnedPayees));
  renderPinnedPayees();
}

function openPinnedPayee(idx) {
  haptic("medium");
  const p = pinnedPayees[idx];
  if (!p) return;
  const uri = "upi://pay?pa=" + encodeURIComponent(p.vpa) + "&pn=" + encodeURIComponent(p.name) + "&cu=INR";
  openQrSheet(uri, p.name);
}

function loadUpiHistory() {
  try { upiHistory = JSON.parse(Native.getUpiHistory()) || []; } catch (e) { upiHistory = []; }
  renderUpiHistory();
}

function recordUpiHistory(uri, pn, am) {
  upiHistory.unshift({ uri, pn: pn || "UPI Payee", am: am || "", ts: Date.now() });
  if (upiHistory.length > 20) upiHistory.length = 20;
  try { Native.saveUpiHistory(JSON.stringify(upiHistory)); } catch (e) {}
  renderUpiHistory();
}

function renderUpiHistory() {
  const box = document.getElementById("upiHistoryList");
  if (!upiHistory.length) {
    box.innerHTML = '<div style="font-size:12px;color:var(--dim);">No relays yet.</div>';
    return;
  }
  box.innerHTML = upiHistory.slice(0, 8).map(h => {
    const t = displayTime(h.ts);
    return `<div class="item" data-replay-uri="${esc(h.uri)}">
      <div style="min-width:0;">
        <div style="font-size:13px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${esc(h.pn)}</div>
        <div class="mono" style="font-size:11px;color:var(--muted);">${t}${h.am ? " &middot; ₹" + esc(h.am) : ""}</div>
      </div>
      <span class="pill ok">Pay</span>
    </div>`;
  }).join("");
}

function setMode(mode) { haptic("light"); cfg.mode = mode; saveAllConfig(); applyModeUi(mode); }

function applyModeUi(mode) {
  const isClient = mode !== "gateway";
  document.getElementById("btnModeClient").classList.toggle("active", isClient);
  document.getElementById("btnModeGateway").classList.toggle("active", !isClient);
  document.getElementById("clientView").classList.toggle("hidden", !isClient);
  document.getElementById("clientNav").classList.toggle("hidden", !isClient);
  document.getElementById("gatewayView").classList.toggle("hidden", isClient);
  if (!isClient) {
    document.getElementById("callBanner").classList.remove("show");
    document.getElementById("telemetryBar").textContent = "Gateway Mode • HTTPS + SSE :8765";
    updateGatewayStatusUi();
  }
}

function showTab(name) {
  haptic("light");
  ["Calls", "Sms", "Upi", "Setup"].forEach(t => {
    document.getElementById("tab" + t).classList.toggle("hidden", t !== name);
    document.getElementById("nav" + t).classList.toggle("active", t === name);
  });
}

function setCallSub(sub) {
  haptic("light");
  document.getElementById("subKeypad").classList.toggle("active", sub === "Keypad");
  document.getElementById("subRecents").classList.toggle("active", sub === "Recents");
  document.getElementById("viewKeypad").classList.toggle("hidden", sub !== "Keypad");
  document.getElementById("viewRecents").classList.toggle("hidden", sub !== "Recents");
}

function setSmsThread(number) {
  smsThreadNumber = number;
  document.getElementById("smsThread").classList.toggle("hidden", !number);
  document.getElementById("smsThreadNumber").textContent = number;
  document.getElementById("smsFilters").classList.toggle("hidden", !!number);
  renderSmsFiltered();
}

function smsAddressKey(address) {
  return String(address || "").trim().replace(/[\s().-]/g, "");
}

function openSmsCompose(number) {
  haptic("light");
  const recipient = document.getElementById("smsTo");
  const message = document.getElementById("smsBody");
  document.getElementById("composeBox").classList.remove("hidden");
  if (document.getElementById("btnSendSms").disabled) return;
  if (message.value.trim() && smsAddressKey(recipient.value) !== smsAddressKey(number)) {
    message.focus();
    toast("Finish or clear your current draft first");
    return;
  }
  recipient.value = number;
  (number ? message : recipient).focus();
}

function composeNewSms() {
  if (smsThreadNumber) setSmsThread("");
  openSmsCompose("");
}

function replySms() { openSmsCompose(smsThreadNumber); }
function closeSmsThread() { setSmsThread(""); }
function closeSmsCompose() { document.getElementById("composeBox").classList.add("hidden"); }

function pickUpiApp(app) { haptic("light"); selectedUpiApp = app; highlightUpiChip(app); saveAllConfig(); }
function highlightUpiChip(app) {
  ["gpay", "phonepe", "paytm", "bhim", "cred", "amazon", "whatsapp", "any"].forEach(a => {
    const el = document.getElementById("chip_" + a);
    if (el) el.classList.toggle("active", a === app);
  });
}

function toggleAutoPush() {
  haptic("light");
  cfg.autoPushUpi = !(cfg.autoPushUpi !== false);
  document.getElementById("autoPushSwitch").classList.toggle("on", cfg.autoPushUpi);
  saveAllConfig();
  toast(cfg.autoPushUpi ? "Auto-Push UPI: ON" : "Auto-Push UPI: OFF");
}

function toggleAutoCopyOtp() {
  haptic("light");
  cfg.autoCopyOtp = cfg.autoCopyOtp !== true;
  document.getElementById("autoCopyOtpSwitch").classList.toggle("on", cfg.autoCopyOtp);
  saveAllConfig();
  toast(cfg.autoCopyOtp ? "Auto-Copy OTP: ON" : "Auto-Copy OTP: OFF");
}

function toggleAutoBootGateway() {
  haptic("light");
  cfg.autoBootGateway = !(cfg.autoBootGateway !== false);
  document.getElementById("autoBootGwSwitch").classList.toggle("on", cfg.autoBootGateway);
  saveAllConfig();
  toast(cfg.autoBootGateway ? "Auto-Start on Boot: ON" : "Auto-Start on Boot: OFF");
}

function toggleAutoBootClient() {
  haptic("light");
  cfg.autoBootClient = !cfg.autoBootClient;
  document.getElementById("autoBootClientSwitch").classList.toggle("on", !!cfg.autoBootClient);
  saveExtConfig();
  toast(cfg.autoBootClient ? "Client Auto-Boot: ON" : "Client Auto-Boot: OFF");
}

function toggleConfirmCall() {
  haptic("light");
  cfg.confirmBeforeCall = !cfg.confirmBeforeCall;
  document.getElementById("confirmCallSwitch").classList.toggle("on", !!cfg.confirmBeforeCall);
  saveExtConfig();
}

function saveAllConfig() {
  const ip = document.getElementById("cfgIp").value.trim();
  Native.saveConfig(cfg.mode, ip, selectedUpiApp, cfg.autoPushUpi !== false, cfg.autoCopyOtp === true, cfg.autoBootGateway !== false);
}

function saveExtConfig() {
  const ga = document.getElementById("cfgGwAlias").value.trim() || "M02";
  const ca = document.getElementById("cfgClientAlias").value.trim() || "F29";
  const tp = document.getElementById("cfgTransport").value || "auto";
  const bt = document.getElementById("cfgBtMac").value || "";
  cfg.gatewayAlias = ga;
  cfg.clientAlias = ca;
  document.getElementById("btnModeClient").textContent = ca;
  document.getElementById("btnModeGateway").textContent = ga;
  try {
    Native.saveConfigExt(ga, ca, tp, bt, selectedSimSlot, !!cfg.autoBootClient, !!cfg.confirmBeforeCall);
  } catch (e) {}
}

async function autoDetectIp() {
  haptic("medium");
  toast("Scanning for " + gwAlias() + "...");
  const result = await nativeRequest(reqId => Native.detectGatewayAsync(reqId), 20000);
  if (!result.ok || !result.ip) return toast(result.error || "Paired gateway not found");
  document.getElementById("cfgIp").value = result.ip;
  toast("Found paired gateway at " + result.ip);
  pollState(false);
}

function updatePairingPill() {
  const pill = document.getElementById("pairingStatusPill");
  pill.textContent = cfg.pairingPending ? "Activation pending" : (cfg.hasPairingSecret ? "Paired" : "Unpaired");
  pill.className = cfg.hasPairingSecret && !cfg.pairingPending ? "pill ok" : "pill warn";
  document.getElementById("discardPairing").classList.toggle("hidden", !cfg.pairingPending);
}

async function discardPendingPairing() {
  if (!confirm("Discard pending pairing? If the gateway already switched keys, scan a fresh QR to reconnect.")) return;
  const result = await nativeRequest(reqId => Native.discardEnrollmentAsync(reqId), 10000);
  if (result.ok) refreshPairingUi();
  else toast(result.error || "Could not discard pending pairing");
}

function refreshPairingUi() {
  cfg = JSON.parse(Native.getConfig());
  document.getElementById("cfgIp").value = cfg.gatewayIp || "";
  updatePairingPill();
}

async function pairAndConnect(ip, pin, token) {
  haptic("medium");
  const result = await nativeRequest(reqId => Native.enrollGatewayAsync(reqId, ip, pin, token), 20000);
  refreshPairingUi();
  if ((result.ok || cfg.pairingPending) && !cfg.clientRunning) {
    Native.startClientSync();
    cfg.clientRunning = true;
    updateClientSyncBtn();
  }
  if (result.ok) pollState(true);
  else toast(result.error || "Pairing failed");
}

function updateClientSyncBtn() {
  const b = document.getElementById("btnClientSync");
  b.textContent = cfg.clientRunning ? "Stop Live Link" : "Start Live Link";
  b.className = cfg.clientRunning ? "btn btn-red btn-sm" : "btn btn-sm";
}

function toggleClientSync() {
  haptic("medium");
  saveAllConfig();
  if (cfg.clientRunning) { Native.stopClientSync(); cfg.clientRunning = false; toast("Live link paused"); }
  else { Native.startClientSync(); cfg.clientRunning = true; toast("Real-time call & OTP alerts active"); }
  updateClientSyncBtn();
}

function refreshBtDevices() {
  const sel = document.getElementById("cfgBtMac");
  try {
    const devs = JSON.parse(Native.getPairedBluetoothDevices());
    const cur = cfg.bluetoothMac || sel.value || "";
    sel.innerHTML = '<option value="">Select paired Gateway Bluetooth...</option>' +
      devs.map(d => `<option value="${esc(d.address)}"${d.address === cur ? " selected" : ""}>${esc(d.name || d.address)} (${esc(d.address)})</option>`).join("");
  } catch (e) {}
}

function updateClientPermPills() {
  setPermPill("pClientCam", "Camera", cfg.cameraGranted);
  setPermPill("pClientBt", "Bluetooth", cfg.btGranted);
  let battOpt = true;
  try { battOpt = Native.isBatteryOptimized(); } catch (e) {}
  setPermPill("pClientBatt", "Battery", !battOpt);
}

async function findM02(stop) {
  haptic("heavy");
  const r = await api("POST", "/api/device/find", { stop: !!stop });
  toast(r.ok ? (stop ? "Alarm stopped" : "Ringing " + gwAlias() + " at max volume!") : ("Error: " + r.error));
}

async function setCallForward(enable) {
  haptic("medium");
  const num = document.getElementById("fwdNumber").value.trim();
  if (enable && !num) return toast("Enter your main phone number first");
  const r = await api("POST", "/api/call/forward", { enable, number: num });
  toast(r.ok ? ("Forwarding request submitted on " + gwAlias() + ". Check the carrier result there.") : ("Error: " + r.error));
}

// ---- GATEWAY UI + PAIRING QR ----
function updateGatewayStatusUi() {
  try { cfg = JSON.parse(Native.getConfig()); } catch (e) {}
  const running = !!cfg.gatewayRunning;
  const ready = !!cfg.gatewayReady;
  const ip = cfg.localIp || "No Wi-Fi/Hotspot";
  document.getElementById("gwLocalIp").textContent = ip + ":8765";
  const pill = document.getElementById("gwStatusPill");
  pill.textContent = ready ? "Live" : (cfg.gatewayError || (running ? "Starting" : "Stopped"));
  pill.className = ready ? "pill ok" : "pill warn";
  const btn = document.getElementById("btnGwToggle");
  btn.textContent = running ? "Stop Gateway Server" : "Start Gateway Server";
  btn.className = running ? "btn btn-red" : "btn btn-green";
  if (cfg.mode === "gateway") document.getElementById("statusDot").classList.toggle("on", ready);
  setPermPill("pSms", "SMS", cfg.smsGranted);
  setPermPill("pPhone", "Phone", cfg.phoneGranted);
  setPermPill("pOverlay", "Overlay", cfg.overlayGranted);
  setPermPill("pGwBt", "Bluetooth", cfg.btGranted);

  updateGatewayLogs();
}

function updateGatewayLogs() {
  try {
    const logs = JSON.parse(Native.getGatewayLogs());
    document.getElementById("gwLogs").textContent = logs.length ? logs.join("\n") : "Waiting for Client...";
  } catch (e) {}
}

function renderGatewayPairingQr(retried) {
  let uri = Native.newEnrollment();
  if (!uri || uri.startsWith("ERR:")) {
    if (!retried) {
      Native.startGateway();
      setTimeout(() => {
        updateGatewayStatusUi();
        renderGatewayPairingQr(true);
      }, 800);
      return;
    }
    const err = uri && uri.startsWith("ERR:") ? uri.slice(4) : "Start the gateway on Wi-Fi or Hotspot first";
    return toast(err);
  }
  document.getElementById("gwPairingText").textContent = "Scan within two minutes. Each code pairs once.";
  const box = document.getElementById("gwPairingQr");
  try {
    box.innerHTML = makeQrSvg(uri, 148);
  } catch (e) {
    box.textContent = uri;
  }
}

function setPermPill(id, label, ok) {
  const el = document.getElementById(id);
  if (!el) return;
  el.textContent = label + (ok ? " ✓" : " · Missing");
  el.className = ok ? "pill ok" : "pill warn";
}

function toggleGateway() {
  haptic("medium");
  saveAllConfig();
  if (cfg.gatewayRunning) { Native.stopGateway(); toast("Gateway stopped"); }
  else { Native.startGateway(); toast("Starting gateway"); }
  setTimeout(updateGatewayStatusUi, 350);
}

// ---- DIALER + T9 SEARCH + DUAL SIM ----
function renderSimBars() {
  const dialBar = document.getElementById("simBarDial");
  const smsBar = document.getElementById("simBarSms");
  if (cachedSims.length <= 1 && selectedSimSlot === -1) {
    dialBar.classList.add("hidden");
    smsBar.classList.add("hidden");
    return;
  }
  const auto = `<button class="sim-pill${selectedSimSlot === -1 ? " active" : ""}" data-sim-slot="-1">Default</button>`;
  const missing = selectedSimSlot >= 0 && !cachedSims.some(sim => sim.slotIndex === selectedSimSlot)
    ? `<span class="sim-pill">SIM ${selectedSimSlot + 1} unavailable</span>` : "";
  const html = auto + missing + cachedSims.map(s =>
    `<button class="sim-pill${selectedSimSlot === s.slotIndex ? " active" : ""}" data-sim-slot="${Number(s.slotIndex)}">SIM ${Number(s.slotIndex) + 1} • ${esc(s.carrierName || s.displayName || "SIM")}</button>`
  ).join("");
  dialBar.innerHTML = html;
  smsBar.innerHTML = html;
  dialBar.classList.remove("hidden");
  smsBar.classList.remove("hidden");
}

function selectSimSlot(slot) {
  haptic("light");
  selectedSimSlot = selectedSimSlot === slot ? -1 : slot;
  saveExtConfig();
  renderSimBars();
}

function syncDialUi() {
  document.getElementById("dialDisplay").textContent = dialVal;
  document.getElementById("delBtn").classList.toggle("hidden", !dialVal.length);
  renderT9Matches();
}

function renderT9Matches() {
  const tray = document.getElementById("t9Tray");
  const q = dialVal.replace(/[^0-9]/g, "");
  if (q.length < 2 || !allContacts.length) {
    tray.classList.add("hidden");
    tray.innerHTML = "";
    return;
  }
  const matches = [];
  for (const contact of allContacts) {
    if (contact.p.includes(q) || contact.t9.includes(q)) matches.push(contact);
    if (matches.length === 3) break;
  }
  if (!matches.length) {
    tray.classList.add("hidden");
    tray.innerHTML = "";
    return;
  }
  tray.classList.remove("hidden");
  tray.innerHTML = matches.map(m =>
    `<div class="t9-row" data-dial="${esc(m.p)}">
      <div style="min-width:0;">
        <div style="font-size:13px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${esc(m.n)}</div>
        <div class="mono" style="font-size:11px;color:var(--muted);">${esc(m.p)}</div>
      </div>
      <span class="pill ok">Call</span>
    </div>`
  ).join("");
}

function addDigit(d) { haptic("light"); dialVal += d; syncDialUi(); }
function delDigit() { haptic("light"); dialVal = dialVal.slice(0, -1); syncDialUi(); }
function clearDial() { haptic("medium"); dialVal = ""; syncDialUi(); }
function pickContact() { haptic("light"); contactTarget = "dial"; Native.pickContact(); }
function pickContactForSms() { haptic("light"); contactTarget = "sms"; Native.pickContact(); }
window.onContactPicked = function(name, num) {
  const clean = (num || "").replace(/[^0-9+*#]/g, "");
  if (contactTarget === "sms") document.getElementById("smsTo").value = clean;
  else { dialVal = clean; syncDialUi(); }
  toast(name || clean);
};

async function dialNumber(num) {
  if (!num || (cfg.confirmBeforeCall && !confirm("Call " + num + " via " + gwAlias() + "?"))) return;
  haptic("heavy");
  const r = await api("POST", "/api/call/dial", { number: num, simSlot: selectedSimSlot });
  toast(r.ok ? ("Dialing " + num + " on " + gwAlias()) : ("Error: " + r.error));
}
function dialNow() { if (!dialVal.trim()) return toast("Enter a number"); dialNumber(dialVal.trim()); }
async function answerCall() { haptic("medium"); const r = await api("POST", "/api/call/answer", {}); toast(r.ok ? "Answered on " + gwAlias() : ("Error: " + r.error)); }
async function endCall() { haptic("medium"); const r = await api("POST", "/api/call/end", {}); toast(r.ok ? "Call ended" : ("Error: " + r.error)); }
async function rejectWithSms(text) {
  haptic("medium");
  const r = await api("POST", "/api/call/reject_sms", { body: text });
  toast(r.ok ? "Rejected + SMS sent" : ("Error: " + r.error));
}
function updateSpeaker(on) {
  speakerOn = on;
  const button = document.getElementById("btnSpeaker");
  button.classList.toggle("active", on);
  button.setAttribute("aria-pressed", String(on));
  button.textContent = on ? "Speaker on" : "Speaker off";
}

async function toggleSpeaker() {
  haptic("light");
  const button = document.getElementById("btnSpeaker");
  if (button.disabled) return;
  button.disabled = true;
  const r = await api("POST", "/api/call/speaker", { on: !speakerOn });
  button.disabled = false;
  if (r.ok && typeof r.speakerOn === "boolean") updateSpeaker(r.speakerOn);
  toast(r.ok ? (gwAlias() + " Speaker " + (speakerOn ? "ON" : "OFF")) : ("Error: " + r.error));
}

async function sendSms() {
  const button = document.getElementById("btnSendSms");
  if (button.disabled) return;
  haptic("medium");
  const recipient = document.getElementById("smsTo");
  const message = document.getElementById("smsBody");
  const draft = message.value;
  const to = smsAddressKey(recipient.value);
  const body = draft.trim();
  if (!/^\+?\d+$/.test(to)) return toast("Enter a phone number");
  if (!body) return toast("Enter a message");
  button.disabled = true;
  const r = await api("POST", "/api/sms/send", { to, body, simSlot: selectedSimSlot });
  button.disabled = false;
  if (r.ok) {
    if (smsAddressKey(recipient.value) === to && message.value === draft) {
      message.value = "";
      closeSmsCompose();
    }
    toast("SMS submitted to gateway");
  } else if (r.uncertain || r.error === "Request timeout") {
    toast("SMS status unknown. Sync messages before sending again.");
  } else {
    toast("SMS error: " + r.error);
  }
}

// ---- UPI + IN-APP QR SCANNER + STATIC QR SHEET ----
function setUpiAmountParam(uri, amount) {
  const u = new URL(uri);
  if (u.protocol.toLowerCase() !== "upi:" || u.hostname.toLowerCase() !== "pay") return "";
  u.searchParams.set("am", amount);
  return "upi://pay" + u.search;
}

window.onIncomingUpi = async function(uri, requireApproval = false) {
  haptic("medium");
  if (requireApproval && cfg.mode === "gateway") {
    toast("Switch to client mode before opening payment links");
    return;
  }
  let pn, pa, am;
  try {
    const u = new URL(uri);
    if (u.protocol !== "upi:" || u.host.toLowerCase() !== "pay" || u.pathname || u.hash || u.username || u.password) {
      return toast("Invalid UPI payment link");
    }
    const params = new URLSearchParams();
    for (const [key, value] of u.searchParams) {
      const normalized = key.toLowerCase();
      if (params.has(normalized)) return toast("Duplicate UPI payment field");
      params.set(normalized, value);
    }
    pa = params.get("pa") || "";
    const displayName = params.get("pn");
    pn = displayName && displayName !== pa ? `${displayName} (${pa})` : pa;
    am = params.get("am") || "";
    const currency = params.get("cu");
    if (!/^[a-zA-Z0-9._+-]{1,100}@[a-zA-Z0-9.-]{1,64}$/.test(pa) ||
        (am && !/^\d{1,9}(?:\.\d{1,2})?$/.test(am)) || (currency !== null && currency !== "INR")) {
      return toast("Invalid UPI payee, amount, or currency");
    }
    uri = "upi://pay?" + params.toString();
  } catch (e) { return toast("Invalid UPI payment link"); }

  currentPendingUpi = uri;
  showTab("Upi");

  if (!am || Number(am) === 0) {
    openQrSheet(uri, pn);
    return;
  }

  document.getElementById("pendingUpiBox").classList.remove("hidden");
  document.getElementById("pendingUpiRaw").textContent = uri;
  document.getElementById("pendingUpiMeta").textContent = pn + " · ₹" + am;

  if (!requireApproval && cfg.autoPushUpi !== false) {
    const r = await api("POST", "/api/upi/pay", { uri, app: selectedUpiApp });
    if (r.ok) {
      toast("Auto-pushed ₹" + am + " to " + gwAlias() + " · Enter PIN");
      recordUpiHistory(uri, pn, am);
      clearPendingUpi();
    } else toast("Auto-push failed: " + r.error);
  } else toast("Review the payment before pushing to the gateway");
};

function openQrSheet(uri, payeeName) {
  sheetBaseUri = uri;
  sheetAmount = "";
  document.getElementById("sheetPayee").textContent = payeeName || "UPI Merchant";
  document.getElementById("sheetAmt").textContent = "₹0";
  document.getElementById("qrSheet").classList.remove("hidden");
}

function closeQrSheet() {
  haptic("light");
  document.getElementById("qrSheet").classList.add("hidden");
  clearPendingUpi();
}

function sheetKey(k) {
  haptic("light");
  if (k === "del") sheetAmount = sheetAmount.slice(0, -1);
  else if (k === ".") { if (!sheetAmount.includes(".")) sheetAmount += sheetAmount ? "." : "0."; }
  else if (sheetAmount.length < 9) sheetAmount += k;
  document.getElementById("sheetAmt").textContent = "₹" + (sheetAmount || "0");
}

async function confirmQrSheetPush() {
  haptic("heavy");
  if (!(Number(sheetAmount) > 0)) return toast("Enter an amount above zero");
  const finalUri = setUpiAmountParam(sheetBaseUri, sheetAmount);
  const r = await api("POST", "/api/upi/pay", { uri: finalUri, app: selectedUpiApp });
  if (r.ok) {
    const pn = document.getElementById("sheetPayee").textContent;
    recordUpiHistory(finalUri, pn, sheetAmount);
    toast("Pushed" + (sheetAmount ? (" ₹" + sheetAmount) : "") + " to " + gwAlias() + " · Enter PIN");
    closeQrSheet();
  } else toast("Relay failed: " + r.error);
}

async function pushPendingUpi() {
  haptic("heavy");
  if (!currentPendingUpi) return;
  const uri = currentPendingUpi;
  const payee = document.getElementById("pendingUpiMeta").textContent;
  const r = await api("POST", "/api/upi/pay", { uri, app: selectedUpiApp });
  if (r.ok) {
    recordUpiHistory(uri, payee, "");
    toast("Opened on " + gwAlias() + " • Enter PIN");
    if (currentPendingUpi === uri) clearPendingUpi();
  } else toast("Relay failed: " + r.error);
}

function clearPendingUpi() {
  currentPendingUpi = "";
  Native.clearPendingUpi();
  document.getElementById("pendingUpiBox").classList.add("hidden");
}

async function pushManualUpi() {
  haptic("heavy");
  const raw = document.getElementById("upiVpa").value.trim();
  if (!raw) return toast("Enter UPI ID or link");
  let uri = raw;
  const am = document.getElementById("upiAmount").value.trim();
  const pn = document.getElementById("upiName").value.trim() || raw;
  if (!raw.toLowerCase().startsWith("upi://")) {
    uri = "upi://pay?pa=" + encodeURIComponent(raw) + "&pn=" + encodeURIComponent(pn) + "&cu=INR";
    if (am) uri += "&am=" + encodeURIComponent(am);
  }
  const r = await api("POST", "/api/upi/pay", { uri, app: selectedUpiApp });
  if (r.ok) {
    recordUpiHistory(uri, pn, am);
    toast("Opened on " + gwAlias() + " • Enter PIN");
  } else toast("Error: " + r.error);
}

// ---- IN-APP LIVE QR SCANNER + SHARE IMAGE ----
let _scanStream = null;
let _scanRaf = null;
let scanGeneration = 0;
let lastScanAt = -Infinity;
let _scanPurpose = "upi";

async function openQrScanner(purpose) {
  haptic("medium");
  closeQrScanner();
  const generation = scanGeneration;
  _scanPurpose = purpose || "upi";
  document.getElementById("scannerTitle").textContent = _scanPurpose === "pair" ? "Scan Pairing QR" : "Scan UPI QR";
  document.getElementById("qrScannerModal").classList.remove("hidden");

  try {
    const stream = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: { ideal: "environment" } }
    });
    const video = document.getElementById("qrVideo");
    if (generation !== scanGeneration) { stream.getTracks().forEach(track => track.stop()); return; }
    _scanStream = stream;
    video.srcObject = stream;
    await video.play();
    if (generation === scanGeneration) scanLoop();
  } catch (e) {
    if (generation !== scanGeneration) return;
    closeQrScanner();
    toast("Grant Camera permission in Setup to scan QRs");
  }
}

function closeQrScanner() {
  scanGeneration++;
  lastScanAt = -Infinity;
  document.getElementById("qrVideo").srcObject = null;
  if (_scanRaf) { cancelAnimationFrame(_scanRaf); _scanRaf = null; }
  if (_scanStream) {
    _scanStream.getTracks().forEach(t => t.stop());
    _scanStream = null;
  }
  document.getElementById("qrScannerModal").classList.add("hidden");
}

function scanLoop() {
  const video = document.getElementById("qrVideo");
  const canvas = document.getElementById("qrCanvas");
  if (!_scanStream) return;
  const now = performance.now();
  if (now - lastScanAt >= 100 && video.readyState === video.HAVE_ENOUGH_DATA && video.videoWidth && video.videoHeight && typeof jsQR === "function") {
    lastScanAt = now;
    const scale = Math.min(1, 960 / Math.max(video.videoWidth, video.videoHeight));
    const width = Math.max(1, Math.round(video.videoWidth * scale));
    const height = Math.max(1, Math.round(video.videoHeight * scale));
    if (canvas.width !== width) canvas.width = width;
    if (canvas.height !== height) canvas.height = height;
    const ctx = canvas.getContext("2d");
    ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
    const imgData = ctx.getImageData(0, 0, canvas.width, canvas.height);
    const code = jsQR(imgData.data, imgData.width, imgData.height, { inversionAttempts: "dontInvert" });
    if (code && code.data) {
      closeQrScanner();
      handleScannedQr(code.data, _scanPurpose);
      return;
    }
  }
  _scanRaf = requestAnimationFrame(scanLoop);
}

window.onIncomingQrImage = function(dataUrl) {
  const img = new Image();
  img.onload = () => {
    const canvas = document.getElementById("qrCanvas");
    canvas.width = img.width;
    canvas.height = img.height;
    const ctx = canvas.getContext("2d");
    ctx.drawImage(img, 0, 0);
    const imgData = ctx.getImageData(0, 0, canvas.width, canvas.height);
    if (typeof jsQR === "function") {
      const code = jsQR(imgData.data, imgData.width, imgData.height);
      if (code && code.data) handleScannedQr(code.data, "import");
      else toast("No QR code found in shared image");
    }
  };
  img.src = dataUrl;
};

function handleScannedQr(text, purpose) {
  if (purpose === "pair" && text.startsWith("simbridge://join?")) {
    try {
      const u = new URL(text.replace("simbridge://join", "https://pair.local/"));
      const ip = u.searchParams.get("ip") || "";
      const pin = u.searchParams.get("t") || "";
      const key = u.searchParams.get("k") || "";
      if (!/^[A-Za-z0-9_-]{43}$/.test(key) || !/^[A-Za-z0-9_-]{22}$/.test(pin) || !/^[0-9.]{7,15}$/.test(ip)) return toast("Generate a fresh gateway QR");
      showTab("Setup");
      pairAndConnect(ip, key, pin);
    } catch (e) { toast("Invalid pairing QR"); }
  } else if (purpose !== "pair" && text.toLowerCase().startsWith("upi://")) {
    onIncomingUpi(text, purpose === "import");
  } else {
    toast(purpose === "pair" ? "Scan a gateway pairing QR" : "Scan a UPI payment QR");
  }
}

// ---- STATE & RENDERING ----
function signalBars(lvl) {
  if (lvl < 0) return "";
  return ["▁", "▂", "▄", "▆", "█"].slice(0, Math.max(1, Math.min(4, lvl))).join("");
}

function updateTelemetryBar(t) {
  const op = t.operator || "";
  const bars = signalBars(typeof t.signalLevel === "number" ? t.signalLevel : -1);
  const batt = typeof t.battery === "number" && t.battery >= 0 ? (t.battery + "%" + (t.charging ? "⚡" : "")) : "";
  document.getElementById("telemetryBar").textContent = [op, bars, batt].filter(Boolean).join(" • ") || "Connected";
}

function updateTransportBadge(state) {
  const b = document.getElementById("transportBadge");
  if (!state || state === "OFFLINE") { b.classList.add("hidden"); return; }
  b.classList.remove("hidden", "wifi", "bt");
  if (state === "WIFI_SSE") { b.textContent = "Wi-Fi SSE"; b.classList.add("wifi"); }
  else if (state === "BT_RFCOMM") { b.textContent = "Bluetooth"; b.classList.add("bt"); }
  else { b.textContent = "Reconnecting"; }
}

async function pollState(showToast) {
  if (cfg.mode === "gateway") { updateGatewayStatusUi(); return; }
  const r = await api("GET", "/api/state");
  applyFullState(r, showToast);
}

function applyFullState(r, showToast) {
  const ok = !!(r && r.ok);
  if (ok && Number.isSafeInteger(r.revision)) {
    if (r.sessionEpoch === stateEpoch && r.revision < stateRevision) return;
    stateEpoch = r.sessionEpoch;
    stateRevision = r.revision;
  }
  document.getElementById("statusDot").classList.toggle("on", ok);
  const st = document.getElementById("connStatusText");
  const tb = document.getElementById("telemetryBar");
  if (ok) {
    if (r.telemetry) updateTelemetryBar(r.telemetry);
    st.textContent = "Connected • " + (r.device || gwAlias());
    st.style.color = "#34D399";
    if (showToast) toast("Synced with " + (r.device || gwAlias()));
    if (typeof r.speakerOn === "boolean") updateSpeaker(r.speakerOn);
    if (Array.isArray(r.sims)) { cachedSims = r.sims; renderSimBars(); }
    renderCallBanner(r.callState, r.callerNumber);
    cachedSms = r.sms || [];
    cachedCallLogs = r.callLogs || [];
    renderSmsFiltered();
    renderCallLogsFiltered();
  } else {
    tb.textContent = "Offline • Link " + gwAlias() + " in Setup";
    st.textContent = "Offline • " + ((r && r.error) || "Check Gateway");
    st.style.color = "#FB7185";
    if (showToast) toast("Offline: " + ((r && r.error) || "Check pairing in Setup"));
  }
}

function renderCallBanner(state, num) {
  currentCallState = state || "IDLE";
  currentCallerNum = num || "";
  const b = document.getElementById("callBanner");
  if (state === "RINGING" || state === "OFFHOOK") {
    b.classList.add("show");
    b.classList.toggle("ringing", state === "RINGING");
    document.getElementById("callBannerState").textContent = state === "RINGING" ? "INCOMING CALL" : "ACTIVE CALL";
    document.getElementById("callBannerNum").textContent = num || "Unknown";
    document.getElementById("btnAnswer").classList.toggle("hidden", state !== "RINGING");
    document.getElementById("quickRejectRow").classList.toggle("hidden", state !== "RINGING");
  } else b.classList.remove("show", "ringing");
}

function fmtDur(sec) {
  if (!sec || sec <= 0) return "";
  const m = Math.floor(sec / 60), s = sec % 60;
  return m > 0 ? (m + "m " + s + "s") : (s + "s");
}

function toggleMissedFilter() {
  haptic("light");
  missedOnly = !missedOnly;
  document.getElementById("btnMissedFilter").classList.toggle("active", missedOnly);
  renderCallLogsFiltered();
}

function renderCallLogsFiltered() {
  const q = (document.getElementById("callSearch").value || "").toLowerCase();
  const list = cachedCallLogs.filter(c => {
    if (missedOnly && c.type !== "MISSED" && c.type !== "REJECTED") return false;
    if (q && !(c.name || "").toLowerCase().includes(q) && !(c.number || "").toLowerCase().includes(q)) return false;
    return true;
  });
  const box = document.getElementById("callLogsList");
  if (!list.length) {
    box.innerHTML = '<div style="color:var(--muted);font-size:13px;padding:10px 0;">No matching calls.</div>';
    return;
  }
  box.innerHTML = list.map(c => {
    const icon = c.type === "OUT" ? "↗" : (c.type === "MISSED" || c.type === "REJECTED" ? "✕" : "↙");
    const cls = c.type === "MISSED" || c.type === "REJECTED" ? "missed" : (c.type === "IN" ? "in" : "");
    const t = displayTime(c.date);
    const d = fmtDur(c.duration);
    const title = c.name ? esc(c.name) : esc(c.number);
    const sub = [c.name ? esc(c.number) : "", t, d].filter(Boolean).join(" • ");
    return `<div class="item" data-dial="${esc(c.number)}">
      <div style="display:flex;align-items:center;gap:12px;min-width:0;">
        <div class="avatar ${cls}">${icon}</div>
        <div style="min-width:0;">
          <div style="font-size:14px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${title}</div>
          <div style="font-size:11px;color:var(--muted);margin-top:2px;">${sub}</div>
        </div>
      </div>
      <span class="pill ok">Call</span>
    </div>`;
  }).join("");
}

function setSmsFilter(cat) {
  haptic("light");
  smsFilter = cat;
  ["All", "Otp", "Txn"].forEach(k => {
    document.getElementById("smsFilter" + k).classList.toggle("active", k.toLowerCase() === cat);
  });
  renderSmsFiltered();
}

function renderSmsFiltered() {
  const q = (document.getElementById("smsSearch").value || "").toLowerCase();
  const list = cachedSms.filter(m => {
    if (smsThreadNumber) return smsAddressKey(m.from) === smsAddressKey(smsThreadNumber);
    if (smsFilter !== "all" && m.category !== smsFilter) return false;
    if (q && !(m.from || "").toLowerCase().includes(q) && !(m.body || "").toLowerCase().includes(q)) return false;
    return true;
  });
  const box = document.getElementById("smsList");
  if (!list.length) {
    box.innerHTML = '<div style="color:var(--muted);font-size:13px;padding:10px 0;">No messages match.</div>';
    return;
  }
  box.innerHTML = list.map(m => {
    const t = displayTime(m.ts);
    const dirCls = m.direction === "out" ? "out" : "in";
    const statusBadge = m.direction === "out"
      ? `<span class="sms-status ${esc(m.status)}">${m.status === "sent" ? "Sent" : m.status === "failed" ? "Failed" : m.status === "unknown" ? "Unknown" : "Sending"}</span>`
      : "";
    const txnHtml = m.txnBadge ? `<span class="txn-badge">${esc(m.txnBadge)}</span>` : "";
    const address = esc(m.from);
    const addressHtml = !smsThreadNumber && /^\+?\d+$/.test(smsAddressKey(m.from))
      ? `<button class="sms-address" data-sms-thread="${address}" aria-label="Conversation with ${address}">${address}</button>`
      : `<span class="sms-address">${address}</span>`;
    const otpHtml = m.otp ? `<div class="otp-pill mono" data-copy-otp="${esc(m.otp)}">Copy ${esc(m.otp)}</div>` : "";
    return `<div class="sms-item ${dirCls}">
      <div class="sms-meta">
        ${addressHtml}
        <span style="font-size:11px;color:var(--dim);">${t} ${statusBadge}</span>
      </div>
      <div class="sms-body">${esc(m.body)}</div>
      ${txnHtml}${otpHtml}
    </div>`;
  }).join("");
}

// ---- REAL ISO/IEC 18004 QR SVG GENERATOR (Level L, Byte Mode, Versions 1-5) ----
function makeQrSvg(text, size) {
  const bytes = Array.from(new TextEncoder().encode(text));
  // Version 1..5 EC Level L: [totalDataCodewords, ecCodewordsPerBlock]
  const SPEC = [
    null,
    [19, 7],   // v1 (21x21): max 17 bytes
    [34, 10],  // v2 (25x25): max 32 bytes
    [55, 15],  // v3 (29x29): max 53 bytes
    [80, 20],  // v4 (33x33): max 78 bytes
    [108, 26]  // v5 (37x37): max 106 bytes
  ];
  let ver = 1;
  while (ver <= 5 && bytes.length + 2 > SPEC[ver][0]) ver++;
  if (ver > 5) ver = 5;
  const [dataCap, ecLen] = SPEC[ver];
  const dim = 17 + ver * 4;

  // 1. Build bit stream: 0100 (byte mode), 8-bit length, payload, 0000 terminator, pad bytes
  const bits = [];
  const pushBits = (v, n) => { for (let i = n - 1; i >= 0; i--) bits.push((v >> i) & 1); };
  pushBits(4, 4);
  pushBits(bytes.length, 8);
  for (const b of bytes) pushBits(b, 8);
  pushBits(0, Math.min(4, dataCap * 8 - bits.length));
  while (bits.length % 8 !== 0) bits.push(0);
  const data = [];
  for (let i = 0; i < bits.length; i += 8) {
    let b = 0;
    for (let j = 0; j < 8; j++) b = (b << 1) | bits[i + j];
    data.push(b);
  }
  const pads = [0xEC, 0x11];
  for (let i = 0; data.length < dataCap; i++) data.push(pads[i % 2]);

  // 2. GF(256) Reed-Solomon EC generation
  const EXP = new Uint8Array(512), LOG = new Uint8Array(256);
  let x = 1;
  for (let i = 0; i < 255; i++) {
    EXP[i] = x; LOG[x] = i;
    x = (x << 1) ^ (x & 0x80 ? 0x11D : 0);
  }
  for (let i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
  const gfMul = (a, b) => (a && b) ? EXP[LOG[a] + LOG[b]] : 0;

  let gen = [1];
  for (let i = 0; i < ecLen; i++) {
    const next = new Array(gen.length + 1).fill(0);
    const root = EXP[i];
    for (let j = 0; j < gen.length; j++) {
      next[j] ^= gen[j];
      next[j + 1] ^= gfMul(gen[j], root);
    }
    gen = next;
  }

  const msg = data.concat(new Array(ecLen).fill(0));
  for (let i = 0; i < data.length; i++) {
    const coef = msg[i];
    if (coef !== 0) {
      for (let j = 0; j < gen.length; j++) msg[i + j] ^= gfMul(gen[j], coef);
    }
  }
  const allCodewords = data.concat(msg.slice(data.length));

  // 3. Matrix & function patterns
  const mod = Array.from({ length: dim }, () => new Int8Array(dim));
  const res = Array.from({ length: dim }, () => new Uint8Array(dim));
  const setMod = (r, c, v, isFunc) => {
    if (r < 0 || r >= dim || c < 0 || c >= dim) return;
    mod[r][c] = v ? 1 : 0;
    if (isFunc) res[r][c] = 1;
  };
  const setFinder = (r, c) => {
    for (let y = -1; y <= 7; y++) {
      for (let x = -1; x <= 7; x++) {
        const on = (y >= 0 && y <= 6 && x >= 0 && x <= 6) &&
          (y === 0 || y === 6 || x === 0 || x === 6 || (y >= 2 && y <= 4 && x >= 2 && x <= 4));
        setMod(r + y, c + x, on, true);
      }
    }
  };
  setFinder(0, 0);
  setFinder(0, dim - 7);
  setFinder(dim - 7, 0);
  if (ver >= 2) {
    const pos = dim - 7;
    for (let y = -2; y <= 2; y++) {
      for (let x = -2; x <= 2; x++) {
        setMod(pos + y, pos + x, Math.max(Math.abs(y), Math.abs(x)) !== 1, true);
      }
    }
  }
  for (let i = 8; i < dim - 8; i++) {
    setMod(6, i, i % 2 === 0, true);
    setMod(i, 6, i % 2 === 0, true);
  }
  setMod(dim - 8, 8, 1, true);
  for (let i = 0; i < 9; i++) {
    if (i !== 6) { setMod(8, i, 0, true); setMod(i, 8, 0, true); }
  }
  for (let i = 0; i < 8; i++) {
    setMod(8, dim - 1 - i, 0, true);
    if (i < 7) setMod(dim - 1 - i, 8, 0, true);
  }

  // 4. Place data bits (zigzag) with mask 0 ((r + c) % 2 === 0)
  let bitIdx = 0;
  for (let right = dim - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let vert = 0; vert < dim; vert++) {
      for (let j = 0; j < 2; j++) {
        const c = right - j;
        const upward = ((right + 1) & 2) === 0;
        const r = upward ? dim - 1 - vert : vert;
        if (!res[r][c]) {
          let bit = false;
          if (bitIdx < allCodewords.length * 8) {
            bit = ((allCodewords[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1) === 1;
            bitIdx++;
          }
          if ((r + c) % 2 === 0) bit = !bit;
          mod[r][c] = bit ? 1 : 0;
        }
      }
    }
  }

  // 5. Format info for EC=L (01), mask=0 (000) -> 0x77C4 (15 bits)
  const fmt = 0x77C4;
  for (let i = 0; i <= 5; i++) setMod(8, i, (fmt >> i) & 1, true);
  setMod(8, 7, (fmt >> 6) & 1, true);
  setMod(8, 8, (fmt >> 7) & 1, true);
  setMod(7, 8, (fmt >> 8) & 1, true);
  for (let i = 9; i < 15; i++) setMod(14 - i, 8, (fmt >> i) & 1, true);
  for (let i = 0; i < 8; i++) setMod(8, dim - 1 - i, (fmt >> i) & 1, true);
  for (let i = 8; i < 15; i++) setMod(dim - 15 + i, 8, (fmt >> i) & 1, true);

  let rects = "";
  for (let r = 0; r < dim; r++) {
    for (let c = 0; c < dim; c++) {
      if (mod[r][c] === 1) rects += `<rect x="${c}" y="${r}" width="1" height="1"/>`;
    }
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 ${dim} ${dim}" shape-rendering="crispEdges" fill="#000">${rects}</svg>`;
}

// Bind only controls in the packaged document, before rendering any peer data.
function bindControls() {
  const actions = {
    addDigit, answerCall, autoDetectIp, clearPendingUpi, closeQrScanner,
    closeQrSheet, confirmQrSheetPush, delDigit, dialNow, discardPendingPairing, endCall,
    findM02, openQrScanner, pickContact, pickContactForSms,
    pickUpiApp, pinCurrentPayee, pollState, pushManualUpi, pushPendingUpi,
    renderGatewayPairingQr, refreshBtDevices, rejectWithSms, renderCallLogsFiltered, renderSmsFiltered, saveAllConfig,
    saveExtConfig, sendSms, setCallForward, setCallSub, setMode,
    closeSmsCompose, closeSmsThread, composeNewSms, replySms, setSmsFilter, sheetKey, showTab,
    toggleAutoBootClient, toggleAutoBootGateway,
    toggleAutoCopyOtp, toggleAutoPush, toggleClientSync, toggleConfirmCall,
    toggleGateway, toggleMissedFilter, toggleSpeaker,
    openOverlaySettings: () => Native.openOverlaySettings(),
    requestBatteryOptimizationExemption: () => Native.requestBatteryOptimizationExemption(),
    requestClientPermissions: () => Native.requestClientPermissions(),
    requestGatewayPermissions: () => Native.requestGatewayPermissions(),
  };
  for (const [event, attribute] of [["click", "data-action"], ["input", "data-input-action"], ["change", "data-change-action"]]) {
    for (const element of document.querySelectorAll("[" + attribute + "]")) {
      const action = actions[element.getAttribute(attribute)];
      const arg = element.getAttribute("data-arg");
      element.addEventListener(event, () => action(arg === "true" ? true : arg === "false" ? false : arg));
    }
  }
  for (const element of document.querySelectorAll("[data-hold]")) {
    element.addEventListener("contextmenu", event => {
      event.preventDefault();
      if (element.getAttribute("data-hold") === "clear") clearDial();
      else addDigit("+");
    });
  }
  for (const id of ["simBarDial", "simBarSms"]) {
    const bar = document.getElementById(id);
    bar.addEventListener("click", event => {
      const button = event.target.closest("[data-sim-slot]");
      if (button) selectSimSlot(Number(button.dataset.simSlot));
    });
  }
}

window.onPermissionsUpdated = function() {
  try { cfg = JSON.parse(Native.getConfig()); } catch (e) {}
  updateGatewayStatusUi();
  updateClientPermPills();
  refreshBtDevices();
  loadContactsCache();
};

// ---- BOOTSTRAP ----
bindControls();
loadConfig();
pollState(false);
