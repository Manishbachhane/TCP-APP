package com.tcptalk.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class TcpTalkServerService extends Service {
    private static final String TAG = "TcpTalkService";
    private static final String CHANNEL_ID = "tcptalk_host_channel";
    private static final int NOTIF_ID = 8080;
    public static final int DISCOVERY_PORT = 41234;

    private static volatile boolean running = false;
    private static final String NODE_ID = UUID.randomUUID().toString();
    private static final Map<String, JSONObject> discoveredPeers = new ConcurrentHashMap<>();

    private TcpTalkServer server;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.MulticastLock multicastLock;
    private DatagramSocket udpSocket;
    private volatile boolean udpActive = false;

    public static boolean isRunning() {
        return running;
    }

    public static List<JSONObject> getDiscoveredPeers() {
        long now = System.currentTimeMillis();
        List<JSONObject> list = new ArrayList<>();
        for (Map.Entry<String, JSONObject> e : discoveredPeers.entrySet()) {
            JSONObject peer = e.getValue();
            if (now - peer.optLong("lastSeen", 0) <= 12000L) {
                list.add(peer);
            } else {
                discoveredPeers.remove(e.getKey());
            }
        }
        return list;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotification());
        acquireLocks();
        startServerAndDiscovery();
        return START_STICKY;
    }

    private void startServerAndDiscovery() {
        if (running && server != null) return;
        try {
            server = new TcpTalkServer(this, NODE_ID);
            server.startAll();
            running = true;
            startUdpDiscovery();
            updateNotification();
            Log.i(TAG, "TcpTalk embedded server started on :8080 and :5000");
        } catch (Exception e) {
            Log.e(TAG, "Failed to start server: " + e.getMessage(), e);
            running = false;
        }
    }

    private void startUdpDiscovery() {
        if (udpActive) return;
        udpActive = true;

        Thread listener = new Thread(() -> {
            try {
                udpSocket = new DatagramSocket(null);
                udpSocket.setReuseAddress(true);
                udpSocket.setBroadcast(true);
                udpSocket.bind(new InetSocketAddress("0.0.0.0", DISCOVERY_PORT));

                byte[] buf = new byte[4096];
                while (udpActive) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    udpSocket.receive(pkt);
                    String raw = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    try {
                        JSONObject data = new JSONObject(raw);
                        if (!"wifi-chat".equals(data.optString("app"))) continue;
                        String id = data.optString("nodeId", "");
                        if (id.isEmpty() || NODE_ID.equals(id)) continue;
                        JSONObject peer = new JSONObject();
                        peer.put("nodeId", id);
                        peer.put("name", data.optString("name", "Android Host"));
                        peer.put("ip", pkt.getAddress().getHostAddress());
                        peer.put("ips", data.optJSONArray("ips"));
                        peer.put("httpPort", data.optInt("httpPort", TcpTalkServer.HTTP_PORT));
                        peer.put("tcpPort", data.optInt("tcpPort", TcpTalkServer.TCP_PORT));
                        peer.put("lastSeen", System.currentTimeMillis());
                        discoveredPeers.put(id, peer);
                        if (server != null) server.setDiscoveredPeers(getDiscoveredPeers());
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                if (udpActive) Log.w(TAG, "UDP listener stopped: " + e.getMessage());
            }
        }, "TcpTalk-UDP-Listen");
        listener.setDaemon(true);
        listener.start();

        Thread beacon = new Thread(() -> {
            while (udpActive) {
                try {
                    if (udpSocket != null && !udpSocket.isClosed()) {
                        JSONObject payload = new JSONObject();
                        payload.put("app", "wifi-chat");
                        payload.put("nodeId", NODE_ID);
                        payload.put("name", Build.MODEL);
                        payload.put("httpPort", TcpTalkServer.HTTP_PORT);
                        payload.put("tcpPort", TcpTalkServer.TCP_PORT);
                        payload.put("ips", new JSONArray(TcpTalkServer.getLocalIPv4s()));
                        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);

                        for (InetAddress bcast : getBroadcastAddresses()) {
                            try {
                                udpSocket.send(new DatagramPacket(bytes, bytes.length, bcast, DISCOVERY_PORT));
                            } catch (Exception ignored) {}
                        }
                    }
                    if (server != null) server.setDiscoveredPeers(getDiscoveredPeers());
                } catch (Exception ignored) {}
                try {
                    Thread.sleep(2500);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "TcpTalk-UDP-Beacon");
        beacon.setDaemon(true);
        beacon.start();
    }

    public static List<InetAddress> getBroadcastAddresses() {
        Set<InetAddress> addrs = new HashSet<>();
        try {
            addrs.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address && ia.getBroadcast() != null) {
                        addrs.add(ia.getBroadcast());
                    }
                }
            }
        } catch (Exception ignored) {}
        return new ArrayList<>(addrs);
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TcpTalk::HostWakeLock");
                wakeLock.acquire();
            }
        } catch (Exception ignored) {}
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && multicastLock == null) {
                multicastLock = wm.createMulticastLock("TcpTalk::MulticastLock");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {}
        wakeLock = null;
        multicastLock = null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "TcpTalk Host Server",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Keeps local Wi-Fi/Hotspot chat server running in background");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        List<String> ips = TcpTalkServer.getLocalIPv4s();
        String text = ips.isEmpty()
                ? "Chat Host running on port 8080"
                : "Host active: http://" + ips.get(0) + ":8080";
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("TcpTalk Host Running")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification());
    }

    @Override
    public void onDestroy() {
        udpActive = false;
        running = false;
        if (udpSocket != null) {
            try { udpSocket.close(); } catch (Exception ignored) {}
            udpSocket = null;
        }
        if (server != null) {
            server.stopAll();
            server = null;
        }
        releaseLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
