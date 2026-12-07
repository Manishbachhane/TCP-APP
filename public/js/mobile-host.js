/**
 * Capacitor Android Host / Join launcher & URL router.
 * - On desktop/mobile browsers, routes transparently to relative origin ("").
 * - Inside the Android APK (Capacitor), lets any phone either:
 *   1. Host the chat server locally in an Android Foreground Service, or
 *   2. Discover & join a nearby Host phone over Wi-Fi or Mobile Hotspot.
 */
(function (global) {
  "use strict";

  const ORIGIN_KEY = "tcptalk_host_origin";

  function getPlugin() {
    return global.Capacitor && global.Capacitor.Plugins && global.Capacitor.Plugins.TcpTalk
      ? global.Capacitor.Plugins.TcpTalk
      : null;
  }

  function isAndroidApp() {
    return Boolean(getPlugin());
  }

  function getHostOrigin() {
    if (!isAndroidApp()) return "";
    return sessionStorage.getItem(ORIGIN_KEY) || "";
  }

  function setHostOrigin(origin) {
    if (!origin) {
      sessionStorage.removeItem(ORIGIN_KEY);
      return;
    }
    sessionStorage.setItem(ORIGIN_KEY, origin.replace(/\/+$/, ""));
  }

  function normalizeHostInput(raw) {
    let val = String(raw || "").trim();
    if (!val) return "";
    if (!/^https?:\/\//i.test(val)) val = "http://" + val;
    try {
      const u = new URL(val);
      if (!u.port) u.port = "8080";
      return `${u.protocol}//${u.hostname}:${u.port}`;
    } catch {
      return "";
    }
  }

  function apiUrl(path) {
    const base = getHostOrigin();
    if (!base) return path;
    return `${base}${path.startsWith("/") ? path : "/" + path}`;
  }

  function wsUrl(qs = "") {
    const base = getHostOrigin();
    if (base) {
      const u = new URL(base);
      const proto = u.protocol === "https:" ? "wss:" : "ws:";
      return `${proto}//${u.host}${qs}`;
    }
    const proto = global.location.protocol === "https:" ? "wss:" : "ws:";
    return `${proto}//${global.location.host}${qs}`;
  }

  function openHostJoinModal(allowCancel = false) {
    return new Promise((resolve) => {
      const plugin = getPlugin();
      if (!plugin) return resolve(getHostOrigin());

      const existing = document.getElementById("tcpTalkHostJoinModal");
      if (existing) existing.remove();

      const modal = document.createElement("div");
      modal.id = "tcpTalkHostJoinModal";
      modal.style.cssText = [
        "position:fixed",
        "inset:0",
        "z-index:7000",
        "display:flex",
        "align-items:center",
        "justify-content:center",
        "padding:16px",
        "background:rgba(15,23,42,0.72)",
        "backdrop-filter:blur(6px)"
      ].join(";");

      modal.innerHTML = `
        <div style="width:100%;max-width:390px;background:var(--surface);color:var(--text);border:1px solid var(--border);border-radius:18px;padding:20px;box-shadow:0 24px 60px rgba(0,0,0,0.4);">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:6px;">
            <h3 style="margin:0;font-size:18px;">📱 TcpTalk Portable</h3>
            ${allowCancel ? '<button type="button" id="hjCloseBtn" style="border:1px solid var(--border);background:var(--surface-alt);color:var(--text);border-radius:8px;padding:4px 9px;cursor:pointer;">✕</button>' : ""}
          </div>
          <p style="margin:0 0 14px 0;font-size:13px;color:var(--muted);">
            Host a chat room on this phone (Wi-Fi / Hotspot) or join a nearby Host phone.
          </p>

          <button type="button" id="hjHostBtn" style="width:100%;padding:12px 14px;border:0;border-radius:12px;background:var(--primary);color:#fff;font-size:14px;font-weight:700;cursor:pointer;margin-bottom:10px;">
            📡 Host Room on This Phone
          </button>

          <div id="hjHostInfo" style="display:none;padding:10px 12px;border-radius:10px;background:var(--surface-alt);border:1px solid var(--border);font-size:12px;margin-bottom:12px;"></div>

          <div style="border-top:1px solid var(--border);padding-top:12px;margin-top:4px;">
            <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:8px;">
              <span style="font-size:13px;font-weight:700;">Nearby Hosts</span>
              <button type="button" id="hjScanBtn" style="border:1px solid var(--border);background:var(--surface-alt);color:var(--text);border-radius:8px;padding:4px 10px;font-size:12px;font-weight:600;cursor:pointer;">🔍 Scan</button>
            </div>
            <div id="hjHostList" style="display:flex;flex-direction:column;gap:6px;max-height:140px;overflow-y:auto;margin-bottom:10px;">
              <div style="font-size:12px;color:var(--muted);">Scanning Wi-Fi / Hotspot...</div>
            </div>

            <form id="hjManualForm" style="display:flex;gap:6px;">
              <input id="hjIpInput" placeholder="Host IP (e.g. 192.168.43.1)" autocomplete="off" style="flex:1;min-width:0;padding:9px 10px;border-radius:10px;border:1px solid var(--border);background:var(--surface-alt);color:var(--text);font-size:13px;" />
              <button type="submit" style="border:0;background:var(--surface-alt);border:1px solid var(--border);color:var(--text);border-radius:10px;padding:9px 12px;font-size:13px;font-weight:700;cursor:pointer;">Join</button>
            </form>
          </div>
          <div id="hjStatus" style="margin-top:10px;font-size:12px;color:#ef4444;min-height:16px;"></div>
        </div>
      `;

      document.body.appendChild(modal);

      const hostBtn = document.getElementById("hjHostBtn");
      const hostInfo = document.getElementById("hjHostInfo");
      const scanBtn = document.getElementById("hjScanBtn");
      const hostList = document.getElementById("hjHostList");
      const manualForm = document.getElementById("hjManualForm");
      const ipInput = document.getElementById("hjIpInput");
      const statusEl = document.getElementById("hjStatus");
      const closeBtn = document.getElementById("hjCloseBtn");

      if (closeBtn) {
        closeBtn.addEventListener("click", () => {
          modal.remove();
          resolve(getHostOrigin());
        });
      }

      async function renderStatus() {
        try {
          const st = await plugin.getHostStatus();
          if (st && st.running && st.shareUrl) {
            hostInfo.style.display = "block";
            hostInfo.innerHTML = `<strong>Host Active!</strong> Friends can join at:<br><code>${st.shareUrl}</code>`;
          }
        } catch {}
      }

      async function runScan() {
        hostList.innerHTML = `<div style="font-size:12px;color:var(--muted);">Scanning Wi-Fi / Hotspot...</div>`;
        try {
          const res = await plugin.scanHosts({ timeoutMs: 1800 });
          const hosts = (res && Array.isArray(res.hosts)) ? res.hosts : [];
          if (!hosts.length) {
            hostList.innerHTML = `<div style="font-size:12px;color:var(--muted);">No nearby hosts found. Enter Host IP below or tap Host Room above.</div>`;
            return;
          }
          hostList.innerHTML = "";
          for (const h of hosts) {
            const btn = document.createElement("button");
            btn.type = "button";
            btn.style.cssText = "display:flex;justify-content:space-between;align-items:center;padding:8px 10px;border-radius:10px;border:1px solid var(--border);background:var(--surface-alt);color:var(--text);font-size:13px;cursor:pointer;text-align:left;";
            const port = h.httpPort || 8080;
            btn.innerHTML = `<span>📱 <strong>${h.name || "Host"}</strong></span><span style="font-size:12px;color:var(--muted);">${h.ip}:${port}</span>`;
            btn.addEventListener("click", () => {
              const target = `http://${h.ip}:${port}`;
              setHostOrigin(target);
              modal.remove();
              resolve(target);
            });
            hostList.appendChild(btn);
          }
        } catch (err) {
          hostList.innerHTML = `<div style="font-size:12px;color:#ef4444;">Scan failed: ${err?.message || "Check Wi-Fi"}</div>`;
        }
      }

      hostBtn.addEventListener("click", async () => {
        statusEl.textContent = "";
        hostBtn.disabled = true;
        hostBtn.textContent = "Starting Host Server...";
        try {
          const res = await plugin.startHost();
          const target = (res && res.localUrl) || "http://127.0.0.1:8080";
          setHostOrigin(target);
          modal.remove();
          resolve(target);
        } catch (err) {
          statusEl.textContent = err?.message || "Could not start Host server.";
          hostBtn.disabled = false;
          hostBtn.textContent = "📡 Host Room on This Phone";
        }
      });

      scanBtn.addEventListener("click", runScan);

      manualForm.addEventListener("submit", (e) => {
        e.preventDefault();
        const target = normalizeHostInput(ipInput.value);
        if (!target) {
          statusEl.textContent = "Enter a valid IP (e.g. 192.168.43.1)";
          return;
        }
        setHostOrigin(target);
        modal.remove();
        resolve(target);
      });

      renderStatus();
      runScan();
    });
  }

  async function ensureConnected() {
    if (!isAndroidApp()) return "";
    if (getHostOrigin()) return getHostOrigin();
    return openHostJoinModal(false);
  }

  global.tcpTalkUrl = apiUrl;
  global.tcpTalkWsUrl = wsUrl;
  global.TcpTalkMobile = {
    isAndroidApp,
    getHostOrigin,
    setHostOrigin,
    openHostJoinModal,
    ensureConnected,
  };
})(window);
