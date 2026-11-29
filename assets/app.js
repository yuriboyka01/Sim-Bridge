// SimBridge v3.1.0 Frontend
"use strict";

let cfg = {};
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
let missedOnly = false;
let currentCallState = "IDLE";
let currentCallerNum = "";

// Async Native Bridge dispatcher
const _pending = new Map();
let _reqSeq = 1;

window.__onNativeResult = function(reqId, result) {
  const entry = _pending.get(reqId);
  if (!entry) return;
  _pending.delete(reqId);
  clearTimeout(entry.timer);
  entry.resolve(result || { ok: false, error: "Empty response" });
};

function api(method, path, payload) {
  return new Promise(resolve => {
    const reqId = "r" + (_reqSeq++);
    const timer = setTimeout(() => {
      if (_pending.has(reqId)) {
        _pending.delete(reqId);
        resolve({ ok: false, error: "Request timeout" });
      }
    }, 6500);
    _pending.set(reqId, { resolve, timer });
    try {
      Native.apiCallAsync(reqId, method, path, payload ? JSON.stringify(payload) : "{}");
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

  if (type === "call") {
    renderCallBanner(obj.callState, obj.callerNumber);
  } else if (type === "sms") {
    cachedSms = [obj, ...cachedSms.filter(s => s.id !== obj.id)].slice(0, 100);
    renderSmsFiltered();
  } else if (type === "sms_status") {
    cachedSms = cachedSms.map(s => s.id === obj.id ? obj : s);
    renderSmsFiltered();
  } else if (type === "telemetry") {
    updateTelemetryBar(obj);
  } else if (type === "link") {
    updateTransportBadge(obj.state);
    if (obj.state === "WIFI_SSE" || obj.state === "BT_RFCOMM") {
      pollState(false);
    }
  } else if (type === "log") {
    if (cfg.mode === "gateway") updateGatewayLogs();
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
  catch (e) { cfg = { mode: "client", pin: "2902", gatewayIp: "192.168.43.1", upiApp: "gpay" }; }

  document.getElementById("btnModeClient").textContent = clAlias();
  document.getElementById("btnModeGateway").textContent = gwAlias();
  document.getElementById("cfgIp").value = cfg.gatewayIp || "";
  document.getElementById("cfgPin").value = cfg.pin || "2902";
  document.getElementById("gwPin").value = cfg.pin || "2902";
  document.getElementById("cfgGwAlias").value = gwAlias();
  document.getElementById("cfgClientAlias").value = clAlias();
  document.getElementById("cfgTransport").value = cfg.transportPref || "auto";
  selectedSimSlot = typeof cfg.defaultSimSlot === "number" ? cfg.defaultSimSlot : -1;

  selectedUpiApp = cfg.upiApp || "gpay";
  highlightUpiChip(selectedUpiApp);

  document.getElementById("autoPushSwitch").classList.toggle("on", cfg.autoPushUpi !== false);
  document.getElementById("autoCopyOtpSwitch").classList.toggle("on", cfg.autoCopyOtp !== false);
  document.getElementById("autoBootGwSwitch").classList.toggle("on", cfg.autoBootGateway !== false);
  document.getElementById("autoBootClientSwitch").classList.toggle("on", !!cfg.autoBootClient);
  document.getElementById("confirmCallSwitch").classList.toggle("on", !!cfg.confirmBeforeCall);
  document.getElementById("clientDevName").textContent = cfg.deviceName || "";

  const pairPill = document.getElementById("pairingStatusPill");
  pairPill.textContent = cfg.hasPairingSecret ? "Paired" : "Unpaired";
  pairPill.className = cfg.hasPairingSecret ? "pill ok" : "pill warn";

  applyModeUi(cfg.mode || "client");
  updateGatewayStatusUi();
  updateClientSyncBtn();
  updateClientPermPills();
  refreshBtDevices();
  loadContactsCache();
  loadPinnedPayees();
  loadUpiHistory();
  setupDelegatedListeners();
  if (cfg.pendingUpiUri) onIncomingUpi(cfg.pendingUpiUri);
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
    if (cfg.confirmBeforeCall && !confirm("Call " + num + " via " + gwAlias() + "?")) return;
    dialNumber(num);
  });

  document.getElementById("smsList").addEventListener("click", e => {
    const otp = e.target.closest("[data-copy-otp]");
    if (otp) {
      haptic("medium");
      Native.copyText(otp.dataset.copyOtp);
    }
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
    const t = new Date(h.ts).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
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
    document.getElementById("telemetryBar").textContent = "Gateway Mode · SSE + HTTP :8765";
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

function toggleCompose() { haptic("light"); document.getElementById("composeBox").classList.toggle("hidden"); }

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
  cfg.autoCopyOtp = !(cfg.autoCopyOtp !== false);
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
  const pin = (cfg.mode === "gateway" ? document.getElementById("gwPin").value : document.getElementById("cfgPin").value).trim() || "2902";
  document.getElementById("cfgPin").value = pin;
  document.getElementById("gwPin").value = pin;
  Native.saveConfig(cfg.mode, ip, pin, selectedUpiApp, cfg.autoPushUpi !== false, cfg.autoCopyOtp !== false, cfg.autoBootGateway !== false);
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

function autoDetectIp() {
  haptic("medium");
  toast("Scanning for " + gwAlias() + "...");
  const reqId = "det" + (_reqSeq++);
  _pending.set(reqId, {
    timer: setTimeout(() => { _pending.delete(reqId); }, 4000),
    resolve: res => {
      if (res && res.ip) {
        document.getElementById("cfgIp").value = res.ip;
        saveAllConfig();
        toast("Found " + res.ip);
        pollState(true);
      }
    }
  });
  try { Native.detectGatewayAsync(reqId); }
  catch (e) {
    const ip = Native.detectGatewayIp();
    document.getElementById("cfgIp").value = ip;
    saveAllConfig();
    toast("Found " + ip);
    pollState(true);
  }
}

async function pairAndConnect() {
  haptic("medium");
  saveAllConfig();
  saveExtConfig();
  const pin = document.getElementById("cfgPin").value.trim() || "2902";
  const r = await api("POST", "/api/pair", { pin });
  if (r.ok && r.secret) {
    // Store secret via reload or Native; wait - Gateway returns secret, Client needs to store it!
    toast("Paired! Syncing...");
    if (typeof Native.setPairingSecret === "function") Native.setPairingSecret(r.secret);
    const pill = document.getElementById("pairingStatusPill");
    pill.textContent = "Paired";
    pill.className = "pill ok";
    pollState(true);
  } else {
    toast("Pair failed: " + (r.error || "Check IP/PIN"));
    pollState(false);
  }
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
  toast(r.ok ? ("Dialed " + (r.ussd || "forwarding code") + " on " + gwAlias()) : ("Error: " + r.error));
}

// ---- GATEWAY UI + PAIRING QR ----
function updateGatewayStatusUi() {
  try { cfg = JSON.parse(Native.getConfig()); } catch (e) {}
  const running = !!cfg.gatewayRunning;
  const ip = cfg.localIp || "No Wi-Fi/Hotspot";
  document.getElementById("gwLocalIp").textContent = ip + ":8765";
  const pill = document.getElementById("gwStatusPill");
  pill.textContent = running ? "Live" : "Stopped";
  pill.className = running ? "pill ok" : "pill warn";
  const btn = document.getElementById("btnGwToggle");
  btn.textContent = running ? "Stop Gateway Server" : "Start Gateway Server";
  btn.className = running ? "btn btn-red" : "btn btn-green";
  if (cfg.mode === "gateway") document.getElementById("statusDot").classList.toggle("on", running);
  setPermPill("pSms", "SMS", cfg.smsGranted);
  setPermPill("pPhone", "Phone", cfg.phoneGranted);
  setPermPill("pOverlay", "Overlay", cfg.overlayGranted);
  setPermPill("pGwBt", "Bluetooth", cfg.btGranted);
  renderGatewayPairingQr(ip, cfg.pin || "2902");
  updateGatewayLogs();
}

function updateGatewayLogs() {
  try {
    const logs = JSON.parse(Native.getGatewayLogs());
    document.getElementById("gwLogs").textContent = logs.length ? logs.join("\n") : "Waiting for Client...";
  } catch (e) {}
}

function renderGatewayPairingQr(ip, pin) {
  const uri = "simbridge://pair?ip=" + encodeURIComponent(ip) + "&pin=" + encodeURIComponent(pin);
  document.getElementById("gwPairingText").textContent = uri;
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
  else { Native.startGateway(); toast("Gateway v3.1 live on port 8765"); }
  setTimeout(updateGatewayStatusUi, 350);
}

// ---- DIALER + T9 SEARCH + DUAL SIM ----
function renderSimBars() {
  const dialBar = document.getElementById("simBarDial");
  const smsBar = document.getElementById("simBarSms");
  if (!cachedSims || cachedSims.length <= 1) {
    dialBar.classList.add("hidden");
    smsBar.classList.add("hidden");
    return;
  }
  const html = cachedSims.map(s =>
    `<button class="sim-pill${selectedSimSlot === s.slotIndex ? " active" : ""}" onclick="selectSimSlot(${s.slotIndex})">SIM ${s.slotIndex + 1} · ${esc(s.carrierName || s.displayName || "SIM")}</button>`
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
  const matches = allContacts.filter(c => c.p.includes(q) || c.t9.includes(q)).slice(0, 3);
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
  if (!num) return;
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
async function toggleSpeaker() {
  haptic("light");
  speakerOn = !speakerOn;
  const r = await api("POST", "/api/call/speaker", { on: speakerOn });
  if (r.ok && typeof r.speakerOn === "boolean") speakerOn = r.speakerOn;
  toast(r.ok ? (gwAlias() + " Speaker " + (speakerOn ? "ON" : "OFF")) : ("Error: " + r.error));
}

async function sendSms() {
  haptic("medium");
  const to = document.getElementById("smsTo").value.trim();
  const body = document.getElementById("smsBody").value.trim();
  if (!to || !body) return toast("Enter recipient & text");
  const r = await api("POST", "/api/sms/send", { to, body, simSlot: selectedSimSlot });
  if (r.ok) {
    document.getElementById("smsBody").value = "";
    document.getElementById("composeBox").classList.add("hidden");
    toast("SMS sent via Jio SIM");
  } else toast("SMS error: " + r.error);
}

// ---- UPI + IN-APP QR SCANNER + STATIC QR SHEET ----
function setUpiAmountParam(uri, amount) {
  try {
    const u = new URL(uri.replace(/^upi:\/\//i, "https://upi.local/"));
    u.searchParams.set("am", amount);
    return "upi://" + u.host + u.pathname + u.search;
  } catch (e) {
    return uri.replace(/([?&])am=[^&]*&?/i, "$1") + (uri.includes("?") ? "&" : "?") + "am=" + encodeURIComponent(amount);
  }
}

window.onIncomingUpi = async function(uri) {
  haptic("medium");
  currentPendingUpi = uri;
  setMode("client");
  showTab("Upi");
  let pn = "UPI Merchant", am = "";
  try {
    const u = new URL(uri.replace(/^upi:\/\//i, "https://upi.local/"));
    pn = u.searchParams.get("pn") || u.searchParams.get("pa") || "UPI Merchant";
    am = u.searchParams.get("am") || "";
  } catch (e) {}

  if (!am) {
    openQrSheet(uri, pn);
    return;
  }

  document.getElementById("pendingUpiBox").classList.remove("hidden");
  document.getElementById("pendingUpiRaw").textContent = uri;
  document.getElementById("pendingUpiMeta").textContent = pn + " · ₹" + am;

  if (cfg.autoPushUpi !== false) {
    const r = await api("POST", "/api/upi/pay", { uri, app: selectedUpiApp });
    if (r.ok) {
      toast("Auto-pushed ₹" + am + " to " + gwAlias() + " · Enter PIN");
      recordUpiHistory(uri, pn, am);
      clearPendingUpi();
    } else toast("Auto-push failed: " + r.error);
  } else toast("UPI QR captured");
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
  let finalUri = sheetBaseUri;
  if (sheetAmount && parseFloat(sheetAmount) > 0) {
    finalUri = setUpiAmountParam(sheetBaseUri, sheetAmount);
  }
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
  const r = await api("POST", "/api/upi/pay", { uri: currentPendingUpi, app: selectedUpiApp });
  if (r.ok) {
    recordUpiHistory(currentPendingUpi, document.getElementById("pendingUpiMeta").textContent, "");
    toast("Opened on " + gwAlias() + " · Enter PIN");
    clearPendingUpi();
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
    toast("Opened on " + gwAlias() + " · Enter PIN");
  } else toast("Error: " + r.error);
}

// ---- IN-APP LIVE QR SCANNER + SHARE IMAGE ----
let _scanStream = null;
let _scanRaf = null;
let _scanPurpose = "upi";

async function openQrScanner(purpose) {
  haptic("medium");
  _scanPurpose = purpose || "upi";
  document.getElementById("scannerTitle").textContent = _scanPurpose === "pair" ? "Scan Pairing QR" : "Scan UPI QR";
  document.getElementById("qrScannerModal").classList.remove("hidden");

  try {
    _scanStream = await navigator.mediaDevices.getUserMedia({
      video: { facingMode: { ideal: "environment" } }
    });
    const video = document.getElementById("qrVideo");
    video.srcObject = _scanStream;
    await video.play();
    scanLoop();
  } catch (e) {
    closeQrScanner();
    toast("Grant Camera permission in Setup to scan QRs");
  }
}

function closeQrScanner() {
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
  if (video.readyState === video.HAVE_ENOUGH_DATA && typeof jsQR === "function") {
    canvas.width = video.videoWidth;
    canvas.height = video.videoHeight;
    const ctx = canvas.getContext("2d");
    ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
    const imgData = ctx.getImageData(0, 0, canvas.width, canvas.height);
    const code = jsQR(imgData.data, imgData.width, imgData.height, { inversionAttempts: "dontInvert" });
    if (code && code.data) {
      closeQrScanner();
      handleScannedQr(code.data);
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
      if (code && code.data) handleScannedQr(code.data);
      else toast("No QR code found in shared image");
    }
  };
  img.src = dataUrl;
};

function handleScannedQr(text) {
  if (text.startsWith("simbridge://pair")) {
    try {
      const u = new URL(text.replace("simbridge://pair", "https://pair.local/"));
      const ip = u.searchParams.get("ip") || "";
      const pin = u.searchParams.get("pin") || "";
      if (ip) document.getElementById("cfgIp").value = ip;
      if (pin) document.getElementById("cfgPin").value = pin;
      showTab("Setup");
      pairAndConnect();
    } catch (e) { toast("Invalid pairing QR"); }
  } else if (text.toLowerCase().startsWith("upi://")) {
    onIncomingUpi(text);
  } else {
    toast("QR: " + text.slice(0, 40));
  }
}

// ---- STATE & RENDERING ----
function signalBars(lvl) {
  if (lvl < 0) return "";
  return ["▁", "▂", "▄", "▆", "█"].slice(0, Math.max(1, Math.min(4, lvl))).join("");
}

function updateTelemetryBar(t) {
  const op = t.operator || "Jio";
  const bars = signalBars(typeof t.signalLevel === "number" ? t.signalLevel : -1);
  const batt = typeof t.battery === "number" && t.battery >= 0 ? (t.battery + "%" + (t.charging ? "⚡" : "")) : "";
  document.getElementById("telemetryBar").textContent = [op, bars, batt].filter(Boolean).join(" · ") || "Connected";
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
  document.getElementById("statusDot").classList.toggle("on", ok);
  const st = document.getElementById("connStatusText");
  const tb = document.getElementById("telemetryBar");
  if (ok) {
    if (r.telemetry) updateTelemetryBar(r.telemetry);
    st.textContent = "Connected · " + (r.device || gwAlias());
    st.style.color = "#34D399";
    if (showToast) toast("Synced with " + (r.device || gwAlias()));
    if (typeof r.speakerOn === "boolean") speakerOn = r.speakerOn;
    if (Array.isArray(r.sims)) { cachedSims = r.sims; renderSimBars(); }
    renderCallBanner(r.callState, r.callerNumber);
    cachedSms = r.sms || [];
    cachedCallLogs = r.callLogs || [];
    renderSmsFiltered();
    renderCallLogsFiltered();
  } else {
    tb.textContent = "Offline · Link " + gwAlias() + " in Setup";
    st.textContent = "Offline · " + ((r && r.error) || "Check Gateway");
    st.style.color = "#FB7185";
    if (showToast) toast("Offline: " + ((r && r.error) || "Check IP/PIN"));
  }
}

function renderCallBanner(state, num) {
  currentCallState = state || "IDLE";
  currentCallerNum = num || "";
  const b = document.getElementById("callBanner");
  if (state === "RINGING" || state === "OFFHOOK") {
    b.classList.add("show");
    b.classList.toggle("ringing", state === "RINGING");
    document.getElementById("callBannerState").textContent = state === "RINGING" ? "INCOMING JIO CALL" : "ACTIVE JIO CALL";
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
    const t = new Date(c.date).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
    const d = fmtDur(c.duration);
    const title = c.name ? esc(c.name) : esc(c.number);
    const sub = [c.name ? esc(c.number) : "", t, d].filter(Boolean).join(" · ");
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
    const t = new Date(m.ts).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
    const dirCls = m.direction === "out" ? "out" : "in";
    const statusBadge = m.direction === "out"
      ? `<span class="sms-status ${esc(m.status)}">${m.status === "sent" ? "✓✓ Sent" : (m.status === "failed" ? "✕ Failed" : "… Sending")}</span>`
      : "";
    const txnHtml = m.txnBadge ? `<span class="txn-badge">${esc(m.txnBadge)}</span>` : "";
    const otpHtml = m.otp ? `<div class="otp-pill mono" data-copy-otp="${esc(m.otp)}">Copy ${esc(m.otp)}</div>` : "";
    return `<div class="sms-item ${dirCls}">
      <div class="sms-meta">
        <span style="font-size:13px;font-weight:700;color:var(--text);">${esc(m.from)}</span>
        <span style="font-size:11px;color:var(--dim);">${t} ${statusBadge}</span>
      </div>
      <div style="font-size:13px;color:#B4BED4;line-height:1.5;user-select:text;word-break:break-word;">${esc(m.body)}</div>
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

// ---- BOOTSTRAP ----
loadConfig();
pollState(false);
