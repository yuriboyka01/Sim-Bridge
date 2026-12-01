import assert from "node:assert/strict";
import path from "node:path";
import test from "node:test";
import { createAppSandbox } from "./dom_sandbox.mjs";

const repoRoot = path.resolve(import.meta.dirname, "../..");

test("open a conversation and reply through the selected SIM", async () => {
  const app = await createAppSandbox({ repoRoot });
  try {
    const { document } = app;
    document.getElementById("navSms").click();
    assert.equal(document.getElementById("tabSms").classList.contains("hidden"), false);

    app.emitBridgeEvent("sms", { id: 1, from: "+91 98765-43210", body: "Hello", direction: "in" });
    app.emitBridgeEvent("sms", { id: 2, from: "+919876543210", body: "Earlier reply", direction: "out", status: "sent" });
    app.emitBridgeEvent("sms", { id: 3, from: "BANK", body: "Code 445566", otp: "445566", direction: "in" });
    const list = document.getElementById("smsList");
    list.querySelector("[data-copy-otp]").click();
    assert.equal(app.native.state.copiedTexts.at(-1), "445566");
    list.querySelector("[data-sms-thread]").click();
    assert.equal(list.querySelectorAll(".sms-item").length, 2);
    assert.match(list.textContent, /Hello/);
    assert.match(list.textContent, /Earlier reply/);
    assert.doesNotMatch(list.textContent, /Code 445566/);

    app.emitBridgeEvent("state", {
      ok: true,
      sms: [
        { id: 1, from: "+91 98765-43210", body: "Hello", direction: "in" },
        { id: 2, from: "+919876543210", body: "Earlier reply", direction: "out", status: "sent" },
      ],
      sims: [{ slotIndex: 0, carrierName: "Jio" }, { slotIndex: 1, carrierName: "Airtel" }],
    });
    document.querySelector("[data-action='replySms']").click();
    assert.equal(document.getElementById("smsTo").value, "+919876543210");
    document.querySelector("#simBarSms [data-sim-slot='1']").click();
    document.getElementById("smsBody").value = "On my way";
    const send = document.getElementById("btnSendSms");
    send.click();
    send.click();
    await app.flush();

    const requests = app.native.state.apiCalls.filter(call => call.path === "/api/sms/send");
    assert.equal(requests.length, 1);
    assert.deepEqual(requests[0].body, { to: "+919876543210", body: "On my way", simSlot: 1 });
    assert.equal(document.getElementById("smsBody").value, "");
    assert.match(document.getElementById("toast").textContent, /submitted/);
    app.emitBridgeEvent("sms_status", { id: 2, status: "failed" });
    assert.match(list.querySelector(".sms-status").textContent, /Failed/);
  } finally {
    app.destroy();
  }
});

test("keep a new message draft when the gateway rejects a send", async () => {
  const app = await createAppSandbox({ repoRoot });
  try {
    app.native.state.apiResponder = call => call.path === "/api/sms/send"
      ? { ok: false, error: "Gateway disconnected" }
      : undefined;
    const { document } = app;
    document.querySelector("[data-action='composeNewSms']").click();
    document.getElementById("smsTo").value = "9876543210";
    const message = document.getElementById("smsBody");
    message.value = "Keep this draft";
    const send = document.getElementById("btnSendSms");
    send.click();
    await app.flush();
    assert.equal(send.disabled, false);
    assert.equal(message.value, "Keep this draft");
    assert.match(document.getElementById("toast").textContent, /Gateway disconnected/);
    document.querySelector("[data-action='closeSmsCompose']").click();
    document.querySelector("[data-action='composeNewSms']").click();
    assert.equal(document.getElementById("smsTo").value, "9876543210");
    assert.equal(message.value, "Keep this draft");
  } finally {
    app.destroy();
  }
});
