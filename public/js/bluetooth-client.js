/**
 * Frontend Web Bluetooth (BLE GATT Central) transport client.
 * - Uses MTU-safe chunked JSON framing matching lib/bluetooth-transport.js.
 * - Requires a Secure Context (https:// or http://localhost) and Chromium browser.
 */
(function (global) {
  "use strict";

  const SERVICE_UUID = "7f8b0001-4c9a-4e2d-9b11-574946494348";
  const RX_CHAR_UUID = "7f8b0002-4c9a-4e2d-9b11-574946494348";
  const TX_CHAR_UUID = "7f8b0003-4c9a-4e2d-9b11-574946494348";

  let device = null;
  let rxChar = null;
  let txChar = null;
  let connected = false;
  let messageHandler = null;
  let statusHandler = null;
  let lineBuf = "";
  const pending = new Map();

  function utf8ToBase64(bytes) {
    let bin = "";
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }

  function base64ToBytes(b64) {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function encodeChunks(obj, maxChunkBytes = 120) {
    const bytes = new TextEncoder().encode(JSON.stringify(obj));
    const tag = Math.random().toString(36).slice(2, 8);
    const total = Math.max(1, Math.ceil(bytes.length / maxChunkBytes));
    const frames = [];
    for (let i = 0; i < total; i++) {
      const slice = bytes.slice(i * maxChunkBytes, (i + 1) * maxChunkBytes);
      frames.push(new TextEncoder().encode(`${tag}:${i}/${total}:${utf8ToBase64(slice)}\n`));
    }
    return frames;
  }

  function handleIncomingBytes(uint8) {
    lineBuf += new TextDecoder().decode(uint8);
    let nl;
    while ((nl = lineBuf.indexOf("\n")) !== -1) {
      const line = lineBuf.slice(0, nl).trim();
      lineBuf = lineBuf.slice(nl + 1);
      if (!line) continue;
      const c1 = line.indexOf(":");
      const c2 = line.indexOf(":", c1 + 1);
      if (c1 === -1 || c2 === -1) continue;
      const tag = line.slice(0, c1);
      const [idxStr, totalStr] = line.slice(c1 + 1, c2).split("/");
      const idx = Number(idxStr);
      const total = Number(totalStr);
      const b64 = line.slice(c2 + 1);
      if (!Number.isInteger(idx) || !Number.isInteger(total) || total < 1) continue;

      let entry = pending.get(tag);
      if (!entry) {
        entry = { total, parts: new Map() };
        pending.set(tag, entry);
      }
      entry.parts.set(idx, b64);
      if (entry.parts.size === entry.total) {
        pending.delete(tag);
        const chunks = [];
        let totalLen = 0;
        for (let i = 0; i < entry.total; i++) {
          const b = base64ToBytes(entry.parts.get(i) || "");
          chunks.push(b);
          totalLen += b.length;
        }
        const merged = new Uint8Array(totalLen);
        let offset = 0;
        for (const c of chunks) {
          merged.set(c, offset);
          offset += c.length;
        }
        try {
          const parsed = JSON.parse(new TextDecoder().decode(merged));
          if (typeof messageHandler === "function") messageHandler(parsed);
        } catch {}
      }
    }
  }

  function isSupported() {
    return Boolean(global.navigator && global.navigator.bluetooth);
  }

  async function connect() {
    if (!isSupported()) {
      throw new Error(
        "Web Bluetooth requires Chrome/Edge on Desktop or Android over HTTPS or localhost."
      );
    }
    device = await global.navigator.bluetooth.requestDevice({
      filters: [{ services: [SERVICE_UUID] }],
    });
    device.addEventListener("gattserverdisconnected", () => {
      connected = false;
      rxChar = null;
      txChar = null;
      if (typeof statusHandler === "function") statusHandler(false);
    });
    const server = await device.gatt.connect();
    const service = await server.getPrimaryService(SERVICE_UUID);
    rxChar = await service.getCharacteristic(RX_CHAR_UUID);
    txChar = await service.getCharacteristic(TX_CHAR_UUID);
    await txChar.startNotifications();
    txChar.addEventListener("characteristicvaluechanged", (e) => {
      const val = e.target.value;
      if (val) handleIncomingBytes(new Uint8Array(val.buffer));
    });
    connected = true;
    if (typeof statusHandler === "function") statusHandler(true, device.name || "Bluetooth Host");
    return device.name || "Bluetooth Host";
  }

  function disconnect() {
    if (device && device.gatt && device.gatt.connected) {
      device.gatt.disconnect();
    }
    connected = false;
    if (typeof statusHandler === "function") statusHandler(false);
  }

  async function send(obj) {
    if (!connected || !rxChar) return false;
    const frames = encodeChunks(obj);
    for (const frame of frames) {
      await rxChar.writeValue(frame);
    }
    return true;
  }

  global.BluetoothTransport = {
    isSupported,
    isConnected: () => connected,
    connect,
    disconnect,
    send,
    onMessage: (fn) => { messageHandler = fn; },
    onStatusChange: (fn) => { statusHandler = fn; },
    getDeviceName: () => (device && device.name) || null,
  };
})(window);
