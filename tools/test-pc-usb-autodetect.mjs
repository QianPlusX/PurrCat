import assert from "node:assert/strict";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";

import {createComputerUseHub} from "../runtime/computer-use-hub.mjs";
import {createPcAgentApp} from "../pc-agent/galiais-pc-agent.mjs";
import {parseAdbTrackPayload} from "../pc-agent/usb-watcher.mjs";

export async function testPcUsbAutodetect() {
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), "galiais-pc-usb-test-"));
  try {
    // 1. ADB host:track-devices parser
    const parsedAdb = parseAdbTrackPayload("SER123\tdevice\r\nEMU01\toffline\nBADLINE\n");
    assert.equal(parsedAdb.size, 2);
    assert.equal(parsedAdb.get("SER123"), "device");
    assert.equal(parsedAdb.get("EMU01"), "offline");
    assert.equal(parseAdbTrackPayload("").size, 0);

    // 2. Node PC Agent /usb-hello loopback discovery + never exposes token
    const usbToken = "usb-auto-token-256bit-test-value";
    const usbAgent = createPcAgentApp({
      host: "127.0.0.1",
      port: 0,
      token: usbToken,
      pairId: "usb-pair-test-1",
      permissionLevel: "operate",
      ephemeralConfig: true,
      noUsbWatch: true,
      configDir: path.join(tmp, "usb-pc-cfg"),
    });
    const startedUsb = await usbAgent.start();
    try {
      const helloRes = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-hello`);
      assert.equal(helloRes.status, 200);
      const helloText = await helloRes.text();
      assert.equal(helloText.includes(usbToken), false, "/usb-hello must NEVER leak token");
      const helloJson = JSON.parse(helloText);
      assert.equal(helloJson.magic, "GALIAIS_USB_V1");
      assert.equal(helloJson.pairId, "usb-pair-test-1");
      assert.equal(helloJson.port, startedUsb.port);
      assert.equal(helloJson.usbAutoPair, true);

      // 2b. /usb-pair-token requires POST + X-Galiais-Usb-Pair header + no Origin/proxy headers
      const badMethod = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`);
      assert.equal(badMethod.status, 405);
      const noHdr = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`, {method: "POST"});
      assert.equal(noHdr.status, 403);
      const withOrigin = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`, {
        method: "POST",
        headers: {"x-galiais-usb-pair": "1", origin: "http://evil.example"},
      });
      assert.equal(withOrigin.status, 403);
      const withProxy = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`, {
        method: "POST",
        headers: {"x-galiais-usb-pair": "1", "x-forwarded-for": "192.168.1.99"},
      });
      assert.equal(withProxy.status, 403);

      // 3. Computer Use Hub discover_usb detects unpaired PC first (still without token in discover_usb)
      const hubHome = path.join(tmp, "usb-hub-home");
      await fsp.mkdir(hubHome, {recursive: true});
      const events = [];
      const hub = createComputerUseHub({home: hubHome, onNotify: (m, p) => events.push({m, p})});

      const unpaired = await hub.execute("hosts", {action: "discover_usb", ports: [startedUsb.port]});
      assert.equal(unpaired.ok, true);
      assert.equal(unpaired.hosts.length, 1);
      assert.equal(unpaired.hosts[0].matchedHostId, "");
      assert.equal(unpaired.hosts[0].verified, false);
      assert.equal(unpaired.hosts[0].usbAutoPair, true);
      assert.equal(JSON.stringify(unpaired).includes(usbToken), false, "discover_usb must never expose raw token");
      assert.equal(events.some(e => e.m === "computerUse/usbDetected"), true);

      // 3b. usb_fetch_token claims & HMAC-verifies pairing token over USB loopback for auto-fill
      const fetched = await hub.execute("hosts", {action: "usb_fetch_token", port: startedUsb.port, pairId: "usb-pair-test-1"});
      assert.equal(fetched.ok, true);
      assert.equal(fetched.verified, true);
      assert.equal(fetched.host.transport, "usb");
      assert.equal(fetched.host.address, "127.0.0.1");
      assert.equal(fetched.host.token, usbToken);

      // 3c. usb_auto_pair saves & verifies USB host in one step without manual token entry
      const autoPaired = await hub.execute("hosts", {action: "usb_auto_pair", port: startedUsb.port, name: "USB 一键电脑"});
      assert.equal(autoPaired.ok, true);
      assert.equal(autoPaired.verified, true);
      assert.equal(autoPaired.host.transport, "usb");
      assert.equal(autoPaired.host.hasToken, true);
      assert.equal(autoPaired.host.token, undefined, "usb_auto_pair response must redact token");
      const autoPairedPing = await hub.execute("hosts", {action: "ping", hostId: autoPaired.host.id});
      assert.equal(autoPairedPing.ok, true);
      assert.equal(autoPairedPing.via, "usb(adb-reverse)");
      await hub.execute("hosts", {action: "remove", hostId: autoPaired.host.id});

      // 4. Register a LAN host (unreachable LAN IP 198.51.100.10) with matching pairId & token -> discover_usb verifies via HMAC & enables usb(auto) fast-path!
      await hub.execute("hosts", {
        action: "add",
        id: "office-pc",
        name: "办公室电脑",
        transport: "lan",
        address: "198.51.100.10",
        port: startedUsb.port,
        pairId: "usb-pair-test-1",
        token: usbToken,
      });
      const paired = await hub.execute("hosts", {action: "discover_usb", ports: [startedUsb.port]});
      assert.equal(paired.ok, true);
      assert.equal(paired.hosts.length, 1);
      assert.equal(paired.hosts[0].matchedHostId, "office-pc");
      assert.equal(paired.hosts[0].verified, true);
      assert.deepEqual(paired.matchedHostIds, ["office-pc"]);

      // 5. Subsequent ping on the LAN-configured host seamlessly routes via usb(auto)!
      const autoPing = await hub.execute("hosts", {action: "ping", hostId: "office-pc"});
      assert.equal(autoPing.ok, true);
      assert.equal(autoPing.via, "usb(auto)");
      assert.equal(autoPing.remote.pairId, "usb-pair-test-1");
      const original = await hub.execute("hosts", {action: "list"});
      await assert.rejects(hub.execute("hosts", {
        action: "add", createOnly: true, id: "office-pc", name: "other", token: "different",
      }), /已存在/);
      assert.deepEqual(await hub.execute("hosts", {action: "list"}), original);
      await hub.execute("hosts", {action: "update", id: "office-pc", address: "127.0.0.1"});
      const direct = await hub.execute("hosts", {action: "ping", hostId: "office-pc"});
      assert.equal(direct.via, "lan");
      await hub.execute("hosts", {action: "remove", hostId: "office-pc"});
      await assert.rejects(hub.execute("hosts", {
        action: "update", id: "office-pc", token: usbToken, transport: "usb",
      }), /不存在/);
    } finally {
      await usbAgent.stop();
    }
  } finally {
    await fsp.rm(tmp, {recursive: true, force: true});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testPcUsbAutodetect();
  console.log("PC_USB_AUTODETECT_TESTS_PASSED");
}
