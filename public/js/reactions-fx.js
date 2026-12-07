/**
 * Ludo-style interactive reaction overlay & Web Audio SFX engine.
 * - Non-blocking overlay over chat/game area (pointer-events: none).
 * - Each trigger spawns an independent animation (3 clicks = 3 separate animations).
 * - Includes Hand Slap, Fist/Punch, Playful Character Leg/Kick toward avatar,
 *   Water Splash, Like, Party, and Fire Boom.
 */
(function (global) {
  "use strict";

  const FX_CATALOG = [
    { id: "slap", emoji: "👋", label: "Slap" },
    { id: "punch", emoji: "👊", label: "Punch" },
    { id: "kick", emoji: "🦵", label: "Kick" },
    { id: "splash", emoji: "💦", label: "Splash" },
    { id: "like", emoji: "👍", label: "Like" },
    { id: "party", emoji: "🥳", label: "Party" },
    { id: "fire", emoji: "🔥", label: "Boom" },
  ];

  let muted = localStorage.getItem("wifi_chat_sfx_muted") === "1";
  let overlayEl = null;
  let audioCtx = null;
  const recentClicks = [];

  function ensureStyles() {
    if (document.getElementById("reactionsFxStyles")) return;
    const style = document.createElement("style");
    style.id = "reactionsFxStyles";
    style.textContent = `
      .fx-overlay {
        position: fixed;
        inset: 0;
        pointer-events: none;
        z-index: 5000;
        overflow: hidden;
      }
      .fx-node {
        position: absolute;
        display: flex;
        flex-direction: column;
        align-items: center;
        gap: 4px;
        pointer-events: none;
        will-change: transform, opacity;
      }
      .fx-tag {
        font-size: 11px;
        font-weight: 700;
        padding: 2px 8px;
        border-radius: 999px;
        background: rgba(15, 23, 42, 0.78);
        color: #fff;
        white-space: nowrap;
        box-shadow: 0 4px 12px rgba(0,0,0,0.2);
      }
      .fx-emoji-big {
        font-size: 46px;
        filter: drop-shadow(0 6px 12px rgba(0,0,0,0.25));
      }
      .fx-slap { animation: fxSlap 1.25s cubic-bezier(.22,1,.36,1) forwards; }
      .fx-punch { animation: fxPunch 1.15s cubic-bezier(.22,1,.36,1) forwards; }
      .fx-splash { animation: fxSplash 1.35s ease-out forwards; }
      .fx-like { animation: fxLike 1.4s ease-out forwards; }
      .fx-party { animation: fxParty 1.5s ease-out forwards; }
      .fx-fire { animation: fxFire 1.25s ease-out forwards; }

      .fx-kick-stage {
        display: flex;
        align-items: center;
        gap: 18px;
        animation: fxKickStage 1.5s ease-out forwards;
      }
      .fx-kick-char {
        display: inline-flex;
        align-items: center;
        gap: 2px;
        font-size: 38px;
        animation: fxKickDash 0.65s cubic-bezier(.2,1.2,.4,1) forwards;
      }
      .fx-kick-target {
        display: inline-flex;
        align-items: center;
        justify-content: center;
        width: 46px;
        height: 46px;
        border-radius: 50%;
        background: #fef3c7;
        border: 2px solid #f59e0b;
        font-size: 24px;
        animation: fxTargetPop 1.5s ease-out forwards;
      }
      @keyframes fxSlap {
        0% { opacity: 0; transform: translate(-40px, 20px) scale(0.5) rotate(-35deg); }
        30% { opacity: 1; transform: translate(0, 0) scale(1.3) rotate(12deg); }
        60% { opacity: 1; transform: translate(8px, -10px) scale(1.05) rotate(-8deg); }
        100% { opacity: 0; transform: translate(20px, -60px) scale(0.8); }
      }
      @keyframes fxPunch {
        0% { opacity: 0; transform: scale(0.3) translateX(-60px); }
        35% { opacity: 1; transform: scale(1.45) translateX(10px); }
        65% { opacity: 1; transform: scale(1.15) translateX(0); }
        100% { opacity: 0; transform: scale(0.7) translateY(-50px); }
      }
      @keyframes fxSplash {
        0% { opacity: 0; transform: scale(0.4) translateY(30px); }
        35% { opacity: 1; transform: scale(1.35) translateY(-10px); }
        100% { opacity: 0; transform: scale(1.6) translateY(-70px); }
      }
      @keyframes fxLike {
        0% { opacity: 0; transform: translateY(30px) scale(0.5); }
        30% { opacity: 1; transform: translateY(-10px) scale(1.25) rotate(-10deg); }
        100% { opacity: 0; transform: translateY(-90px) scale(0.95) rotate(8deg); }
      }
      @keyframes fxParty {
        0% { opacity: 0; transform: scale(0.4) rotate(-20deg); }
        35% { opacity: 1; transform: scale(1.35) rotate(12deg); }
        100% { opacity: 0; transform: translateY(-85px) scale(0.9) rotate(-10deg); }
      }
      @keyframes fxFire {
        0% { opacity: 0; transform: scale(0.5); }
        40% { opacity: 1; transform: scale(1.45); }
        100% { opacity: 0; transform: translateY(-75px) scale(1.1); }
      }
      @keyframes fxKickStage {
        0% { opacity: 0; transform: translateY(20px) scale(0.8); }
        15% { opacity: 1; transform: translateY(0) scale(1); }
        80% { opacity: 1; transform: translateY(-20px) scale(1); }
        100% { opacity: 0; transform: translateY(-55px) scale(0.85); }
      }
      @keyframes fxKickDash {
        0% { transform: translateX(-30px) rotate(-10deg); }
        55% { transform: translateX(10px) rotate(14deg) scale(1.12); }
        100% { transform: translateX(0) rotate(0deg); }
      }
      @keyframes fxTargetPop {
        0%, 35% { transform: translateX(0) scale(1); }
        55% { transform: translateX(26px) scale(1.15) rotate(18deg); }
        100% { transform: translateX(48px) scale(0.85) rotate(30deg); }
      }
      .rx-bar {
        display: flex;
        align-items: center;
        gap: 6px;
        padding: 6px 14px;
        background: var(--surface);
        border-top: 1px solid var(--border);
        overflow-x: auto;
      }
      .rx-btn {
        border: 1px solid var(--border);
        background: var(--surface-alt);
        color: var(--text);
        border-radius: 999px;
        padding: 4px 10px;
        font-size: 12px;
        font-weight: 600;
        cursor: pointer;
        white-space: nowrap;
        transition: transform 0.1s ease;
      }
      .rx-btn:active { transform: scale(0.92); }
      .rx-btn:hover { background: var(--hover-bg); }
    `;
    document.head.appendChild(style);
  }

  function ensureOverlay() {
    ensureStyles();
    if (overlayEl) return overlayEl;
    overlayEl = document.createElement("div");
    overlayEl.className = "fx-overlay";
    document.body.appendChild(overlayEl);
    return overlayEl;
  }

  function playSfx(fx) {
    if (muted) return;
    try {
      const Ctx = global.AudioContext || global.webkitAudioContext;
      if (!Ctx) return;
      if (!audioCtx) audioCtx = new Ctx();
      const now = audioCtx.currentTime;
      const osc = audioCtx.createOscillator();
      const gain = audioCtx.createGain();
      osc.connect(gain);
      gain.connect(audioCtx.destination);

      if (fx === "slap" || fx === "punch") {
        osc.type = "triangle";
        osc.frequency.setValueAtTime(fx === "slap" ? 520 : 180, now);
        osc.frequency.exponentialRampToValueAtTime(60, now + 0.14);
        gain.gain.setValueAtTime(0.16, now);
        gain.gain.exponentialRampToValueAtTime(0.001, now + 0.15);
        osc.start(now);
        osc.stop(now + 0.16);
      } else if (fx === "kick") {
        osc.type = "sawtooth";
        osc.frequency.setValueAtTime(240, now);
        osc.frequency.exponentialRampToValueAtTime(90, now + 0.18);
        gain.gain.setValueAtTime(0.12, now);
        gain.gain.exponentialRampToValueAtTime(0.001, now + 0.19);
        osc.start(now);
        osc.stop(now + 0.2);
      } else if (fx === "splash") {
        osc.type = "sine";
        osc.frequency.setValueAtTime(420, now);
        osc.frequency.linearRampToValueAtTime(760, now + 0.12);
        gain.gain.setValueAtTime(0.1, now);
        gain.gain.exponentialRampToValueAtTime(0.001, now + 0.22);
        osc.start(now);
        osc.stop(now + 0.23);
      } else {
        osc.type = "sine";
        osc.frequency.setValueAtTime(587, now);
        osc.frequency.setValueAtTime(880, now + 0.08);
        gain.gain.setValueAtTime(0.09, now);
        gain.gain.exponentialRampToValueAtTime(0.001, now + 0.24);
        osc.start(now);
        osc.stop(now + 0.25);
      }
    } catch {}
  }

  function canSendReaction() {
    const now = Date.now();
    while (recentClicks.length && now - recentClicks[0] > 3000) {
      recentClicks.shift();
    }
    if (recentClicks.length >= 6) return false;
    recentClicks.push(now);
    return true;
  }

  function play(data) {
    const ov = ensureOverlay();
    const fx = data.fx || "like";
    const meta = FX_CATALOG.find((x) => x.id === fx) || FX_CATALOG[4];

    const node = document.createElement("div");
    node.className = "fx-node";
    // Randomize position inside central chat area so 3 clicks spawn 3 separate visible animations
    const leftPct = 22 + Math.random() * 54;
    const topPct = 28 + Math.random() * 40;
    node.style.left = `${leftPct}%`;
    node.style.top = `${topPct}%`;

    const tag = document.createElement("div");
    tag.className = "fx-tag";
    tag.textContent = data.senderName
      ? (fx === "kick" && data.targetName ? `${data.senderName} 🦵 ${data.targetName}` : `${data.senderName}: ${meta.label}!`)
      : meta.label;

    if (fx === "kick") {
      const stage = document.createElement("div");
      stage.className = "fx-kick-stage";
      const charEl = document.createElement("div");
      charEl.className = "fx-kick-char";
      charEl.textContent = "🏃💨🦵✨";
      const targetEl = document.createElement("div");
      targetEl.className = "fx-kick-target";
      targetEl.textContent = data.targetAvatar || "🎯";
      stage.append(charEl, targetEl);
      node.append(stage, tag);
    } else {
      const icon = document.createElement("div");
      icon.className = `fx-emoji-big fx-${fx}`;
      icon.textContent = fx === "slap" ? "👋💥" : (fx === "punch" ? "👊💥" : (fx === "splash" ? "💦🌊" : meta.emoji));
      node.append(icon, tag);
    }

    ov.appendChild(node);
    playSfx(fx);
    setTimeout(() => node.remove(), 1550);
  }

  function isMuted() {
    return muted;
  }

  function toggleMute() {
    muted = !muted;
    localStorage.setItem("wifi_chat_sfx_muted", muted ? "1" : "0");
    return muted;
  }

  global.ReactionsFX = {
    FX_CATALOG,
    play,
    canSendReaction,
    isMuted,
    toggleMute,
    ensureStyles,
  };
})(window);
