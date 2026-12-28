package com.slipjet.game;

import android.app.Activity;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

public class MainActivity extends Activity {
    private static final int TCP = 47800, UDP = 47801;
    private WebView web;
    private WifiManager.MulticastLock lock;
    private volatile int run;               // bumps on every new attempt or stop
    private volatile ServerSocket server;
    private volatile DatagramSocket udp;
    private volatile Socket link;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        lock = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createMulticastLock("slipjet");
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Lan(), "LAN");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
    }

    @Override protected void onDestroy() { stopLan(); web.destroy(); super.onDestroy(); }

    private void js(int id, String fn, String a, String b) {
        runOnUiThread(() -> {
            if (id == run) web.evaluateJavascript(fn + "(" + JSONObject.quote(a) + "," + JSONObject.quote(b) + ")", null);
        });
    }

    private synchronized void stopLan() {
        run++;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        try { if (link != null) link.close(); } catch (IOException ignored) {}
        if (udp != null) udp.close();
        if (lock != null && lock.isHeld()) lock.release();
    }

    private static BufferedReader reader(Socket s) throws IOException {
        return new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
    }

    private static void send(Socket s, String line) throws IOException {
        s.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    class Lan {
        @JavascriptInterface public void stop() { stopLan(); }

        /** Waits for a joiner, hands over the offer and returns the answer to the page. */
        @JavascriptInterface public void host(String offer) {
            stopLan();
            final int id = run;
            lock.acquire();
            new Thread(() -> {                       // answers "who is hosting?"
                try (DatagramSocket d = new DatagramSocket(null)) {
                    d.setReuseAddress(true);
                    d.bind(new InetSocketAddress(UDP));
                    udp = d;
                    byte[] buf = new byte[64], yes = "SLIPJET!".getBytes();
                    while (id == run) {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        d.receive(p);
                        if (new String(buf, 0, p.getLength()).equals("SLIPJET?"))
                            d.send(new DatagramPacket(yes, yes.length, p.getSocketAddress()));
                    }
                } catch (IOException ignored) {}
            }).start();
            new Thread(() -> {
                try (ServerSocket ss = new ServerSocket()) {
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(TCP));
                    server = ss;
                    try (Socket s = ss.accept()) {
                        link = s;
                        s.setSoTimeout(15000);
                        send(s, offer);
                        String answer = reader(s).readLine();
                        if (answer != null) js(id, "onLanAnswer", answer, s.getInetAddress().getHostAddress());
                    }
                } catch (IOException e) {
                    js(id, "onLanError", "Couldn't host. Check Wi-Fi or hotspot and try again.", "");
                }
            }).start();
        }

        /** Looks for a host on the local network and returns its offer to the page. */
        @JavascriptInterface public void join() {
            stopLan();
            final int id = run;
            lock.acquire();
            new Thread(() -> {
                try (DatagramSocket d = new DatagramSocket()) {
                    udp = d;
                    d.setBroadcast(true);
                    d.setSoTimeout(1000);
                    byte[] ask = "SLIPJET?".getBytes(), buf = new byte[64];
                    for (int i = 0; i < 20 && id == run; i++) {
                        shout(d, ask, InetAddress.getByName("255.255.255.255"));
                        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                            for (InterfaceAddress a : n.getInterfaceAddresses())
                                if (a.getBroadcast() != null) shout(d, ask, a.getBroadcast());
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        try { d.receive(p); } catch (SocketTimeoutException e) { continue; }
                        if (!new String(buf, 0, p.getLength()).equals("SLIPJET!")) continue;
                        Socket s = new Socket();
                        s.connect(new InetSocketAddress(p.getAddress(), TCP), 5000);
                        s.setSoTimeout(15000);
                        link = s;
                        String offer = reader(s).readLine();
                        if (offer != null) js(id, "onLanOffer", offer, p.getAddress().getHostAddress());
                        return;
                    }
                    js(id, "onLanError", "No host found. Is your friend hosting on the same Wi-Fi?", "");
                } catch (IOException e) {
                    js(id, "onLanError", "Couldn't join. Check Wi-Fi or hotspot and try again.", "");
                }
            }).start();
        }

        private void shout(DatagramSocket d, byte[] msg, InetAddress to) {
            try { d.send(new DatagramPacket(msg, msg.length, to, UDP)); } catch (IOException ignored) {}
        }

        @JavascriptInterface public void answer(String answer) {
            final Socket s = link;
            new Thread(() -> {
                try { send(s, answer); s.close(); } catch (Exception ignored) {}
            }).start();
        }
    }
}
