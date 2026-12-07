package com.tcptalk.app;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@CapacitorPlugin(name = "TcpTalk")
public class TcpTalkPlugin extends Plugin {

    @PluginMethod
    public void startHost(PluginCall call) {
        Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED && getActivity() != null) {
                getActivity().requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
            }
        }
        Intent svc = new Intent(ctx, TcpTalkServerService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(svc);
        } else {
            ctx.startService(svc);
        }
        new Thread(() -> {
            for (int i = 0; i < 20 && !TcpTalkServerService.isRunning(); i++) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            JSObject ret = buildStatusObject();
            call.resolve(ret);
        }).start();
    }

    @PluginMethod
    public void stopHost(PluginCall call) {
        Context ctx = getContext();
        ctx.stopService(new Intent(ctx, TcpTalkServerService.class));
        JSObject ret = new JSObject();
        ret.put("running", false);
        call.resolve(ret);
    }

    @PluginMethod
    public void getHostStatus(PluginCall call) {
        call.resolve(buildStatusObject());
    }

    @PluginMethod
    public void scanHosts(PluginCall call) {
        int timeoutMs = call.getInt("timeoutMs", 1800);
        new Thread(() -> {
            Map<String, JSONObject> found = new LinkedHashMap<>();
            for (JSONObject p : TcpTalkServerService.getDiscoveredPeers()) {
                found.put(p.optString("nodeId", p.optString("ip")), p);
            }

            WifiManager.MulticastLock lock = null;
            DatagramSocket sock = null;
            try {
                WifiManager wm = (WifiManager) getContext().getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    lock = wm.createMulticastLock("TcpTalk::ScanLock");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.setBroadcast(true);
                sock.bind(new InetSocketAddress("0.0.0.0", TcpTalkServerService.DISCOVERY_PORT));
                sock.setSoTimeout(350);

                long deadline = System.currentTimeMillis() + timeoutMs;
                byte[] buf = new byte[4096];
                while (System.currentTimeMillis() < deadline) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        sock.receive(pkt);
                        String raw = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                        JSONObject data = new JSONObject(raw);
                        if (!"wifi-chat".equals(data.optString("app"))) continue;
                        String id = data.optString("nodeId", pkt.getAddress().getHostAddress());
                        JSONObject peer = new JSONObject();
                        peer.put("nodeId", id);
                        peer.put("name", data.optString("name", "Host Phone"));
                        peer.put("ip", pkt.getAddress().getHostAddress());
                        peer.put("httpPort", data.optInt("httpPort", TcpTalkServer.HTTP_PORT));
                        peer.put("tcpPort", data.optInt("tcpPort", TcpTalkServer.TCP_PORT));
                        found.put(id, peer);
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {
            } finally {
                if (sock != null) try { sock.close(); } catch (Exception ignored) {}
                if (lock != null && lock.isHeld()) try { lock.release(); } catch (Exception ignored) {}
            }

            JSArray hostsArr = new JSArray();
            for (JSONObject p : found.values()) hostsArr.put(p);
            JSObject ret = new JSObject();
            ret.put("hosts", hostsArr);
            ret.put("localIPs", new JSArray(TcpTalkServer.getLocalIPv4s()));
            call.resolve(ret);
        }, "TcpTalk-Scan").start();
    }

    private JSObject buildStatusObject() {
        List<String> ips = TcpTalkServer.getLocalIPv4s();
        JSObject ret = new JSObject();
        ret.put("running", TcpTalkServerService.isRunning());
        ret.put("httpPort", TcpTalkServer.HTTP_PORT);
        ret.put("tcpPort", TcpTalkServer.TCP_PORT);
        ret.put("ips", new JSArray(ips));
        ret.put("localUrl", "http://127.0.0.1:" + TcpTalkServer.HTTP_PORT);
        ret.put("shareUrl", ips.isEmpty() ? "" : "http://" + ips.get(0) + ":" + TcpTalkServer.HTTP_PORT);
        JSArray peers = new JSArray();
        for (JSONObject p : TcpTalkServerService.getDiscoveredPeers()) peers.put(p);
        ret.put("peers", peers);
        return ret;
    }
}
