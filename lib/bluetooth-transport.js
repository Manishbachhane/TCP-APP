/**
 * Modular Bluetooth (BLE GATT) transport bridge for wifi-chat.
 * - Provides MTU-safe chunked JSON framing (header + chunks) so messages/reactions/game
 *   events fit within standard BLE ATT payloads (default 180 bytes).
 * - Gracefully falls back when native BLE peripheral bindings (@abandonware/bleno)
 *   or Bluetooth hardware are unavailable.
 */

const SERVICE_UUID = "7f8b0001-4c9a-4e2d-9b11-574946494348";
const RX_CHAR_UUID = "7f8b0002-4c9a-4e2d-9b11-574946494348";
const TX_CHAR_UUID = "7f8b0003-4c9a-4e2d-9b11-574946494348";

function encodeChunks(obj, maxChunkBytes = 180) {
  const json = JSON.stringify(obj);
  const buf = Buffer.from(json, "utf8");
  const msgTag = Math.random().toString(36).slice(2, 8);
  const total = Math.max(1, Math.ceil(buf.length / maxChunkBytes));
  const frames = [];
  for (let i = 0; i < total; i++) {
    const slice = buf.subarray(i * maxChunkBytes, (i + 1) * maxChunkBytes).toString("base64");
    // Compact frame: <tag>:<idx>/<total>:<b64>\n
    frames.push(Buffer.from(`${msgTag}:${i}/${total}:${slice}\n`, "utf8"));
  }
  return frames;
}

function createChunkAssembler(onMessage) {
  const pending = new Map(); // tag -> { total, parts: Map<idx, string>, ts }
  let lineBuf = "";

  function feed(chunk) {
    lineBuf += Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
    let nl;
    while ((nl = lineBuf.indexOf("\n")) !== -1) {
      const line = lineBuf.slice(0, nl).trim();
      lineBuf = lineBuf.slice(nl + 1);
      if (!line) continue;
      const firstColon = line.indexOf(":");
      const secondColon = line.indexOf(":", firstColon + 1);
      if (firstColon === -1 || secondColon === -1) continue;
      const tag = line.slice(0, firstColon);
      const meta = line.slice(firstColon + 1, secondColon);
      const b64 = line.slice(secondColon + 1);
      const [idxStr, totalStr] = meta.split("/");
      const idx = Number(idxStr);
      const total = Number(totalStr);
      if (!Number.isInteger(idx) || !Number.isInteger(total) || total < 1) continue;

      let entry = pending.get(tag);
      if (!entry) {
        entry = { total, parts: new Map(), ts: Date.now() };
        pending.set(tag, entry);
      }
      entry.parts.set(idx, b64);

      if (entry.parts.size === entry.total) {
        pending.delete(tag);
        const ordered = [];
        for (let i = 0; i < entry.total; i++) {
          ordered.push(Buffer.from(entry.parts.get(i) || "", "base64"));
        }
        try {
          const parsed = JSON.parse(Buffer.concat(ordered).toString("utf8"));
          onMessage(parsed);
        } catch {
          // Ignore malformed assembled payload
        }
      }
    }
    if (lineBuf.length > 65536) lineBuf = "";
  }

  return { feed };
}

function createBluetoothBridge({ onMessage }) {
  let active = false;
  let reason = "Standby";
  let txNotifyCallback = null;
  const connectedPeers = new Set();
  const assembler = createChunkAssembler((msg) => {
    if (typeof onMessage === "function") onMessage(msg);
  });

  function start() {
    let bleno = null;
    try {
      bleno = require("@abandonware/bleno");
    } catch {
      active = false;
      reason = "Native BLE peripheral adapter (@abandonware/bleno) not installed; Web Bluetooth framing ready";
      return;
    }

    try {
      const { PrimaryService, Characteristic } = bleno;
      const rxChar = new Characteristic({
        uuid: RX_CHAR_UUID.replace(/-/g, ""),
        properties: ["write", "writeWithoutResponse"],
        onWriteRequest: (data, _offset, _withoutResponse, callback) => {
          assembler.feed(data);
          callback(Characteristic.RESULT_SUCCESS);
        },
      });
      const txChar = new Characteristic({
        uuid: TX_CHAR_UUID.replace(/-/g, ""),
        properties: ["notify"],
        onSubscribe: (_maxValueSize, updateValueCallback) => {
          txNotifyCallback = updateValueCallback;
          connectedPeers.add("ble-central");
        },
        onUnsubscribe: () => {
          txNotifyCallback = null;
          connectedPeers.delete("ble-central");
        },
      });

      bleno.on("stateChange", (state) => {
        if (state === "poweredOn") {
          bleno.startAdvertising("WifiChat", [SERVICE_UUID.replace(/-/g, "")]);
        } else {
          bleno.stopAdvertising();
          active = false;
          reason = `Bluetooth adapter state: ${state}`;
        }
      });

      bleno.on("advertisingStart", (err) => {
        if (!err) {
          bleno.setServices([
            new PrimaryService({
              uuid: SERVICE_UUID.replace(/-/g, ""),
              characteristics: [rxChar, txChar],
            }),
          ]);
          active = true;
          reason = "BLE GATT Peripheral advertising";
        }
      });
    } catch (err) {
      active = false;
      reason = err.message;
    }
  }

  function broadcast(obj) {
    if (!active || typeof txNotifyCallback !== "function") return;
    const frames = encodeChunks(obj);
    for (const frame of frames) {
      try {
        txNotifyCallback(frame);
      } catch {
        break;
      }
    }
  }

  return {
    start,
    broadcast,
    isActive: () => active,
    getStatus: () => ({
      active,
      reason,
      connectedCount: connectedPeers.size,
      serviceUuid: SERVICE_UUID,
    }),
  };
}

module.exports = {
  SERVICE_UUID,
  RX_CHAR_UUID,
  TX_CHAR_UUID,
  encodeChunks,
  createChunkAssembler,
  createBluetoothBridge,
};
