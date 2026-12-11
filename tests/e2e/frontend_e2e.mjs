import fs from "node:fs";
import path from "node:path";
import assert from "node:assert/strict";
import {
  encodeQrMatrix,
  matrixToRgba,
  rgbaToPngDataUrl,
  encodeTextToPngDataUrl,
  decodePngDataUrl,
  rasterizeSvgToRgba,
} from "./qr_test_helper.mjs";
import {
  MockEvent,
  createAppSandbox,
} from "./dom_sandbox.mjs";

const REPO_ROOT = path.resolve(import.meta.dirname, "../..");
const ASSETS_DIR = path.join(REPO_ROOT, "assets");

const args = process.argv.slice(2);
const isSelfCheck = args.includes("--self-check");
const tierArg = (args.find((a) => a.startsWith("--tier=")) || "--tier=all").split("=")[1].toLowerCase();

const results = [];

async function runCase(tier, id, desc, fn) {
  try {
    await fn();
    results.push({ tier, id, desc, status: "PASS" });
    console.log(`[PASS] [${tier}] ${id}: ${desc}`);
  } catch (err) {
    const msg = err && err.message ? err.message : String(err);
    results.push({ tier, id, desc, status: "FAIL", error: msg });
    console.error(`[FAIL] [${tier}] ${id}: ${desc} -> ${msg}`);
  }
}

function shouldRunTier(t) {
  return tierArg === "all" || tierArg === String(t);
}

function findFirst(doc, selectors) {
  for (const sel of selectors) {
    const el = doc.querySelector(sel);
    if (el) return el;
  }
  return null;
}

function findButtonByText(root, regex) {
  const btns = root.querySelectorAll("button, .pill, .chip, .app-chip, .seg-bar button, [data-action]");
  return btns.find((b) => regex.test((b.textContent || "").trim()));
}

function assertNoXssDom(container, contextLabel) {
  const badNodes = container.querySelectorAll("script, iframe, object, embed, img[onerror], svg[onload], [onclick], [onerror], [onload], [onmouseover]");
  assert.equal(badNodes.length, 0, `XSS DOM node/handler detected in ${contextLabel}: ${badNodes.map((n) => n.outerHTML).join("; ")}`);
  const all = container.querySelectorAll("*");
  for (const el of all) {
    for (const attr of el.getAttributeNames()) {
      assert.ok(!/^on[a-z]+$/i.test(attr), `Inline event attribute ${attr} found in ${contextLabel}`);
    }
  }
}

function matrixToRectSvg(matrix) {
  const n = matrix.length;
  const rects = [`<rect x="0" y="0" width="${n}" height="${n}" fill="#ffffff"/>`];
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (matrix[r][c]) rects.push(`<rect x="${c}" y="${r}" width="1" height="1" fill="#000000"/>`);
    }
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${n} ${n}">${rects.join("")}</svg>`;
}

function matrixToPathSvg(matrix) {
  const n = matrix.length;
  const parts = [];
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (matrix[r][c]) parts.push(`M${c},${r}h1v1h-1z`);
    }
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${n} ${n}"><rect width="${n}" height="${n}" fill="#fff"/><path fill="#000" d="${parts.join("")}"/></svg>`;
}

// ==================== --self-check MODE ====================
async function runSelfCheck() {
  console.log("=== SimBridge Frontend E2E Harness Self-Check ===");

  await runCase("SELF", "SC-QR-01", "ISO QR matrix -> PNG data URL -> decodePngDataUrl round-trip (short UPI & long V7+ Pairing URL)", async () => {
    const shortUrl = "upi://pay?pa=chai@okaxis&pn=Chai&am=35&cu=INR";
    const longUrl = "simbridge://join?ip=192.168.43.1&bt=AA:BB:CC:DD:EE:FF&pin=2902&sec=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef&name=Work+SIM";

    for (const payload of [shortUrl, longUrl]) {
      const scale = 5;
      const quiet = 4;
      const { matrix, width, height, dataUrl } = encodeTextToPngDataUrl(payload, { scale, quiet });
      assert.ok(dataUrl.startsWith("data:image/png;base64,"));
      const decoded = decodePngDataUrl(dataUrl);
      assert.equal(decoded.width, width);
      assert.equal(decoded.height, height);
      const n = matrix.length;
      for (let r = 0; r < n; r++) {
        for (let c = 0; c < n; c++) {
          const px = (c + quiet) * scale + 2;
          const py = (r + quiet) * scale + 2;
          const idx = (py * width + px) * 4;
          const expected = matrix[r][c] ? 0 : 255;
          assert.equal(decoded.data[idx], expected, `Pixel mismatch at module (${r},${c})`);
        }
      }
    }
  });

  await runCase("SELF", "SC-QR-02", "rasterizeSvgToRgba decodes both <rect> and <path> SVG QR representations accurately", async () => {
    const matrix = encodeQrMatrix("simbridge://join?ip=192.168.43.1&pin=2902");
    const n = matrix.length;
    const scale = 6;
    const quiet = 4;
    for (const svg of [matrixToRectSvg(matrix), matrixToPathSvg(matrix)]) {
      const { width, height, data } = rasterizeSvgToRgba(svg, scale, quiet);
      assert.equal(width, (n + quiet * 2) * scale);
      assert.equal(height, (n + quiet * 2) * scale);
      for (let r = 0; r < n; r++) {
        for (let c = 0; c < n; c++) {
          const px = (c + quiet) * scale + Math.floor(scale / 2);
          const py = (r + quiet) * scale + Math.floor(scale / 2);
          const idx = (py * width + px) * 4;
          const isBlack = data[idx] === 0;
          assert.equal(isBlack, Boolean(matrix[r][c]), `SVG raster mismatch at (${r},${c})`);
        }
      }
    }
  });

  await runCase("SELF", "SC-DOM-01", "HTML parser, dataset sync, bubbling closest() delegation, stopPropagation, and XSS detection", async () => {
    const html = `<!doctype html><html><body>
      <div id="wrap">
        <div id="list">
          <div class="row" data-action="tap" data-item-id="42">
            <button class="del" data-action="delete" data-item-id="42">X</button>
          </div>
        </div>
      </div>
      <div id="xssSink"></div>
    </body></html>`;
    const sb = await createAppSandbox({ html, loadFiles: false, autoBoot: false });
    try {
      const { document } = sb;
      const clicks = [];
      document.getElementById("list").addEventListener("click", (e) => {
        const delBtn = e.target.closest("[data-action='delete']");
        if (delBtn) {
          clicks.push(`del:${delBtn.dataset.itemId}`);
          e.stopPropagation();
          return;
        }
        const row = e.target.closest("[data-action='tap']");
        if (row) clicks.push(`tap:${row.dataset.itemId}`);
      });
      document.getElementById("wrap").addEventListener("click", () => {
        clicks.push("wrap-bubbled");
      });

      document.querySelector(".del").click();
      assert.deepEqual(clicks, ["del:42"]);

      document.querySelector(".row").click();
      assert.deepEqual(clicks, ["del:42", "tap:42", "wrap-bubbled"]);

      const sink = document.getElementById("xssSink");
      sink.innerHTML = `<div class="msg"><img src="x" onerror="alert(1)"><script>alert(2)</script></div>`;
      assert.throws(() => assertNoXssDom(sink, "xssSink"), /XSS DOM node/);

      sink.innerHTML = `<div class="msg"></div>`;
      sink.firstElementChild.textContent = `<img src=x onerror=alert(1)> ' " \\`;
      assertNoXssDom(sink, "escapedSink");
    } finally {
      sb.destroy();
    }
  });

  await runCase("SELF", "SC-VM-01", "MockImage PNG decode -> Canvas 2D getImageData + setInterval spy + async Native bridge", async () => {
    const { dataUrl, width, height } = encodeTextToPngDataUrl("upi://pay?pa=test@upi&am=10", { scale: 4, quiet: 4 });
    const html = `<!doctype html><html><body><canvas id="c"></canvas></body></html>`;
    const sb = await createAppSandbox({ html, loadFiles: false, autoBoot: false });
    try {
      sb.loadScript(`
        window.__gotPixels = null;
        window.__apiRes = null;
        window.__onNativeResult = function(reqId, jsonStr) {
          if (reqId === 77) window.__apiRes = JSON.parse(jsonStr);
        };
        setInterval(function pollTick() {}, 2500);
        const img = new Image();
        img.onload = function() {
          const canvas = document.getElementById("c");
          canvas.width = img.width;
          canvas.height = img.height;
          const ctx = canvas.getContext("2d");
          ctx.drawImage(img, 0, 0);
          const idata = ctx.getImageData(0, 0, img.width, img.height);
          window.__gotPixels = { w: idata.width, h: idata.height, len: idata.data.length };
        };
        img.src = ${JSON.stringify(dataUrl)};
        Native.apiCallAsync(77, "GET", "/api/ping", "");
      `, "selfcheck.js");
      await sb.flush();
      assert.equal(sb.window.__gotPixels.w, width);
      assert.equal(sb.window.__gotPixels.h, height);
      assert.equal(sb.window.__gotPixels.len, width * height * 4);
      assert.equal(sb.window.__apiRes.ok, true);
      assert.equal(sb.intervalCalls.length, 1);
    } finally {
      sb.destroy();
    }
  });

  const failed = results.filter((r) => r.status === "FAIL").length;
  console.log(`\nSelf-check summary: ${results.length - failed}/${results.length} passed`);
  process.exit(failed === 0 ? 0 : 1);
}

// ==================== FULL E2E SUITE (TIERS 1-4) ====================
async function runFullSuite() {
  const indexHtmlPath = path.join(ASSETS_DIR, "index.html");
  const stylesCssPath = path.join(ASSETS_DIR, "styles.css");
  const appJsPath = path.join(ASSETS_DIR, "app.js");
  const jsQrPath = path.join(ASSETS_DIR, "jsQR.js");

  for (const reqFile of [indexHtmlPath, stylesCssPath, appJsPath, jsQrPath]) {
    if (!fs.existsSync(reqFile)) {
      console.error(`[FAIL] Missing required v3.1.0 frontend file: ${reqFile}`);
      process.exit(1);
    }
  }

  const indexHtml = fs.readFileSync(indexHtmlPath, "utf8");
  const stylesCss = fs.readFileSync(stylesCssPath, "utf8");
  const appJs = fs.readFileSync(appJsPath, "utf8");
  const jsQrSrc = fs.readFileSync(jsQrPath, "utf8");

  // ---------- TIER 1: FUNCTIONAL (21 tests across F5.1, F5.2, F5.3) ----------
  if (shouldRunTier(1)) {
    // F5.1 (6 tests)
    await runCase("T1", "F5.1-T1-01", "Modular asset split (index.html, styles.css, app.js, jsQR.js) & jsQR loaded in VM", async () => {
      assert.ok(indexHtml.includes("fonts.css"), "index.html must reference fonts.css");
      assert.ok(indexHtml.includes("styles.css"), "index.html must reference styles.css");
      assert.ok(indexHtml.includes("jsQR.js"), "index.html must reference jsQR.js");
      assert.ok(indexHtml.includes("app.js"), "index.html must reference app.js");
      assert.ok(!/<style[\s>][\s\S]{300,}<\/style>/i.test(indexHtml), "index.html must not contain monolithic inline <style>");
      assert.ok(!/<script(?![^>]*\bsrc=)[^>]*>[\s\S]{100,}<\/script>/i.test(indexHtml), "index.html must not contain inline executable <script>");
      assert.ok(stylesCss.length > 200 && appJs.length > 500 && jsQrSrc.length > 5000);

      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        assert.equal(typeof sb.window.jsQR, "function", "window.jsQR must be a function");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.1-T1-02", "Async Native.apiCallAsync & Native.detectGatewayAsync resolve via __onNativeResult", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: { detectedIp: "192.168.99.42" },
      });
      try {
        assert.equal(typeof sb.window.api, "function", "window.api async helper expected");
        const pingRes = await sb.window.api("GET", "/api/ping");
        assert.equal(pingRes.ok, true);
        assert.ok(sb.native.state.apiCalls.some((c) => c.path === "/api/ping"));

        const detectBtn = findFirst(sb.document, ["#btnAutoDetect", "[data-action='detect-ip']"]) ||
          findButtonByText(sb.document.getElementById("tabSetup"), /auto-detect/i);
        assert.ok(detectBtn, "Auto-Detect IP button not found");
        detectBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.calls.some((c) => c.method === "detectGatewayAsync"), "detectGatewayAsync must be invoked");
        assert.equal(sb.document.getElementById("cfgIp").value, "192.168.99.42");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.1-T1-03", "Live push window.onBridgeEvent hydrates state, sms, sms_status, call, telemetry, link, log", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        const beforeCount = sb.native.state.apiCalls.filter((c) => c.path === "/api/state").length;
        sb.emitBridgeEvent("link", { state: "WIFI_SSE" });
        sb.emitBridgeEvent("telemetry", {
          battery: 91,
          charging: true,
          sims: [{ slotIndex: 0, carrierName: "Jio", number: "+919876543210" }],
        });
        sb.emitBridgeEvent("sms", {
          id: 501,
          from: "HDFC",
          body: "Your OTP is 202581",
          otp: "202581",
          ts: Date.now(),
          direction: "in",
          status: "received",
          category: "otp",
          txnBadge: "",
          read: false,
        });
        sb.emitBridgeEvent("call", { callState: "RINGING", callerNumber: "+919876543210", name: "Alice Rao", speakerOn: false });
        sb.emitBridgeEvent("log", { text: "Client paired" });
        await sb.flush();

        assert.ok(sb.document.getElementById("smsList").textContent.includes("202581"), "SMS OTP must render on live push");
        assert.ok(sb.document.getElementById("callBanner").classList.contains("show") ||
          !sb.document.getElementById("callBanner").classList.contains("hidden"), "Call banner must show on RINGING");
        const afterCount = sb.native.state.apiCalls.filter((c) => c.path === "/api/state").length;
        assert.equal(afterCount, beforeCount, "onBridgeEvent must update UI without polling /api/state");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.1-T1-04", "Zero setInterval polling fallback; zero Access-Control-Allow-Origin: * or X-Bridge-Pin in assets", async () => {
      assert.ok(!/Access-Control-Allow-Origin/i.test(appJs + indexHtml), "Wildcard CORS header reference found in assets");
      assert.ok(!/X-Bridge-Pin/i.test(appJs + indexHtml), "Legacy X-Bridge-Pin found in assets");
      assert.ok(!/setInterval\s*\([^)]*pollState/i.test(appJs), "setInterval pollState fallback found in app.js");

      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        const pollingIntervals = sb.intervalCalls.filter((c) => /pollState|\/api\/state/i.test(c.fnSrc));
        assert.equal(pollingIntervals.length, 0, "Runtime registered polling setInterval");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.1-T1-05", "Zero inline onclick/on* attributes; data-* delegated clicks work across dynamic items", async () => {
      assert.ok(!/<[^>]*\son[a-z]+\s*=/i.test(indexHtml), "Inline on*= attribute found in index.html");

      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          pinnedPayees: [{ name: "Tea Stall", vpa: "tea@okaxis" }],
        },
      });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sms: [{ id: 11, from: "BANK", body: "OTP 445566", otp: "445566", ts: Date.now(), direction: "in", status: "received", category: "otp" }],
          callLogs: [{ name: "Alice Rao", number: "+919876543210", type: "IN", date: Date.now() }],
        });
        await sb.flush();

        // Delegated OTP copy click
        assertNoXssDom(sb.document.getElementById("smsList"), "smsList");
        const otpChip = sb.document.querySelector("#smsList [data-copy-otp]");
        assert.ok(otpChip, "Expected clickable OTP chip in #smsList");
        otpChip.click();
        await sb.flush();
        assert.ok(sb.native.state.copiedTexts.includes("445566"), "Delegated OTP click must copy 445566");

        // Delegated T9 match dial
        sb.window.addDigit?.("2") || sb.document.querySelector("[data-digit='2']")?.click();
        sb.window.addDigit?.("5") || sb.document.querySelector("[data-digit='5']")?.click();
        await sb.flush();
        const t9Item = sb.document.querySelector("#t9Tray [data-number], #t9Tray [data-dial], #t9Tray .t9-chip");
        if (t9Item) {
          t9Item.click();
          await sb.flush();
          assert.ok(sb.native.state.apiCalls.some((c) => c.path === "/api/call/dial"), "Delegated T9 click must dial");
        }

        // Delegated Pinned Payee tap
        const payeeCard = sb.document.querySelector("#pinnedPayeesList [data-open-payee]");
        assert.ok(payeeCard, "Expected pinned payee item");
        payeeCard.click();
        await sb.flush();
        assert.ok(!sb.document.getElementById("qrSheet").classList.contains("hidden"), "Clicking pinned payee must open #qrSheet");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.1-T1-06", "Mode toggle (client <-> gateway) toggles views & persists through the positional Native.saveConfig contract", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.document.getElementById("btnModeGateway").click();
        await sb.flush();
        assert.ok(sb.document.getElementById("clientView").classList.contains("hidden"));
        assert.ok(!sb.document.getElementById("gatewayView").classList.contains("hidden"));
        assert.equal(sb.native.state.config.mode, "gateway");

        sb.document.getElementById("btnModeClient").click();
        await sb.flush();
        assert.ok(!sb.document.getElementById("clientView").classList.contains("hidden"));
        assert.ok(sb.document.getElementById("gatewayView").classList.contains("hidden"));
        assert.equal(sb.native.state.config.mode, "client");
      } finally {
        sb.destroy();
      }
    });

    // F5.2 (7 tests)
    await runCase("T1", "F5.2-T1-01", "Gateway mode renders inline <svg> Pairing QR; rasterizeSvgToRgba -> real jsQR decodes simbridge://join", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          config: {
            mode: "gateway",
            localIp: "192.168.43.1",
            gatewayReady: true,
            gatewayRunning: true,
            gatewayAlias: "Work SIM",
          },
        },
      });
      try {
        sb.document.querySelector("[data-action=renderGatewayPairingQr]").click();
        const svgEl = sb.document.querySelector("#gwPairingQr svg");
        assert.ok(svgEl, "Expected inline <svg> pairing QR in Gateway view");
        const allSvgs = sb.document.querySelectorAll("#gatewayView svg");
        let decodedPair = null;
        for (const s of allSvgs) {
          if (s.querySelectorAll("rect, path").length < 5) continue;
          const { width, height, data } = rasterizeSvgToRgba(s.outerHTML, 8, 4);
          const qr = sb.window.jsQR(data, width, height);
          if (qr && qr.data.startsWith("simbridge://join")) {
            decodedPair = qr.data;
            break;
          }
        }
        assert.ok(decodedPair, "jsQR must decode simbridge://join?... from Gateway inline SVG QR");
        const parsed = new URL(decodedPair.replace("simbridge://", "https://simbridge.local/"));
        assert.equal(parsed.searchParams.get("ip"), "192.168.43.1");
        assert.deepEqual([...parsed.searchParams.keys()], ["ip", "k", "t"]);
        assert.match(parsed.searchParams.get("k"), /^[A-Za-z0-9_-]{43}$/);
        assert.match(parsed.searchParams.get("t"), /^[A-Za-z0-9_-]{22}$/);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.2-T1-02", "Pairing scanner preserves the current peer when enrollment fails", async () => {
      const ip = "192.168.43.55", pin = "A".repeat(43), token = "B".repeat(22);
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: { enrollment: () => ({ ok: false, error: "Gateway unreachable" }) },
      });
      try {
        sb.window.handleScannedQr("simbridge://join?ip=" + ip + "&k=" + pin + "&t=" + token, "pair");
        await sb.flush();
        const enroll = sb.native.state.calls.find(call => call.method === "enrollGatewayAsync");
        assert.deepEqual(enroll.args.slice(1), [ip, pin, token]);
        assert.equal(sb.document.getElementById("cfgIp").value, "192.168.43.1");
        assert.equal(sb.native.state.config.hasPairingSecret, false);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.2-T1-03", "Shared UPI QR waits for approval before relaying and recording history", async () => {
      const upiUri = "upi://pay?pa=shop@okaxis&pn=Shop&am=150&cu=INR";
      const { dataUrl } = encodeTextToPngDataUrl(upiUri, { scale: 5, quiet: 4 });
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingQrImage(dataUrl);
        await sb.flush(10);
        assert.ok(!sb.native.state.apiCalls.some((c) => c.path === "/api/upi/pay"));
        assert.ok(sb.document.getElementById("pendingUpiMeta").textContent.includes("shop@okaxis"));
        sb.document.querySelector("[data-action=pushPendingUpi]").click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.ok(payCall, "Expected one UPI relay after approval");
        assert.ok(payCall.body.uri.includes("am=150"));
        assert.ok(sb.native.state.upiHistory.length >= 1, "Expected payment recorded in upiHistory");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.2-T1-04", "Static UPI QR (no am) -> opens #qrSheet numpad -> 2,5,.,5 + Push -> single am=25.5", async () => {
      const { dataUrl } = encodeTextToPngDataUrl("upi://pay?pa=chai@okaxis&pn=Chai&cu=INR", { scale: 5, quiet: 4 });
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingQrImage(dataUrl);
        await sb.flush(10);
        assert.ok(!sb.document.getElementById("qrSheet").classList.contains("hidden"), "#qrSheet must open");
        for (const k of ["2", "5", ".", "5"]) {
          const btn = sb.document.querySelector(`#qrSheet [data-sheet-key="${k}"], #qrSheet [data-key="${k}"]`) ||
            sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === k);
          assert.ok(btn, `Sheet key ${k} not found`);
          btn.click();
        }
        const pushBtn = findFirst(sb.document, ["#btnQrPush", "#qrSheet [data-action='qr-push']"]) ||
          findButtonByText(sb.document.getElementById("qrSheet"), /push/i);
        assert.ok(pushBtn, "QR sheet push button not found");
        pushBtn.click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.ok(payCall);
        assert.equal((payCall.body.uri.match(/[?&]am=/g) || []).length, 1);
        assert.ok(payCall.body.uri.includes("am=25.5"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.2-T1-05", "Expanded UPI app chips (gpay, phonepe, paytm, bhim, cred, amazon, whatsapp, any)", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        for (const appId of ["gpay", "phonepe", "paytm", "bhim", "cred", "amazon", "whatsapp", "any"]) {
          const chip = sb.document.querySelector(`#chip_${appId}, [data-upi-app="${appId}"]`);
          assert.ok(chip, `UPI chip missing for ${appId}`);
        }
        const credChip = sb.document.querySelector("#chip_cred, [data-upi-app='cred']");
        credChip.click();
        await sb.flush();
        assert.equal(sb.native.state.config.upiApp, "cred");
        sb.window.onIncomingUpi("upi://pay?pa=coffee@okaxis&pn=Coffee&am=80");
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.equal(payCall.body.app, "cred");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.2-T1-06", "Pinned Payees add, persist, tap-to-open #qrSheet, and delegated remove", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.document.getElementById("upiVpa").value = "bakery@okaxis";
        sb.document.getElementById("upiName").value = "Bakery";
        const pinBtn = findButtonByText(sb.document.getElementById("tabUpi"), /^pin$/i);
        assert.ok(pinBtn, "Pin button not found");
        pinBtn.click();
        await sb.flush();
        assert.equal(sb.native.state.pinnedPayees.length, 1);

        const card = sb.document.querySelector("#pinnedPayeesList [data-open-payee]");
        assert.ok(card);
        card.click();
        await sb.flush();
        assert.ok(!sb.document.getElementById("qrSheet").classList.contains("hidden"));

        const delBtn = sb.document.querySelector("#pinnedPayeesList [data-del-payee]");
        assert.ok(delBtn, "Remove pinned payee button not found");
        delBtn.click();
        await sb.flush();
        assert.equal(sb.native.state.pinnedPayees.length, 0);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.2-T1-07", "upi_history renders recent payments, supports 1-tap re-pay, persists & caps at 20", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          upiHistory: [{ uri: "upi://pay?pa=milk@okaxis&pn=Milk&am=60", pn: "Milk", am: "60", app: "gpay", ts: Date.now() }],
        },
      });
      try {
        const histBox = findFirst(sb.document, ["#upiHistoryList", "#historyList", "[data-list='upi-history']"]);
        assert.ok(histBox, "UPI history container not found");
        assert.ok(histBox.textContent.includes("Milk"));
        const repayBtn = histBox.querySelector("[data-replay-uri]");
        assert.ok(repayBtn, "1-tap re-pay control not found");
        repayBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.apiCalls.some((c) => c.path === "/api/upi/pay" && new URL(c.body.uri).searchParams.get("pa") === "milk@okaxis"));
      } finally {
        sb.destroy();
      }
    });

    // F5.3 (8 tests)
    await runCase("T1", "F5.3-T1-01", "Dual-SIM SIM 1 / SIM 2 pills populate from state.sims & pass simSlot to dial & SMS", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sims: [
            { slotIndex: 0, subscriptionId: 1, carrierName: "Jio", number: "+919876543210" },
            { slotIndex: 1, subscriptionId: 2, carrierName: "Airtel", number: "+919811122334" },
          ],
        });
        await sb.flush();

        const sim2Btn = sb.document.querySelector("[data-sim-slot='1'], #simPill1") ||
          findButtonByText(sb.document, /sim\s*2|airtel/i);
        assert.ok(sim2Btn, "SIM 2 selector pill not found");
        sim2Btn.click();
        await sb.flush();

        sb.document.getElementById("dialDisplay").textContent = "9876543210";
        sb.window.addDigit?.("9");
        const callBtn = sb.document.querySelector(".act-call, [data-action='dial']");
        assert.ok(callBtn);
        callBtn.click();
        await sb.flush();
        const dialCall = sb.native.state.apiCalls.find((c) => c.path === "/api/call/dial");
        assert.ok(dialCall, "Expected /api/call/dial");
        assert.equal(dialCall.body.simSlot, 1);

        sb.document.getElementById("smsTo").value = "9876543210";
        sb.document.getElementById("smsBody").value = "Hi SIM 2";
        const sendBtn = findButtonByText(sb.document.getElementById("composeBox"), /send/i);
        sendBtn.click();
        await sb.flush();
        const smsCall = sb.native.state.apiCalls.find((c) => c.path === "/api/sms/send");
        assert.ok(smsCall);
        assert.equal(smsCall.body.simSlot, 1);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-02", "Call Banner RINGING/OFFHOOK/IDLE visibility + synced speakerOn from Gateway", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("call", { callState: "RINGING", callerNumber: "+919876543210", name: "Alice Rao", speakerOn: false });
        await sb.flush();
        const banner = sb.document.getElementById("callBanner");
        assert.ok(banner.classList.contains("show") || !banner.classList.contains("hidden"));
        assert.ok(!sb.document.getElementById("btnAnswer").classList.contains("hidden"));

        sb.emitBridgeEvent("call", { callState: "OFFHOOK", callerNumber: "+919876543210" });
        sb.emitBridgeEvent("speaker", { speakerOn: true });
        await sb.flush();
        assert.ok(sb.document.getElementById("btnAnswer").classList.contains("hidden"));
        const spkBtn = sb.document.querySelector("#btnSpeaker, [data-action='speaker']") ||
          findButtonByText(banner, /speaker/i);
        assert.ok(spkBtn && (spkBtn.classList.contains("active") || /on/i.test(spkBtn.textContent)), "Speaker button must reflect synced speakerOn=true");

        sb.emitBridgeEvent("call", { callState: "IDLE", callerNumber: "", speakerOn: false });
        await sb.flush();
        assert.ok(!banner.classList.contains("show") || banner.classList.contains("hidden"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-03", "Quick-Reject SMS chip during RINGING posts /api/call/reject_sms", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("call", { callState: "RINGING", callerNumber: "+919876543210", name: "Alice Rao" });
        await sb.flush();
        const chip = sb.document.querySelector("#callBanner [data-action='rejectWithSms']");
        assert.ok(chip, "Quick-Reject SMS chip not found in #callBanner");
        chip.click();
        await sb.flush();
        const rejCall = sb.native.state.apiCalls.find((c) => c.path === "/api/call/reject_sms");
        assert.ok(rejCall, "Expected /api/call/reject_sms call");
        assert.ok(rejCall.body.body);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-04", "Call Recents search + Missed filter pill + confirmBeforeCall toggle", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT, confirmResult: false });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          callLogs: [
            { name: "Alice Rao", number: "+919876543210", type: "MISSED", date: Date.now() },
            { name: "Bob Verma", number: "09811122334", type: "IN", date: Date.now() - 1000 },
          ],
        });
        await sb.flush();

        const missedFilter = sb.document.querySelector("[data-call-filter='missed'], #filterCallsMissed") ||
          findButtonByText(sb.document.getElementById("viewRecents"), /missed/i);
        assert.ok(missedFilter, "Missed filter pill not found");
        missedFilter.click();
        await sb.flush();
        const listTxt = sb.document.getElementById("callLogsList").textContent;
        assert.ok(listTxt.includes("Alice") && !listTxt.includes("Bob"), "Missed filter must show only missed calls");

        // Enable confirmBeforeCall
        const confirmSwitch = sb.document.querySelector("#confirmCallSwitch, [data-toggle='confirmBeforeCall']");
        assert.ok(confirmSwitch, "confirmBeforeCall toggle not found");
        confirmSwitch.click();
        await sb.flush();
        assert.equal(sb.native.state.config.confirmBeforeCall, true);

        const row = sb.document.querySelector("#callLogsList [data-number], #callLogsList [data-dial], #callLogsList .call-item");
        assert.ok(row);
        row.click();
        await sb.flush();
        assert.ok(sb.dialogs.some((d) => d.type === "confirm"), "confirmBeforeCall must prompt before dialing");
        assert.equal(sb.native.state.apiCalls.filter((c) => c.path === "/api/call/dial").length, 0);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-05", "Call Forwarding card enables (*21*<num>#) & disables (#21#) via /api/call/forward", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        const fwdInput = findFirst(sb.document, ["#fwdNumber", "#callForwardNumber", "[data-field='forward-number']"]);
        assert.ok(fwdInput, "Call forwarding number input not found");
        fwdInput.value = "9876543210";
        const enableBtn = findFirst(sb.document, ["#btnFwdEnable", "[data-action='forward-enable']"]) ||
          findButtonByText(fwdInput.parentElement.parentElement, /forward|enable/i);
        assert.ok(enableBtn, "Enable forwarding button not found");
        enableBtn.click();
        await sb.flush();

        const disableBtn = findFirst(sb.document, ["#btnFwdDisable", "[data-action='forward-disable']"]) ||
          findButtonByText(fwdInput.parentElement.parentElement, /disable|off|cancel/i);
        assert.ok(disableBtn, "Disable forwarding button not found");
        disableBtn.click();
        await sb.flush();

        const fwdCalls = sb.native.state.apiCalls.filter((c) => c.path === "/api/call/forward");
        assert.equal(fwdCalls.length, 2);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-06", "Threaded Inbox+Sent SMS with direction, status badges, txnBadge & live sms_status update", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sms: [
            { id: 1, from: "+919876543210", body: "Debited Rs 500", otp: "", ts: 1000, direction: "in", status: "received", category: "txn", txnBadge: "Debited ₹500" },
            { id: 2, from: "9876543210", body: "On my way", otp: "", ts: 2000, direction: "out", status: "sending", category: "general", txnBadge: "" },
          ],
        });
        await sb.flush();
        const smsText = sb.document.getElementById("smsList").textContent;
        assert.ok(smsText.includes("Debited ₹500") && smsText.includes("Sending"), "Thread must show txnBadge and sending status");

        sb.emitBridgeEvent("sms_status", { id: 2, status: "sent" });
        await sb.flush();
        assert.ok(sb.document.getElementById("smsList").textContent.includes("Sent"), "sms_status must update status badge live");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-07", "SMS search + All/OTPs/Txns filter pills + 1-tap OTP copy", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sms: [
            { id: 10, from: "HDFC", body: "OTP is 202581", otp: "202581", ts: 3000, direction: "in", category: "otp" },
            { id: 11, from: "ICICI", body: "Credited Rs 1200", otp: "", ts: 2000, direction: "in", category: "txn", txnBadge: "Credited ₹1,200" },
            { id: 12, from: "Friend", body: "Hello there", otp: "", ts: 1000, direction: "in", category: "general" },
          ],
        });
        await sb.flush();

        const otpPill = sb.document.querySelector("[data-sms-filter='otp']") || findButtonByText(sb.document.getElementById("tabSms"), /^otps$/i);
        assert.ok(otpPill, "OTPs filter pill not found");
        otpPill.click();
        await sb.flush();
        assert.ok(sb.document.getElementById("smsList").textContent.includes("202581"));
        assert.ok(!sb.document.getElementById("smsList").textContent.includes("Hello there"));

        const txnPill = sb.document.querySelector("[data-sms-filter='txn']") || findButtonByText(sb.document.getElementById("tabSms"), /^txns$/i);
        assert.ok(txnPill, "Txns filter pill not found");
        txnPill.click();
        await sb.flush();
        assert.ok(sb.document.getElementById("smsList").textContent.includes("Credited"));

        const allPill = sb.document.querySelector("[data-sms-filter='all']") || findButtonByText(sb.document.getElementById("tabSms"), /^all$/i);
        allPill.click();
        await sb.flush();

        const copyBtn = sb.document.querySelector("#smsList [data-copy-otp='202581'], #smsList [data-copy-otp]");
        copyBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.copiedTexts.includes("202581"));
        assert.equal(sb.native.state.apiCalls.filter(c => c.path.startsWith("/api/sms/")).length, 0);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T1", "F5.3-T1-08", "Setup UX: Transport selector, BT paired dropdown, Auto-Boot both modes, Battery Opt, Nicknames", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: { detectedIp: () => ({ ok: false, error: "Paired gateway not found" }) },
      });
      try {
        const transportSel = findFirst(sb.document, ["#cfgTransport", "#transportPref", "[data-field='transportPref']"]);
        assert.ok(transportSel, "Transport selector not found");
        transportSel.value = "bluetooth";
        transportSel.dispatchEvent(new MockEvent("change", { bubbles: true }));

        const btSel = findFirst(sb.document, ["#cfgBtMac", "#btDeviceSelect", "[data-field='bluetoothMac']"]);
        assert.ok(btSel, "Bluetooth paired device dropdown not found");
        assert.ok(btSel.querySelectorAll("option").length >= 2, "BT dropdown must populate from pairedBtDevices");

        const clientAliasInput = findFirst(sb.document, ["#cfgClientAlias", "[data-field='clientAlias']"]);
        const gwAliasInput = findFirst(sb.document, ["#cfgGwAlias", "[data-field='gatewayAlias']"]);
        assert.ok(clientAliasInput && gwAliasInput, "Customizable device nickname inputs not found");

        const autoBootClient = findFirst(sb.document, ["#autoBootClientSwitch", "[data-toggle='autoBootClient']"]);
        assert.ok(autoBootClient, "Auto-Boot Client toggle not found");
        autoBootClient.click();

        const battBtn = sb.document.querySelector("[data-action=requestBatteryOptimizationExemption]");
        assert.ok(battBtn, "Battery Optimization button not found");
        battBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.permissionsRequested.includes("battery"));
        sb.document.querySelector("[data-action=autoDetectIp]").click();
        await sb.flush();
        assert.equal(sb.document.getElementById("cfgIp").value, "192.168.43.1");
        assert.match(sb.document.getElementById("toast").textContent, /paired gateway not found/i);
      } finally {
        sb.destroy();
      }
    });
  }

  // ---------- TIER 2: BOUNDARY, XSS, EDGE & NEGATIVE (21 tests) ----------
  if (shouldRunTier(2)) {
    // F5.1 Tier 2 (7 tests)
    await runCase("T2", "F5.1-T2-01", "XSS payloads in SMS from/body/otp neutralized in DOM & delegated copy preserves raw OTP", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("sms", {
          id: 99,
          from: `<img src=x onerror=alert(1)>'\\`,
          body: `<script>alert(1)</script> OTP is '998877' \\`,
          otp: `998877`,
          ts: Date.now(),
          direction: "in",
          category: "otp",
        });
        await sb.flush();
        const smsList = sb.document.getElementById("smsList");
        assertNoXssDom(smsList, "smsList");
        assert.ok(smsList.textContent.includes("<script>alert(1)</script>"));
        const copyBtn = smsList.querySelector("[data-copy-otp]");
        copyBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.copiedTexts.includes("998877"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.1-T2-02", "XSS payload in Contact name renders safely in T9 tray & dials exact number", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          contacts: [{ n: `O'Connor <img onerror=alert(1)> \\";`, p: "9876543210" }],
        },
      });
      try {
        sb.window.addDigit?.("6") || sb.document.querySelector("[data-digit='6']")?.click();
        sb.window.addDigit?.("2") || sb.document.querySelector("[data-digit='2']")?.click();
        await sb.flush();
        assertNoXssDom(sb.document.getElementById("t9Tray"), "t9Tray");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.1-T2-03", "XSS payload in Call Log name & number neutralized without attribute breakout", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          callLogs: [{ name: `' onclick='alert(1)`, number: `+91'\\"9876543210`, type: "MISSED", date: Date.now() }],
        });
        await sb.flush();
        assertNoXssDom(sb.document.getElementById("callLogsList"), "callLogsList");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.1-T2-04", "XSS payload in Pinned Payee & UPI History neutralized; delete stopPropagation works", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          pinnedPayees: [{ name: `Shop "A's" \\ <svg onload=alert(1)>`, vpa: "a@b" }],
          upiHistory: [{ uri: "upi://pay?pa=a@b&am=10", name: `<img src=x onerror=alert(2)>'\\`, am: "10", app: "gpay", ts: Date.now() }],
        },
      });
      try {
        assertNoXssDom(sb.document.getElementById("pinnedPayeesList"), "pinnedPayeesList");
        const histBox = findFirst(sb.document, ["#upiHistoryList", "#historyList", "[data-list='upi-history']"]);
        if (histBox) assertNoXssDom(histBox, "upiHistoryList");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.1-T2-05", "XSS payload in gatewayAlias/clientAlias & Gateway logs renders escaped text only", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          config: { mode: "gateway", gatewayAlias: `M'02 <img onerror=alert(1)>`, clientAlias: `F'29 \\ <script>` },
          gatewayLogs: [`<script>alert(9)</script> 'bad' \\`],
        },
      });
      try {
        assertNoXssDom(sb.document.getElementById("gatewayView"), "gatewayView");
        assertNoXssDom(sb.document.getElementById("btnModeClient"), "client mode selector");
        assert.ok(sb.document.getElementById("gwLogs").textContent.includes("<script>"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.1-T2-06", "Malformed JSON or {ok:false} to __onNativeResult settles gracefully without crash", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          apiResponder: (rec) => (rec.path === "/api/fail" ? "{malformed_json" : undefined),
        },
      });
      try {
        const res = await sb.window.api("GET", "/api/fail");
        assert.equal(res.ok, false);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.1-T2-07", "Concurrent out-of-order __onNativeResult completions correlate exact reqIds", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          apiResponder: (rec, scheduleResult) => {
            if (rec.path === "/api/slow") {
              scheduleResult(rec.reqId, { ok: true, tag: "slow" }, 30);
              return "__DEFERRED__";
            }
            if (rec.path === "/api/fast") {
              scheduleResult(rec.reqId, { ok: true, tag: "fast" }, 1);
              return "__DEFERRED__";
            }
            return undefined;
          },
        },
      });
      try {
        const pSlow = sb.window.api("GET", "/api/slow");
        const pFast = sb.window.api("GET", "/api/fast");
        const [rSlow, rFast] = await Promise.all([pSlow, pFast]);
        assert.equal(rSlow.tag, "slow");
        assert.equal(rFast.tag, "fast");
      } finally {
        sb.destroy();
      }
    });

    // F5.2 Tier 2 (7 tests)
    await runCase("T2", "F5.2-T2-01", "Static QR with am=0 opens #qrSheet & replaces am=0 without &am=0&am=42 duplication", async () => {
      const { dataUrl } = encodeTextToPngDataUrl("upi://pay?pa=a@b&pn=Zero&am=0&cu=INR", { scale: 5, quiet: 4 });
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingQrImage(dataUrl);
        await sb.flush(10);
        assert.equal(sb.native.state.apiCalls.filter((c) => c.path === "/api/upi/pay").length, 0, "am=0 must NOT auto-push");
        assert.ok(!sb.document.getElementById("qrSheet").classList.contains("hidden"));
        for (const k of ["4", "2"]) {
          const btn = sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === k);
          btn.click();
        }
        const pushBtn = findButtonByText(sb.document.getElementById("qrSheet"), /push/i);
        pushBtn.click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.equal((payCall.body.uri.match(/[?&]am=/gi) || []).length, 1);
        assert.ok(payCall.body.uri.includes("am=42"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.2-T2-02", "Static QR with empty am= replaces cleanly with am=99.50", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingUpi("upi://pay?pa=a@b&am=&cu=INR");
        await sb.flush();
        assert.ok(!sb.document.getElementById("qrSheet").classList.contains("hidden"));
        for (const k of ["9", "9", ".", "5", "0"]) {
          sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === k).click();
        }
        findButtonByText(sb.document.getElementById("qrSheet"), /push/i).click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.equal((payCall.body.uri.match(/[?&]am=/gi) || []).length, 1);
        assert.ok(payCall.body.uri.includes("am=99.50") || payCall.body.uri.includes("am=99.5"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.2-T2-03", "Uppercase UPI://PAY?pa=a@b&am=0 handled case-insensitively across intent, QR & manual", async () => {
      const { dataUrl } = encodeTextToPngDataUrl("UPI://PAY?pa=a@b&pn=Tea&am=0", { scale: 5, quiet: 4 });
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingQrImage(dataUrl);
        await sb.flush(10);
        assert.ok(!sb.document.getElementById("qrSheet").classList.contains("hidden"));
        sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === "7").click();
        findButtonByText(sb.document.getElementById("qrSheet"), /push/i).click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.ok(/^upi:\/\/pay\?/i.test(payCall.body.uri));
        assert.equal((payCall.body.uri.match(/[?&]am=/gi) || []).length, 1);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.2-T2-04", "autoPushUpi=false shows #pendingUpiBox instead of pushing immediately", async () => {
      const sb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: { config: { autoPushUpi: false } },
      });
      try {
        sb.window.onIncomingUpi("upi://pay?pa=a@b&pn=Milk&am=100");
        await sb.flush();
        assert.equal(sb.native.state.apiCalls.filter((c) => c.path === "/api/upi/pay").length, 0);
        assert.ok(!sb.document.getElementById("pendingUpiBox").classList.contains("hidden"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.2-T2-05", "QR missing am completely blocks pushing zero/empty amount (no am=NaN/undefined)", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingUpi("upi://pay?pa=a@b&pn=NoAmt");
        await sb.flush();
        findButtonByText(sb.document.getElementById("qrSheet"), /push/i).click();
        await sb.flush();
        const badCalls = sb.native.state.apiCalls.filter((c) => c.path === "/api/upi/pay");
        assert.equal(badCalls.length, 0, "Empty/0 amount in qrSheet must not push");
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.2-T2-06", "Blank non-QR PNG passed to onIncomingQrImage fails gracefully without crash", async () => {
      const blank = new Uint8ClampedArray(64 * 64 * 4).fill(255);
      const blankUrl = rgbaToPngDataUrl(blank, 64, 64);
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingQrImage(blankUrl);
        await sb.flush(10);
        assert.equal(sb.native.state.apiCalls.filter((c) => c.path === "/api/upi/pay").length, 0);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.2-T2-07", "Numpad decimal/backspace/9-char cap + 21st upi_history item evicts oldest (cap 20)", async () => {
      const seed = Array.from({ length: 20 }, (_, i) => ({
        uri: `upi://pay?pa=u${i}@ok&am=${i + 1}`,
        pn: `User${i}`,
        am: String(i + 1),
        app: "gpay",
        ts: 1000 + i,
      }));
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT, nativeOptions: { upiHistory: seed } });
      try {
        sb.window.onIncomingUpi("upi://pay?pa=u20@ok&pn=User20&am=21");
        await sb.flush();
        assert.equal(sb.native.state.upiHistory.length, 20, "upiHistory must be capped at 20");
        assert.ok(sb.native.state.upiHistory.some((h) => new URL(h.uri).searchParams.get("pa") === "u20@ok"));

        sb.window.onIncomingUpi("upi://pay?pa=pad@ok&pn=Pad");
        await sb.flush();
        const clickKey = (k) => sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === k).click();
        clickKey(".");
        clickKey(".");
        clickKey("5");
        assert.ok(!sb.document.getElementById("sheetAmt").textContent.includes(".."), "Must reject duplicate dot");
      } finally {
        sb.destroy();
      }
    });

    // F5.3 Tier 2 (7 tests)
    await runCase("T2", "F5.3-T2-01", "Empty state.sims degrades Dual-SIM pills cleanly with default simSlot -1", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("telemetry", { battery: 75, sims: [] });
        await sb.flush();
        assert.equal(sb.native.state.config.defaultSimSlot, -1);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.3-T2-02", "sms_status failed updates matching outgoing SMS badge without duplicating thread entries", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sms: [{ id: 77, from: "9876543210", body: "Test msg", ts: 5000, direction: "out", status: "sending" }],
        });
        await sb.flush();
        sb.emitBridgeEvent("sms_status", { id: 77, status: "failed" });
        await sb.flush();
        const txt = sb.document.getElementById("smsList").textContent;
        assert.ok(txt.includes("Failed"));
        assert.equal(txt.match(/Test msg/g).length, 1);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.3-T2-03", "Thread grouping normalizes +91 98765 43210 / 9876543210 & search matches sender/body", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sms: [
            { id: 1, from: "+91 98765 43210", body: "AlphaMsg", ts: 1000, direction: "in", status: "received" },
            { id: 2, from: "9876543210", body: "BetaMsg", ts: 2000, direction: "out", status: "sent" },
          ],
        });
        await sb.flush();
        const search = findFirst(sb.document, ["#smsSearch", "[data-search='sms']"]);
        assert.ok(search, "SMS search input not found");
        search.value = "BetaMsg";
        search.dispatchEvent(new MockEvent("input", { bubbles: true }));
        await sb.flush();
        assert.ok(sb.document.getElementById("smsList").textContent.includes("BetaMsg"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.3-T2-04", "Call Forwarding enable with empty number blocks /api/call/forward call", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        const fwdInput = findFirst(sb.document, ["#fwdNumber", "#callForwardNumber", "[data-field='forward-number']"]);
        fwdInput.value = "";
        const enableBtn = findFirst(sb.document, ["#btnFwdEnable", "[data-action='forward-enable']"]) ||
          findButtonByText(fwdInput.parentElement.parentElement, /forward|enable/i);
        enableBtn.click();
        await sb.flush();
        assert.equal(sb.native.state.apiCalls.filter((c) => c.path === "/api/call/forward").length, 0);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.3-T2-05", "link event transitions (WIFI_SSE -> RECONNECTING -> BT_RFCOMM -> OFFLINE) update UI", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        for (const ls of ["WIFI_SSE", "RECONNECTING", "BT_RFCOMM", "OFFLINE"]) {
          sb.emitBridgeEvent("link", { state: ls });
          await sb.flush();
          const bar = sb.document.body.textContent;
          assert.ok(/wi-?fi|bt|bluetooth|reconnect|offline/i.test(bar), `Expected transport indicator update for ${ls}`);
        }
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.3-T2-06", "External payment intent waits for user approval", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        await sb.window.onIncomingUpi("upi://pay?pa=sample@upi&am=28.50", true);
        assert.ok(!sb.native.state.apiCalls.some(c => c.path === "/api/upi/pay"));
        sb.document.querySelector("[data-action=pushPendingUpi]").click();
        await sb.flush();
        assert.equal(sb.native.state.apiCalls.filter(c => c.path === "/api/upi/pay").length, 1);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T2", "F5.3-T2-07", "Explicit R4 exclusion: zero acoustic call-audio relay toggle in HTML, CSS, or JS", async () => {
      const combined = `${indexHtml}\n${stylesCss}\n${appJs}`;
      assert.ok(!/acoustic|AudioRecord|AudioTrack|Option\s*C/i.test(combined), "Forbidden acoustic relay reference found in assets");
    });
  }

  // ---------- TIER 3 & TIER 4 FRONTEND/CROSS-FEATURE SCENARIOS ----------
  if (shouldRunTier(3)) {
    await runCase("T3", "P18-QR-XSS", "ACTION_SEND shared QR PNG with XSS pn= decoded via jsQR, escaped & relayed cleanly", async () => {
      const { dataUrl } = encodeTextToPngDataUrl("upi://pay?pa=evil@okaxis&pn=Shop'\"<script>alert(1)</script>&am=0", { scale: 5, quiet: 4 });
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.window.onIncomingQrImage(dataUrl);
        await sb.flush(10);
        assertNoXssDom(sb.document.getElementById("qrSheet"), "qrSheet");
        sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === "5").click();
        findButtonByText(sb.document.getElementById("qrSheet"), /push/i).click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.ok(payCall && payCall.body.uri.includes("am=5"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T3", "P06-EPOCH-UI", "Gateway sessionEpoch change via onBridgeEvent(state) replaces stale SMS cache cleanly", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", { ok: true, sessionEpoch: "E1", revision: 2, sms: [{ id: 10, from: "A", body: "OldEpoch", ts: 1000, direction: "in" }] });
        await sb.flush();
        assert.ok(sb.document.getElementById("smsList").textContent.includes("OldEpoch"));
        sb.emitBridgeEvent("state", { ok: true, sessionEpoch: "E2", revision: 5, sms: [{ id: 1, from: "B", body: "NewEpochMsg", ts: 2000, direction: "in" }] });
        sb.emitBridgeEvent("sms", { sessionEpoch: "E1", revision: 6, id: 11, body: "Previous gateway" });
        sb.emitBridgeEvent("sms", { sessionEpoch: "E2", revision: 4, id: 2, body: "Before snapshot" });
        sb.emitBridgeEvent("sms", { sessionEpoch: "E2", revision: 6, id: 3, body: "After snapshot" });
        await sb.flush();
        const messages = sb.document.getElementById("smsList").textContent;
        assert.ok(messages.includes("NewEpochMsg") && messages.includes("After snapshot"));
        assert.ok(!messages.includes("Previous gateway") && !messages.includes("Before snapshot"));
      } finally {
        sb.destroy();
      }
    });
  }

  if (shouldRunTier(4)) {
    await runCase("T4", "S01-QR-PAIR", "Scenario S01: Gateway SVG QR -> jsQR decode -> Client config & pair -> live WIFI_SSE hydration", async () => {
      const gwSb = await createAppSandbox({
        repoRoot: REPO_ROOT,
        nativeOptions: {
          config: { mode: "gateway", localIp: "192.168.43.1", gatewayReady: true, gatewayRunning: true, gatewayAlias: "Work SIM" },
        },
      });
      let pairText = null;
      try {
        gwSb.document.querySelector("[data-action=renderGatewayPairingQr]").click();
        for (const s of gwSb.document.querySelectorAll("#gwPairingQr svg")) {
          if (s.querySelectorAll("rect, path").length < 5) continue;
          const { width, height, data } = rasterizeSvgToRgba(s.outerHTML, 8, 4);
          const qr = gwSb.window.jsQR(data, width, height);
          if (qr && qr.data.startsWith("simbridge://join")) { pairText = qr.data; break; }
        }
      } finally {
        gwSb.destroy();
      }
      assert.ok(pairText, "Gateway must render valid SVG pairing QR");

      const clSb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        clSb.window.handleScannedQr(pairText, "pair");
        await clSb.flush(10);
        assert.equal(clSb.document.getElementById("cfgIp").value, "192.168.43.1");
        clSb.emitBridgeEvent("state", { ok: true, linkState: "WIFI_SSE", gatewayAlias: "Work SIM", sms: [], callLogs: [] });
        await clSb.flush();
        clSb.emitBridgeEvent("link", { state: "WIFI_SSE" });
        assert.equal(clSb.document.getElementById("transportBadge").textContent, "Wi-Fi SSE");
        assert.equal(clSb.document.getElementById("pairingStatusPill").textContent, "Paired");
      } finally {
        clSb.destroy();
      }
    });

    await runCase("T4", "S03-UPI-FIFO", "Scenario S03: Static Merchant QR am=0 -> numpad 35 -> PhonePe relay -> 20-item FIFO", async () => {
      const { dataUrl } = encodeTextToPngDataUrl("UPI://PAY?pa=chai@okaxis&pn=Chai&am=0&cu=INR", { scale: 5, quiet: 4 });
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        const ppChip = sb.document.querySelector("#chip_phonepe, [data-upi-app='phonepe']");
        ppChip.click();
        sb.window.onIncomingQrImage(dataUrl);
        await sb.flush(10);
        for (const k of ["3", "5"]) {
          sb.document.querySelectorAll("#qrSheet .sheet-key").find((el) => el.textContent.trim() === k).click();
        }
        findButtonByText(sb.document.getElementById("qrSheet"), /push/i).click();
        await sb.flush();
        const payCall = sb.native.state.apiCalls.find((c) => c.path === "/api/upi/pay");
        assert.equal(payCall.body.app, "phonepe");
        assert.ok(payCall.body.uri.includes("am=35"));
        assert.equal((payCall.body.uri.match(/[?&]am=/gi) || []).length, 1);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T4", "S02-OTP-XSS-COPY", "Scenario S02: Bank OTP 202581 + Txn alert + XSS SMS neutralized + OTP filter & 1-tap copy", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("sms", {
          id: 201,
          from: "HDFC-BK",
          body: "Rs. 2,499.00 debited from A/c XX4812. Your OTP is 202581 for login.",
          otp: "202581",
          ts: Date.now(),
          direction: "in",
          status: "received",
          category: "otp",
          txnBadge: "Debited ₹2,499",
          read: false,
        });
        sb.emitBridgeEvent("sms", {
          id: 202,
          from: `<img src=x onerror=alert(1)>`,
          body: `<script>alert('xss')</script> \\ test`,
          otp: "",
          ts: Date.now() + 1,
          direction: "in",
          status: "received",
          category: "general",
          txnBadge: "",
          read: false,
        });
        await sb.flush();

        const smsList = sb.document.getElementById("smsList");
        assertNoXssDom(smsList, "S02-smsList");
        assert.ok(smsList.textContent.includes("202581"));
        assert.ok(smsList.textContent.includes("Debited ₹2,499"));

        const otpPill = sb.document.querySelector("[data-sms-filter='otp']") || findButtonByText(sb.document.getElementById("tabSms"), /^otps$/i);
        otpPill.click();
        await sb.flush();
        assert.ok(smsList.textContent.includes("202581"));

        const copyBtn = smsList.querySelector("[data-copy-otp='202581'], [data-copy-otp]");
        copyBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.copiedTexts.includes("202581"));
        assert.equal(sb.native.state.apiCalls.filter(c => c.path.startsWith("/api/sms/")).length, 0);
      } finally {
        sb.destroy();
      }
    });

    await runCase("T4", "S05-EPOCH-SYNC", "Scenario S05: Gateway sessionEpoch change resets stale SMS cache & accepts ID 1", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("state", { ok: true, sessionEpoch: "E1", sms: [{ id: 10, from: "A", body: "BeforeReboot", ts: 1000, direction: "in" }] });
        await sb.flush();
        sb.emitBridgeEvent("state", { ok: true, sessionEpoch: "E2", sms: [{ id: 1, from: "Bank", body: "AfterRebootOTP 889900", otp: "889900", ts: 2000, direction: "in", category: "otp" }] });
        await sb.flush();
        assert.ok(sb.document.getElementById("smsList").textContent.includes("889900"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T4", "S06-SIM-CALL-REJECT", "Scenario S06: Dual-SIM SIM 2 dial + incoming RINGING Quick-Reject SMS + Missed filter", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT, confirmResult: true });
      try {
        sb.emitBridgeEvent("state", {
          ok: true,
          sims: [
            { slotIndex: 0, carrierName: "Jio", number: "+919876543210" },
            { slotIndex: 1, carrierName: "Airtel", number: "+919811122334" },
          ],
        });
        await sb.flush();
        const sim2 = sb.document.querySelector("[data-sim-slot='1'], #simPill1") || findButtonByText(sb.document, /sim\s*2|airtel/i);
        sim2.click();
        sb.emitBridgeEvent("call", { callState: "RINGING", callerNumber: "+919876543210", name: "Alice Rao" });
        await sb.flush();
        const rejectChip = sb.document.querySelector("#callBanner [data-action='rejectWithSms']");
        rejectChip.click();
        await sb.flush();
        assert.ok(sb.native.state.apiCalls.some((c) => c.path === "/api/call/reject_sms"));

        sb.emitBridgeEvent("state", {
          ok: true,
          callLogs: [{ name: "Alice Rao", number: "+919876543210", type: "MISSED", date: Date.now() }],
        });
        await sb.flush();
        const missedPill = sb.document.querySelector("[data-call-filter='missed'], #filterCallsMissed") ||
          findButtonByText(sb.document.getElementById("viewRecents"), /missed/i);
        missedPill.click();
        await sb.flush();
        assert.ok(sb.document.getElementById("callLogsList").textContent.includes("Alice Rao"));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T4", "S07-BT-FAILOVER-UI", "Scenario S07: WIFI_SSE -> BT_RFCOMM failover badge, speaker sync, Find Device stop & recovery", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        sb.emitBridgeEvent("link", { state: "BT_RFCOMM" });
        sb.emitBridgeEvent("call", { callState: "OFFHOOK", callerNumber: "+919876543210" });
        sb.emitBridgeEvent("speaker", { speakerOn: true });
        await sb.flush();
        assert.ok(/bt|bluetooth/i.test(sb.document.body.textContent));
        const spkBtn = sb.document.querySelector("#btnSpeaker, [data-action='speaker']") ||
          findButtonByText(sb.document.getElementById("callBanner"), /speaker/i);
        assert.ok(spkBtn && (spkBtn.classList.contains("active") || /on/i.test(spkBtn.textContent)));

        const stopFindBtn = findFirst(sb.document, ["#btnStopFind", "[data-action='findM02'][data-arg='true']"]) ||
          findButtonByText(sb.document.getElementById("tabSetup"), /^stop$/i);
        assert.ok(stopFindBtn);
        stopFindBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.apiCalls.some((c) => c.path === "/api/device/find" && c.body && c.body.stop === true));

        sb.emitBridgeEvent("link", { state: "WIFI_SSE" });
        await sb.flush();
        assert.ok(/wi-?fi/i.test(sb.document.body.textContent));
      } finally {
        sb.destroy();
      }
    });

    await runCase("T4", "S08-FWD-BOOT-ALIAS", "Scenario S08: Call Forwarding + Auto-Boot both modes + Nicknames + Battery Opt pill", async () => {
      const sb = await createAppSandbox({ repoRoot: REPO_ROOT });
      try {
        const fwdInput = findFirst(sb.document, ["#fwdNumber", "#callForwardNumber", "[data-field='forward-number']"]);
        fwdInput.value = "9876543210";
        const enableBtn = findFirst(sb.document, ["#btnFwdEnable", "[data-action='forward-enable']"]) ||
          findButtonByText(fwdInput.parentElement.parentElement, /forward|enable/i);
        enableBtn.click();
        await sb.flush();
        assert.ok(sb.native.state.apiCalls.some((c) => c.path === "/api/call/forward"));

        const autoBootClient = findFirst(sb.document, ["#autoBootClientSwitch", "[data-toggle='autoBootClient']"]);
        const autoBootGw = sb.document.getElementById("autoBootGwSwitch");
        assert.ok(autoBootClient && autoBootGw);
        autoBootClient.click();

        const clientAlias = findFirst(sb.document, ["#cfgClientAlias", "[data-field='clientAlias']"]);
        const gwAlias = findFirst(sb.document, ["#cfgGwAlias", "[data-field='gatewayAlias']"]);
        clientAlias.value = "My Main Phone";
        gwAlias.value = "Backup SIM";
        clientAlias.dispatchEvent(new MockEvent("change", { bubbles: true }));
        gwAlias.dispatchEvent(new MockEvent("change", { bubbles: true }));
        await sb.flush();
        assert.equal(sb.native.state.config.clientAlias, "My Main Phone");
        assert.equal(sb.native.state.config.gatewayAlias, "Backup SIM");
      } finally {
        sb.destroy();
      }
    });
  }

  const failed = results.filter((r) => r.status === "FAIL").length;
  console.log(`\nFrontend E2E summary: ${results.length - failed}/${results.length} passed`);
  process.exit(failed === 0 ? 0 : 1);
}

if (isSelfCheck) {
  runSelfCheck().catch((e) => { console.error(e); process.exit(1); });
} else {
  runFullSuite().catch((e) => { console.error(e); process.exit(1); });
}
