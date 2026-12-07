package com.tcptalk.app;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoWSD;

public class TcpTalkServer extends NanoWSD {
    private static final String TAG = "TcpTalkServer";
    public static final int HTTP_PORT = 8080;
    public static final int TCP_PORT = 5000;
    private static final String DEFAULT_GROUP = "general";
    private static final int MAX_HISTORY = 100;

    private final Context context;
    private final AssetManager assets;
    private final File historyFile;
    private final File pinFile;
    private final File ipNamesFile;
    private final String nodeId;

    private final List<JSONObject> history = Collections.synchronizedList(new ArrayList<>());
    private JSONObject pinnedMessage = null;
    private String adminClientId = null;
    private final Set<String> mutedClientIds = ConcurrentHashMap.newKeySet();
    private final Set<String> seenMessageIds = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, String> knownNames = new ConcurrentHashMap<>();
    private final Map<String, JSONObject> offlineUsers = new ConcurrentHashMap<>();
    private final Set<ChatWebSocket> webClients = new CopyOnWriteArraySet<>();
    private final Set<Socket> tcpClients = new CopyOnWriteArraySet<>();
    private final Map<String, int[]> pinAttempts = new ConcurrentHashMap<>();
    private final Map<String, Long> pinLockouts = new ConcurrentHashMap<>();

    private JSONObject pinConfig = null;
    private ServerSocket tcpServerSocket;
    private volatile boolean tcpRunning = false;
    private List<JSONObject> discoveredPeers = Collections.emptyList();

    public TcpTalkServer(Context context, String nodeId) {
        super(HTTP_PORT);
        this.context = context.getApplicationContext();
        this.assets = this.context.getAssets();
        File dir = this.context.getFilesDir();
        this.historyFile = new File(dir, "chat-history.json");
        this.pinFile = new File(dir, "pin-config.json");
        this.ipNamesFile = new File(dir, "ip-names.json");
        this.nodeId = nodeId;
        loadHistory();
        loadPinConfig();
        loadIpNames();
    }

    public void setDiscoveredPeers(List<JSONObject> peers) {
        this.discoveredPeers = peers != null ? peers : Collections.emptyList();
    }

    public void startAll() throws IOException {
        // 0 = infinite read timeout so idle WebSockets stay connected
        start(0, false);
        startTcpServer();
    }

    public void stopAll() {
        tcpRunning = false;
        if (tcpServerSocket != null) {
            try { tcpServerSocket.close(); } catch (IOException ignored) {}
        }
        for (Socket s : tcpClients) {
            try { s.close(); } catch (IOException ignored) {}
        }
        tcpClients.clear();
        stop();
    }

    private void startTcpServer() {
        tcpRunning = true;
        Thread t = new Thread(() -> {
            try {
                tcpServerSocket = new ServerSocket(TCP_PORT);
                while (tcpRunning) {
                    Socket sock = tcpServerSocket.accept();
                    tcpClients.add(sock);
                    handleTcpClient(sock);
                }
            } catch (IOException e) {
                if (tcpRunning) Log.w(TAG, "TCP server error: " + e.getMessage());
            }
        }, "TcpTalk-TCP");
        t.setDaemon(true);
        t.start();
    }

    private void handleTcpClient(Socket sock) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (tcpRunning && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    try {
                        JSONObject msg = new JSONObject(line);
                        String type = msg.optString("type", "");
                        if ("chat".equals(type) && msg.has("text")) {
                            String id = msg.optString("id", UUID.randomUUID().toString());
                            if (!markSeen(id)) continue;
                            JSONObject entry = new JSONObject();
                            entry.put("id", id);
                            entry.put("type", "chat");
                            entry.put("kind", "text");
                            entry.put("room", DEFAULT_GROUP);
                            entry.put("name", msg.optString("name", "TCP Client"));
                            entry.put("text", msg.optString("text", "").trim());
                            entry.put("time", nowIso());
                            entry.put("status", "delivered");
                            entry.put("reactions", new JSONObject());
                            entry.put("edited", false);
                            addHistory(entry);
                            broadcastAll(entry);
                        }
                    } catch (Exception ignored) {}
                }
            } catch (IOException ignored) {
            } finally {
                tcpClients.remove(sock);
                try { sock.close(); } catch (IOException ignored) {}
            }
        }, "TcpTalk-TCP-Client");
        t.setDaemon(true);
        t.start();
    }

    @Override
    protected Response serveHttp(IHTTPSession session) {
        if (Method.OPTIONS.equals(session.getMethod())) {
            Response res = newFixedLengthResponse(Response.Status.OK, "text/plain", "");
            return addCors(res);
        }

        String uri = session.getUri();
        if (uri == null || uri.equals("/")) {
            return addCors(serveAsset("public/index.html", "text/html; charset=utf-8"));
        }
        if (uri.equals("/manifest.json")) {
            return addCors(serveAsset("public/manifest.json", "application/json; charset=utf-8"));
        }
        if (uri.equals("/sw.js")) {
            return addCors(serveAsset("public/sw.js", "application/javascript; charset=utf-8"));
        }
        if (uri.startsWith("/js/")) {
            String rel = sanitizeRel(uri.substring("/js/".length()));
            return addCors(serveAsset("public/js/" + rel, mimeFor(rel)));
        }
        if (uri.startsWith("/vendor/")) {
            String rel = sanitizeRel(uri.substring("/vendor/".length()));
            return addCors(serveAsset("public/vendor/" + rel, mimeFor(rel)));
        }
        if (uri.equals("/api/gifs")) {
            return addCors(handleApiGifs());
        }
        if (uri.startsWith("/gifs/")) {
            String raw = uri.substring("/gifs/".length());
            try {
                raw = URLDecoder.decode(raw, "UTF-8");
            } catch (Exception ignored) {}
            String safe = new File(raw).getName();
            return addCors(serveAsset("public/gifs/" + safe, mimeFor(safe)));
        }
        if (uri.equals("/api/network")) {
            return addCors(handleApiNetwork());
        }
        if (uri.equals("/api/pin/status")) {
            return addCors(handlePinStatus(session));
        }
        if (uri.equals("/api/pin/setup") && Method.POST.equals(session.getMethod())) {
            return addCors(handlePinSetup(session));
        }
        if (uri.equals("/api/pin/verify") && Method.POST.equals(session.getMethod())) {
            return addCors(handlePinVerify(session));
        }
        if (uri.equals("/api/pin/recover") && Method.POST.equals(session.getMethod())) {
            return addCors(handlePinRecover(session));
        }
        if (uri.equals("/api/pin/reset") && Method.POST.equals(session.getMethod())) {
            return addCors(handlePinReset(session));
        }
        if (uri.equals("/api/identity") && Method.POST.equals(session.getMethod())) {
            return addCors(handleIdentity(session));
        }

        return addCors(newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found"));
    }

    private Response addCors(Response res) {
        res.addHeader("Access-Control-Allow-Origin", "*");
        res.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        res.addHeader("Access-Control-Allow-Headers", "Content-Type");
        return res;
    }

    private Response serveAsset(String assetPath, String mime) {
        try (InputStream is = assets.open(assetPath)) {
            byte[] data = readAllBytes(is);
            return newFixedLengthResponse(Response.Status.OK, mime, new java.io.ByteArrayInputStream(data), data.length);
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found");
        }
    }

    private Response handleApiGifs() {
        JSONArray arr = new JSONArray();
        try {
            String[] files = assets.list("public/gifs");
            if (files != null) {
                for (String f : files) {
                    String lower = f.toLowerCase();
                    if (lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                        int dot = f.lastIndexOf('.');
                        String name = dot > 0 ? f.substring(0, dot) : f;
                        JSONObject item = new JSONObject();
                        item.put("name", name);
                        item.put("url", "/gifs/" + URLEncoder.encode(f, "UTF-8").replace("+", "%20"));
                        arr.put(item);
                    }
                }
            }
        } catch (Exception ignored) {}
        return jsonResponse(Response.Status.OK, arr.toString());
    }

    private Response handleApiNetwork() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("nodeId", nodeId);
            obj.put("hostName", Build.MODEL);
            obj.put("localIPs", new JSONArray(getLocalIPv4s()));
            obj.put("httpPort", HTTP_PORT);
            obj.put("tcpPort", TCP_PORT);
            obj.put("discoveredPeers", new JSONArray(discoveredPeers));
            obj.put("pairedDevices", new JSONArray());
            JSONObject transports = new JSONObject();
            transports.put("websocket", true);
            transports.put("tcp", true);
            transports.put("wifiDiscovery", true);
            transports.put("bluetooth", false);
            obj.put("transports", transports);
            return jsonResponse(Response.Status.OK, obj.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.INTERNAL_ERROR, "{\"error\":\"network_error\"}");
        }
    }

    private Response handlePinStatus(IHTTPSession session) {
        try {
            String deviceId = session.getParms() != null ? session.getParms().get("deviceId") : "";
            String ip = getClientIp(session);
            String key = clientKey(ip, deviceId);
            String remembered = knownNames.getOrDefault(key, knownNames.getOrDefault(ip, ""));
            JSONObject obj = new JSONObject();
            obj.put("configured", pinConfig != null && pinConfig.has("pinHash"));
            obj.put("isAdminHost", isLocalIp(ip));
            obj.put("rememberedName", remembered);
            return jsonResponse(Response.Status.OK, obj.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.OK, "{\"configured\":false,\"isAdminHost\":true}");
        }
    }

    private Response handlePinSetup(IHTTPSession session) {
        try {
            JSONObject body = readJsonBody(session);
            String pin = body.optString("pin", "").trim();
            String confirmPin = body.optString("confirmPin", "").trim();
            String currentPin = body.optString("currentPin", "").trim();
            String ip = getClientIp(session);

            if (!pin.matches("\\d{4}") || !pin.equals(confirmPin)) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"PINs must be 4 digits and match.\"}");
            }
            if (pinConfig != null && pinConfig.has("pinHash")) {
                if (!isLocalIp(ip)) {
                    return jsonResponse(Response.Status.FORBIDDEN, "{\"error\":\"Only the Admin host can change the shared PIN.\"}");
                }
                if (!verifyPinSecret(currentPin, pinConfig.optString("pinSalt"), pinConfig.optString("pinHash"))) {
                    return jsonResponse(Response.Status.UNAUTHORIZED, "{\"error\":\"Current PIN is incorrect.\"}");
                }
            } else if (!isLocalIp(ip)) {
                return jsonResponse(Response.Status.FORBIDDEN, "{\"error\":\"Only the Admin host can create the initial PIN.\"}");
            }

            String pinSalt = randomHex(16);
            String pinHash = hashSecret(pin, pinSalt);
            String recoveryCode = generateRecoveryCode();
            String recoverySalt = randomHex(16);
            String recoveryHash = hashSecret(recoveryCode.replace("-", ""), recoverySalt);
            String tokenSecret = randomHex(32);

            JSONObject cfg = new JSONObject();
            cfg.put("pinHash", pinHash);
            cfg.put("pinSalt", pinSalt);
            cfg.put("recoveryHash", recoveryHash);
            cfg.put("recoverySalt", recoverySalt);
            cfg.put("tokenSecret", tokenSecret);
            cfg.put("updatedAt", System.currentTimeMillis());
            savePinConfig(cfg);

            String name = body.optString("name", "").trim();
            if (!name.isEmpty()) {
                rememberName(ip, body.optString("deviceId", ""), name);
            }

            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("token", issueToken(tokenSecret));
            res.put("recoveryCode", recoveryCode);
            return jsonResponse(Response.Status.OK, res.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Invalid request.\"}");
        }
    }

    private Response handlePinVerify(IHTTPSession session) {
        try {
            if (pinConfig == null || !pinConfig.has("pinHash")) {
                return jsonResponse(Response.Status.OK, "{\"ok\":true,\"token\":\"\"}");
            }
            String ip = getClientIp(session);
            long lockUntil = pinLockouts.getOrDefault(ip, 0L);
            if (lockUntil > System.currentTimeMillis()) {
                long sec = (lockUntil - System.currentTimeMillis() + 999) / 1000;
                return jsonResponse(Response.Status.TOO_MANY_REQUESTS, "{\"error\":\"Too many wrong attempts. Try again in " + sec + "s.\",\"retryAfterSec\":" + sec + "}");
            }
            JSONObject body = readJsonBody(session);
            String pin = body.optString("pin", "").trim();
            if (!pin.matches("\\d{4}")) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Enter a 4-digit PIN.\"}");
            }
            if (verifyPinSecret(pin, pinConfig.optString("pinSalt"), pinConfig.optString("pinHash"))) {
                pinAttempts.remove(ip);
                pinLockouts.remove(ip);
                String deviceId = body.optString("deviceId", "");
                String name = body.optString("name", "").trim();
                if (!name.isEmpty()) {
                    rememberName(ip, deviceId, name);
                }
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("token", issueToken(pinConfig.optString("tokenSecret")));
                res.put("rememberedName", knownNames.getOrDefault(clientKey(ip, deviceId), ""));
                return jsonResponse(Response.Status.OK, res.toString());
            }
            int[] count = pinAttempts.computeIfAbsent(ip, k -> new int[]{0});
            count[0]++;
            if (count[0] >= 5) {
                pinLockouts.put(ip, System.currentTimeMillis() + 30000L);
            }
            return jsonResponse(Response.Status.UNAUTHORIZED, "{\"error\":\"Incorrect PIN.\"}");
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Invalid request.\"}");
        }
    }

    private Response handlePinRecover(IHTTPSession session) {
        try {
            if (pinConfig == null || !pinConfig.has("recoveryHash")) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"PIN is not configured.\"}");
            }
            if (!isLocalIp(getClientIp(session))) {
                return jsonResponse(Response.Status.FORBIDDEN, "{\"error\":\"Only Admin host can recover PIN.\"}");
            }
            JSONObject body = readJsonBody(session);
            String code = body.optString("recoveryCode", "").trim().toUpperCase().replace("-", "");
            String newPin = body.optString("newPin", "").trim();
            if (!newPin.matches("\\d{4}")) {
                return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"New PIN must be 4 digits.\"}");
            }
            if (!verifyPinSecret(code, pinConfig.optString("recoverySalt"), pinConfig.optString("recoveryHash"))) {
                return jsonResponse(Response.Status.UNAUTHORIZED, "{\"error\":\"Invalid recovery code.\"}");
            }
            String pinSalt = randomHex(16);
            pinConfig.put("pinSalt", pinSalt);
            pinConfig.put("pinHash", hashSecret(newPin, pinSalt));
            pinConfig.put("updatedAt", System.currentTimeMillis());
            savePinConfig(pinConfig);
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("token", issueToken(pinConfig.optString("tokenSecret")));
            return jsonResponse(Response.Status.OK, res.toString());
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Invalid request.\"}");
        }
    }

    private Response handlePinReset(IHTTPSession session) {
        try {
            if (!isLocalIp(getClientIp(session))) {
                return jsonResponse(Response.Status.FORBIDDEN, "{\"error\":\"Only Admin host can reset PIN.\"}");
            }
            JSONObject body = readJsonBody(session);
            if (pinConfig != null && pinConfig.has("pinHash")) {
                String currentPin = body.optString("currentPin", "").trim();
                if (!verifyPinSecret(currentPin, pinConfig.optString("pinSalt"), pinConfig.optString("pinHash"))) {
                    return jsonResponse(Response.Status.UNAUTHORIZED, "{\"error\":\"Current PIN is incorrect.\"}");
                }
            }
            pinConfig = null;
            if (pinFile.exists()) pinFile.delete();
            return jsonResponse(Response.Status.OK, "{\"ok\":true}");
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Invalid request.\"}");
        }
    }

    private Response handleIdentity(IHTTPSession session) {
        try {
            JSONObject body = readJsonBody(session);
            String name = body.optString("name", "").trim();
            String deviceId = body.optString("deviceId", "");
            if (!name.isEmpty()) {
                rememberName(getClientIp(session), deviceId, name);
            }
            return jsonResponse(Response.Status.OK, "{\"ok\":true}");
        } catch (Exception e) {
            return jsonResponse(Response.Status.BAD_REQUEST, "{\"error\":\"Invalid request.\"}");
        }
    }

    @Override
    protected WebSocket openWebSocket(IHTTPSession handshake) {
        return new ChatWebSocket(handshake);
    }

    private class ChatWebSocket extends WebSocket {
        String clientId = UUID.randomUUID().toString();
        String name = "Guest";
        String realName = "";
        boolean shareRealName = true;
        String avatar = "🍗";
        String transport = "wifi";

        ChatWebSocket(IHTTPSession handshakeRequest) {
            super(handshakeRequest);
        }

        @Override
        protected void onOpen() {
            webClients.add(this);
            ensureAdmin(clientId);
            try {
                sendJsonObj(buildGroupsPayload());
                sendJsonObj(buildHistoryPayload());
                broadcastGroupState();
            } catch (Exception ignored) {}
        }

        @Override
        protected void onClose(WebSocketFrame.CloseCode code, String reason, boolean initiatedByRemote) {
            webClients.remove(this);
            try {
                JSONObject off = new JSONObject();
                off.put("name", name);
                off.put("realName", shareRealName ? realName : "");
                off.put("avatar", avatar);
                off.put("transport", transport);
                off.put("clientId", clientId);
                off.put("online", false);
                off.put("lastSeen", nowIso());
                offlineUsers.put(clientId, off);
                if (clientId.equals(adminClientId)) {
                    adminClientId = null;
                    for (ChatWebSocket c : webClients) {
                        adminClientId = c.clientId;
                        break;
                    }
                }
                broadcastGroupState();
            } catch (Exception ignored) {}
        }

        @Override
        protected void onMessage(WebSocketFrame frame) {
            try {
                JSONObject msg = new JSONObject(frame.getTextPayload());
                String type = msg.optString("type", "");

                switch (type) {
                    case "join": {
                        String cid = msg.optString("clientId", "").trim();
                        if (!cid.isEmpty()) clientId = cid.substring(0, Math.min(64, cid.length()));
                        String n = msg.optString("name", "").trim();
                        if (!n.isEmpty()) name = n.substring(0, Math.min(30, n.length()));
                        realName = msg.optString("realName", "").trim();
                        if (msg.has("shareRealName")) shareRealName = msg.optBoolean("shareRealName", true);
                        if (msg.has("avatar")) avatar = msg.optString("avatar", "🍗");
                        if (msg.has("transport")) transport = msg.optString("transport", "wifi");
                        offlineUsers.remove(clientId);
                        ensureAdmin(clientId);
                        sendJsonObj(buildHistoryPayload());
                        broadcastGroupState();
                        break;
                    }
                    case "set_name": {
                        String n = msg.optString("name", "").trim();
                        if (!n.isEmpty()) name = n.substring(0, Math.min(30, n.length()));
                        broadcastGroupState();
                        break;
                    }
                    case "update_profile": {
                        realName = msg.optString("realName", "").trim();
                        shareRealName = msg.optBoolean("shareRealName", true);
                        if (msg.has("avatar")) avatar = msg.optString("avatar", avatar);
                        broadcastGroupState();
                        break;
                    }
                    case "create_channel": {
                        JSONObject err = new JSONObject();
                        err.put("type", "error");
                        err.put("message", "Only #general group is enabled.");
                        sendJsonObj(err);
                        break;
                    }
                    case "typing": {
                        JSONObject ev = new JSONObject();
                        ev.put("type", "typing");
                        ev.put("room", DEFAULT_GROUP);
                        ev.put("name", msg.optString("name", name));
                        ev.put("isTyping", msg.optBoolean("isTyping", false));
                        broadcastExcept(ev, this);
                        break;
                    }
                    case "read_receipt": {
                        JSONObject ev = new JSONObject();
                        ev.put("type", "read_receipt");
                        ev.put("room", DEFAULT_GROUP);
                        ev.put("readerId", clientId);
                        broadcastExcept(ev, this);
                        break;
                    }
                    case "reaction_fx": {
                        String fxId = msg.optString("id", UUID.randomUUID().toString());
                        if (!markSeen(fxId)) break;
                        String cleanFx = msg.optString("fx", "attack").trim().toLowerCase().replaceAll("[^a-z0-9_-]", "");
                        JSONObject ev = new JSONObject();
                        ev.put("type", "reaction_fx");
                        ev.put("id", fxId);
                        ev.put("room", DEFAULT_GROUP);
                        ev.put("fx", cleanFx.isEmpty() ? "attack" : cleanFx);
                        if (msg.has("gifUrl")) ev.put("gifUrl", msg.optString("gifUrl"));
                        if (msg.has("label")) ev.put("label", msg.optString("label"));
                        if (msg.has("durationMs")) ev.put("durationMs", msg.optInt("durationMs", 2800));
                        ev.put("senderName", msg.optString("senderName", name));
                        ev.put("targetName", msg.optString("targetName", ""));
                        ev.put("targetAvatar", msg.optString("targetAvatar", "🎯"));
                        broadcastAll(ev);
                        break;
                    }
                    case "chat": {
                        if (mutedClientIds.contains(clientId)) {
                            JSONObject err = new JSONObject();
                            err.put("type", "error");
                            err.put("message", "You are muted in this channel.");
                            sendJsonObj(err);
                            break;
                        }
                        String msgId = msg.optString("id", UUID.randomUUID().toString());
                        if (!markSeen(msgId)) break;
                        String n = msg.optString("name", name).trim();
                        if (!n.isEmpty()) name = n.substring(0, Math.min(30, n.length()));
                        if (msg.has("avatar")) avatar = msg.optString("avatar", avatar);
                        JSONObject entry = new JSONObject();
                        entry.put("id", msgId);
                        entry.put("clientId", clientId);
                        entry.put("type", "chat");
                        entry.put("kind", msg.optString("kind", "text"));
                        if (msg.has("gifId")) entry.put("gifId", msg.optString("gifId"));
                        if (msg.has("gifUrl")) entry.put("gifUrl", msg.optString("gifUrl"));
                        if (msg.has("pollQuestion")) entry.put("pollQuestion", msg.optString("pollQuestion"));
                        if (msg.has("pollOptions")) entry.put("pollOptions", msg.optJSONArray("pollOptions"));
                        if (msg.has("replyTo") && !msg.isNull("replyTo")) entry.put("replyTo", msg.optJSONObject("replyTo"));
                        entry.put("reactions", new JSONObject());
                        entry.put("status", "delivered");
                        entry.put("room", DEFAULT_GROUP);
                        entry.put("name", name);
                        entry.put("avatar", avatar);
                        entry.put("text", msg.optString("text", "").trim());
                        entry.put("time", nowIso());
                        entry.put("edited", false);
                        addHistory(entry);
                        broadcastAll(entry);
                        broadcastToTcp(entry);
                        break;
                    }
                    case "react": {
                        String targetId = msg.optString("messageId", "");
                        String emoji = msg.optString("emoji", "");
                        if (targetId.isEmpty() || emoji.isEmpty()) break;
                        JSONObject updated = toggleReaction(targetId, emoji, clientId);
                        if (updated != null) broadcastAll(updated);
                        break;
                    }
                    case "vote_poll": {
                        String targetId = msg.optString("messageId", "");
                        int idx = msg.optInt("optionIndex", -1);
                        JSONObject updated = votePoll(targetId, idx, clientId);
                        if (updated != null) broadcastAll(updated);
                        break;
                    }
                    case "edit_msg": {
                        String targetId = msg.optString("messageId", "");
                        String newText = msg.optString("text", "").trim();
                        JSONObject ev = editMsg(targetId, newText, clientId);
                        if (ev != null) broadcastAll(ev);
                        break;
                    }
                    case "delete_msg": {
                        String targetId = msg.optString("messageId", "");
                        JSONObject ev = deleteMsg(targetId, clientId);
                        if (ev != null) broadcastAll(ev);
                        break;
                    }
                    case "pin_msg": {
                        if (!clientId.equals(adminClientId)) break;
                        String targetId = msg.optString("messageId", "");
                        pinnedMessage = targetId.isEmpty() ? null : findMsg(targetId);
                        saveHistoryAsync();
                        JSONObject ev = new JSONObject();
                        ev.put("type", "pinned_update");
                        ev.put("room", DEFAULT_GROUP);
                        ev.put("pinned", pinnedMessage != null ? pinnedMessage : JSONObject.NULL);
                        broadcastAll(ev);
                        break;
                    }
                    case "clear": {
                        if (!clientId.equals(adminClientId)) break;
                        history.clear();
                        pinnedMessage = null;
                        saveHistoryAsync();
                        JSONObject ev = new JSONObject();
                        ev.put("type", "cleared");
                        ev.put("room", DEFAULT_GROUP);
                        broadcastAll(ev);
                        break;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "WS message error: " + e.getMessage());
            }
        }

        @Override
        protected void onPong(WebSocketFrame pong) {}

        @Override
        protected void onException(IOException exception) {
            webClients.remove(this);
        }

        void sendJsonObj(JSONObject obj) {
            try {
                if (isOpen()) send(obj.toString());
            } catch (IOException ignored) {}
        }
    }

    private void ensureAdmin(String candidateId) {
        if (adminClientId == null) {
            adminClientId = candidateId;
            return;
        }
        for (ChatWebSocket c : webClients) {
            if (c.clientId.equals(adminClientId)) return;
        }
        adminClientId = candidateId;
    }

    private JSONObject buildGroupsPayload() throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("type", "groups");
        JSONArray arr = new JSONArray();
        JSONObject g = new JSONObject();
        g.put("name", DEFAULT_GROUP);
        g.put("kind", "public");
        g.put("discoverable", true);
        g.put("count", webClients.size());
        arr.put(g);
        obj.put("groups", arr);
        return obj;
    }

    private JSONObject buildHistoryPayload() throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("type", "history");
        obj.put("room", DEFAULT_GROUP);
        synchronized (history) {
            obj.put("messages", new JSONArray(history));
        }
        obj.put("pinned", pinnedMessage != null ? pinnedMessage : JSONObject.NULL);
        obj.put("adminClientId", adminClientId != null ? adminClientId : JSONObject.NULL);
        return obj;
    }

    private void broadcastGroupState() {
        try {
            JSONArray members = new JSONArray();
            Set<String> onlineIds = new HashSet<>();
            for (ChatWebSocket c : webClients) {
                onlineIds.add(c.clientId);
                JSONObject m = new JSONObject();
                m.put("name", c.name);
                m.put("realName", c.shareRealName ? c.realName : "");
                m.put("avatar", c.avatar);
                m.put("transport", c.transport);
                m.put("clientId", c.clientId);
                m.put("isAdmin", c.clientId.equals(adminClientId));
                m.put("muted", mutedClientIds.contains(c.clientId));
                m.put("online", true);
                members.put(m);
            }
            for (Map.Entry<String, JSONObject> e : offlineUsers.entrySet()) {
                if (!onlineIds.contains(e.getKey())) members.put(e.getValue());
            }
            JSONObject membersPayload = new JSONObject();
            membersPayload.put("type", "members");
            membersPayload.put("room", DEFAULT_GROUP);
            membersPayload.put("adminClientId", adminClientId != null ? adminClientId : JSONObject.NULL);
            membersPayload.put("members", members);
            broadcastAll(membersPayload);
            broadcastAll(buildGroupsPayload());
        } catch (Exception ignored) {}
    }

    private void broadcastAll(JSONObject obj) {
        String s = obj.toString();
        for (ChatWebSocket c : webClients) {
            try {
                if (c.isOpen()) c.send(s);
            } catch (IOException ignored) {}
        }
    }

    private void broadcastExcept(JSONObject obj, ChatWebSocket exclude) {
        String s = obj.toString();
        for (ChatWebSocket c : webClients) {
            if (c == exclude) continue;
            try {
                if (c.isOpen()) c.send(s);
            } catch (IOException ignored) {}
        }
    }

    private void broadcastToTcp(JSONObject obj) {
        byte[] bytes = (obj.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        for (Socket s : tcpClients) {
            try {
                OutputStream os = s.getOutputStream();
                os.write(bytes);
                os.flush();
            } catch (IOException ignored) {}
        }
    }

    private boolean markSeen(String id) {
        if (id == null || id.isEmpty()) return false;
        synchronized (seenMessageIds) {
            if (seenMessageIds.contains(id)) return false;
            seenMessageIds.add(id);
            if (seenMessageIds.size() > 1000) {
                Iterator<String> it = seenMessageIds.iterator();
                for (int i = 0; i < 200 && it.hasNext(); i++) {
                    it.next();
                    it.remove();
                }
            }
            return true;
        }
    }

    private void addHistory(JSONObject entry) {
        synchronized (history) {
            history.add(entry);
            while (history.size() > MAX_HISTORY) history.remove(0);
        }
        saveHistoryAsync();
    }

    private JSONObject findMsg(String id) {
        synchronized (history) {
            for (JSONObject m : history) {
                if (id.equals(m.optString("id"))) return m;
            }
        }
        return null;
    }

    private JSONObject toggleReaction(String msgId, String emoji, String clientId) throws Exception {
        JSONObject m = findMsg(msgId);
        if (m == null) return null;
        JSONObject reactions = m.optJSONObject("reactions");
        if (reactions == null) reactions = new JSONObject();
        JSONArray users = reactions.optJSONArray(emoji);
        if (users == null) users = new JSONArray();
        JSONArray next = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < users.length(); i++) {
            String u = users.optString(i);
            if (clientId.equals(u)) removed = true;
            else next.put(u);
        }
        if (!removed) next.put(clientId);
        if (next.length() == 0) reactions.remove(emoji);
        else reactions.put(emoji, next);
        m.put("reactions", reactions);
        saveHistoryAsync();
        JSONObject ev = new JSONObject();
        ev.put("type", "reaction_update");
        ev.put("room", DEFAULT_GROUP);
        ev.put("messageId", msgId);
        ev.put("reactions", reactions);
        return ev;
    }

    private JSONObject votePoll(String msgId, int idx, String clientId) throws Exception {
        JSONObject m = findMsg(msgId);
        if (m == null) return null;
        JSONArray opts = m.optJSONArray("pollOptions");
        if (opts == null || idx < 0 || idx >= opts.length()) return null;
        for (int i = 0; i < opts.length(); i++) {
            JSONObject opt = opts.getJSONObject(i);
            JSONArray votes = opt.optJSONArray("votes");
            if (votes == null) votes = new JSONArray();
            JSONArray next = new JSONArray();
            for (int j = 0; j < votes.length(); j++) {
                if (!clientId.equals(votes.optString(j))) next.put(votes.optString(j));
            }
            if (i == idx) next.put(clientId);
            opt.put("votes", next);
        }
        saveHistoryAsync();
        JSONObject ev = new JSONObject();
        ev.put("type", "poll_update");
        ev.put("room", DEFAULT_GROUP);
        ev.put("messageId", msgId);
        ev.put("pollOptions", opts);
        return ev;
    }

    private JSONObject editMsg(String msgId, String text, String clientId) throws Exception {
        if (text.isEmpty()) return null;
        JSONObject m = findMsg(msgId);
        if (m == null || !clientId.equals(m.optString("clientId"))) return null;
        m.put("text", text);
        m.put("edited", true);
        saveHistoryAsync();
        JSONObject ev = new JSONObject();
        ev.put("type", "msg_edited");
        ev.put("room", DEFAULT_GROUP);
        ev.put("messageId", msgId);
        ev.put("text", text);
        return ev;
    }

    private JSONObject deleteMsg(String msgId, String clientId) throws Exception {
        synchronized (history) {
            for (int i = 0; i < history.size(); i++) {
                JSONObject m = history.get(i);
                if (msgId.equals(m.optString("id")) && (clientId.equals(m.optString("clientId")) || clientId.equals(adminClientId))) {
                    history.remove(i);
                    saveHistoryAsync();
                    JSONObject ev = new JSONObject();
                    ev.put("type", "msg_deleted");
                    ev.put("room", DEFAULT_GROUP);
                    ev.put("messageId", msgId);
                    return ev;
                }
            }
        }
        return null;
    }

    private void loadHistory() {
        try {
            if (!historyFile.exists()) return;
            JSONObject root = new JSONObject(readFileText(historyFile));
            JSONObject gen = root.optJSONObject(DEFAULT_GROUP);
            if (gen != null) {
                JSONArray arr = gen.optJSONArray("history");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        history.add(arr.getJSONObject(i));
                    }
                }
                pinnedMessage = gen.optJSONObject("pinned");
            }
        } catch (Exception ignored) {}
    }

    private void saveHistoryAsync() {
        new Thread(() -> {
            try {
                JSONObject gen = new JSONObject();
                synchronized (history) {
                    gen.put("history", new JSONArray(history));
                }
                if (pinnedMessage != null) gen.put("pinned", pinnedMessage);
                JSONObject root = new JSONObject();
                root.put(DEFAULT_GROUP, gen);
                writeFileText(historyFile, root.toString(2));
            } catch (Exception ignored) {}
        }, "TcpTalk-SaveHistory").start();
    }

    private void loadPinConfig() {
        try {
            if (pinFile.exists()) {
                pinConfig = new JSONObject(readFileText(pinFile));
            }
        } catch (Exception ignored) {}
    }

    private void savePinConfig(JSONObject cfg) {
        pinConfig = cfg;
        try {
            writeFileText(pinFile, cfg.toString(2));
        } catch (Exception ignored) {}
    }

    private void loadIpNames() {
        try {
            if (!ipNamesFile.exists()) return;
            JSONObject obj = new JSONObject(readFileText(ipNamesFile));
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject v = obj.optJSONObject(k);
                if (v != null && v.has("name")) knownNames.put(k, v.optString("name"));
            }
        } catch (Exception ignored) {}
    }

    private void rememberName(String ip, String deviceId, String name) {
        String clean = name.trim();
        if (clean.isEmpty()) return;
        knownNames.put(clientKey(ip, deviceId), clean);
        knownNames.put(ip, clean);
        new Thread(() -> {
            try {
                JSONObject obj = new JSONObject();
                for (Map.Entry<String, String> e : knownNames.entrySet()) {
                    JSONObject entry = new JSONObject();
                    entry.put("name", e.getValue());
                    entry.put("updatedAt", System.currentTimeMillis());
                    obj.put(e.getKey(), entry);
                }
                writeFileText(ipNamesFile, obj.toString(2));
            } catch (Exception ignored) {}
        }).start();
    }

    private static String clientKey(String ip, String deviceId) {
        return (deviceId != null && !deviceId.isEmpty()) ? ip + "::" + deviceId : ip;
    }

    private static String getClientIp(IHTTPSession session) {
        String ip = session.getRemoteIpAddress();
        if (ip == null) return "";
        return ip.startsWith("::ffff:") ? ip.substring(7) : ip;
    }

    private static boolean isLocalIp(String ip) {
        return "127.0.0.1".equals(ip) || "::1".equals(ip) || "localhost".equals(ip) || getLocalIPv4s().contains(ip);
    }

    public static List<String> getLocalIPv4s() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host != null && !host.startsWith("169.254.")) ips.add(host);
                    }
                }
            }
        } catch (Exception ignored) {}
        return ips;
    }

    private static JSONObject readJsonBody(IHTTPSession session) throws Exception {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String body = files.get("postData");
        return (body != null && !body.isEmpty()) ? new JSONObject(body) : new JSONObject();
    }

    private static Response jsonResponse(Response.Status status, String json) {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", json);
    }

    private static String sanitizeRel(String raw) {
        return raw.replace("..", "").replaceAll("^/+", "");
    }

    private static String mimeFor(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json; charset=utf-8";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        return "application/octet-stream";
    }

    private static byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static String readFileText(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            return new String(readAllBytes(fis), StandardCharsets.UTF_8);
        }
    }

    private static void writeFileText(File f, String text) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String hashSecret(String secret, String saltHex) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(secret.toCharArray(), saltHex.getBytes(StandardCharsets.UTF_8), 20000, 256);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] hash = skf.generateSecret(spec).getEncoded();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte x : hash) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static boolean verifyPinSecret(String secret, String saltHex, String expectedHex) throws Exception {
        String actual = hashSecret(secret, saltHex);
        return MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8), expectedHex.getBytes(StandardCharsets.UTF_8));
    }

    private static String generateRecoveryCode() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        SecureRandom rng = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == 4) sb.append('-');
            sb.append(chars.charAt(rng.nextInt(chars.length())));
        }
        return sb.toString();
    }

    private static String issueToken(String secret) throws Exception {
        String issued = String.valueOf(System.currentTimeMillis());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] sig = mac.doFinal(issued.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(issued).append('.');
        for (byte x : sig) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String nowIso() {
        return java.time.Instant.now().toString();
    }
}
