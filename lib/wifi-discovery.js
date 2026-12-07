const dgram = require("node:dgram");
const os = require("node:os");
const crypto = require("node:crypto");

const DEFAULT_DISCOVERY_PORT = Number(process.env.DISCOVERY_PORT) || 41234;

function getBroadcastAddresses() {
  const addrs = new Set(["255.255.255.255"]);
  const ifaces = os.networkInterfaces();
  for (const entries of Object.values(ifaces)) {
    for (const info of entries || []) {
      if (info.family === "IPv4" && !info.internal && info.address && info.netmask) {
        const ipParts = info.address.split(".").map(Number);
        const maskParts = info.netmask.split(".").map(Number);
        if (ipParts.length === 4 && maskParts.length === 4) {
          const bcast = ipParts.map((p, i) => (p | (~maskParts[i] & 255))).join(".");
          addrs.add(bcast);
        }
      }
    }
  }
  return Array.from(addrs);
}

/**
 * Starts UDP LAN discovery for wifi-chat hosts on the same Wi-Fi/hotspot.
 */
function createWifiDiscovery({ nodeId, name, httpPort, tcpPort, getIPs, onPeerUpdate }) {
  const peers = new Map(); // nodeId -> { nodeId, name, ip, ips, httpPort, tcpPort, lastSeen }
  let socket = null;
  let beaconTimer = null;
  let pruneTimer = null;
  let active = false;

  function notify() {
    if (typeof onPeerUpdate === "function") {
      onPeerUpdate(Array.from(peers.values()));
    }
  }

  function sendBeacon() {
    if (!socket || !active) return;
    const payload = Buffer.from(
      JSON.stringify({
        app: "wifi-chat",
        nodeId,
        name: name || os.hostname(),
        httpPort,
        tcpPort,
        ips: typeof getIPs === "function" ? getIPs() : [],
      })
    );
    for (const bcast of getBroadcastAddresses()) {
      try {
        socket.send(payload, 0, payload.length, DEFAULT_DISCOVERY_PORT, bcast);
      } catch {
        // Ignore transient interface send errors
      }
    }
  }

  function start() {
    try {
      socket = dgram.createSocket({ type: "udp4", reuseAddr: true });
      socket.on("error", (err) => {
        active = false;
        console.warn("Wi-Fi discovery unavailable:", err.message);
      });
      socket.on("message", (msg, rinfo) => {
        try {
          const data = JSON.parse(msg.toString());
          if (!data || data.app !== "wifi-chat" || !data.nodeId || data.nodeId === nodeId) return;
          const isNew = !peers.has(data.nodeId);
          peers.set(data.nodeId, {
            nodeId: data.nodeId,
            name: String(data.name || "Wi-Fi Peer").slice(0, 40),
            ip: rinfo.address,
            ips: Array.isArray(data.ips) ? data.ips : [rinfo.address],
            httpPort: Number(data.httpPort) || 8080,
            tcpPort: Number(data.tcpPort) || 5000,
            lastSeen: Date.now(),
          });
          if (isNew) notify();
        } catch {
          // Ignore malformed UDP packets
        }
      });
      socket.bind(DEFAULT_DISCOVERY_PORT, "0.0.0.0", () => {
        try {
          socket.setBroadcast(true);
        } catch {}
        active = true;
        sendBeacon();
        beaconTimer = setInterval(sendBeacon, 3000);
        pruneTimer = setInterval(() => {
          const now = Date.now();
          let changed = false;
          for (const [id, peer] of peers.entries()) {
            if (now - peer.lastSeen > 10000) {
              peers.delete(id);
              changed = true;
            }
          }
          if (changed) notify();
        }, 4000);
        if (beaconTimer.unref) beaconTimer.unref();
        if (pruneTimer.unref) pruneTimer.unref();
      });
    } catch (err) {
      active = false;
      console.warn("Wi-Fi discovery init skipped:", err.message);
    }
  }

  function stop() {
    active = false;
    if (beaconTimer) clearInterval(beaconTimer);
    if (pruneTimer) clearInterval(pruneTimer);
    if (socket) {
      try { socket.close(); } catch {}
      socket = null;
    }
  }

  return {
    start,
    stop,
    isActive: () => active,
    getPeers: () => Array.from(peers.values()),
  };
}

/**
 * One-shot LAN discovery for CLI clients (client.js).
 */
function discoverHostOnce(timeoutMs = 1500) {
  return new Promise((resolve) => {
    let settled = false;
    let sock;
    const finish = (res) => {
      if (settled) return;
      settled = true;
      try { if (sock) sock.close(); } catch {}
      resolve(res);
    };

    try {
      sock = dgram.createSocket({ type: "udp4", reuseAddr: true });
      sock.on("error", () => finish(null));
      sock.on("message", (msg, rinfo) => {
        try {
          const data = JSON.parse(msg.toString());
          if (data && data.app === "wifi-chat" && data.tcpPort) {
            finish({ host: rinfo.address, tcpPort: Number(data.tcpPort), name: data.name });
          }
        } catch {}
      });
      sock.bind(DEFAULT_DISCOVERY_PORT, "0.0.0.0", () => {
        setTimeout(() => finish(null), timeoutMs);
      });
    } catch {
      finish(null);
    }
  });
}

module.exports = {
  createWifiDiscovery,
  discoverHostOnce,
  generateNodeId: () => crypto.randomUUID(),
};
