package com.slipjet.game;

import android.app.Activity;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {
    private static final int TCP = 47800, UDP = 47801;
    private WebView web;
    private WifiManager.MulticastLock lock;
    private WifiManager.WifiLock awake;     // stops Wi-Fi power saving from holding packets back
    private volatile int run;               // bumps on every new attempt or stop
    private volatile ServerSocket server;
    private volatile DatagramSocket udp;
    private final Map<Integer,Peer> peers = new ConcurrentHashMap<>();
    private volatile String info = "";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        lock = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createMulticastLock("slipjet");
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        // 4 is WIFI_MODE_FULL_LOW_LATENCY (Android 10+), 3 is WIFI_MODE_FULL_HIGH_PERF
        awake = wifi.createWifiLock(Build.VERSION.SDK_INT >= 29 ? 4 : 3, "slipjet");
        awake.setReferenceCounted(false);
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
        if (udp != null) udp.close();
        for (Peer p : peers.values()) p.close();
        peers.clear();
        if (lock != null && lock.isHeld()) lock.release();
        if (awake != null && awake.isHeld()) awake.release();
    }

    /** One connection; writes are queued so the page never waits on the network. */
    private static class Peer {
        final Socket s;
        final AtomicInteger waiting = new AtomicInteger();
        final ExecutorService out = Executors.newSingleThreadExecutor();
        volatile boolean web;               // a browser player
        Peer(Socket s) { this.s = s; }
        void send(String line) {
            // positions go out of date at once: on a slow link, skip them instead of queueing them
            if (waiting.get() > 3 && (line.startsWith("{\"t\":\"s\",") || line.startsWith("{\"t\":\"ss\","))) return;
            byte[] data = (web ? line : line + "\n").getBytes(StandardCharsets.UTF_8);
            raw(web ? frame(1, data) : data);
        }
        void raw(byte[] bytes) {
            waiting.incrementAndGet();
            try { out.execute(() -> {
                try { s.getOutputStream().write(bytes); }
                catch (IOException e) { shut(); }
                finally { waiting.decrementAndGet(); }
            }); } catch (RejectedExecutionException ignored) {}
        }
        void shut() { try { s.close(); } catch (IOException ignored) {} }
        void close() { try { out.execute(this::shut); out.shutdown(); } catch (RejectedExecutionException ignored) {} }
    }

    private void listen(int gen, int pid, Peer p) {
        try {
            InputStream in = new BufferedInputStream(p.s.getInputStream());
            String line;
            while (gen == run && (line = readLine(in)) != null) js(gen, "onNet", String.valueOf(pid), line);
        } catch (IOException ignored) {}
        gone(gen, pid, p);
    }

    private void gone(int gen, int pid, Peer p) {
        peers.remove(pid, p);
        p.close();
        js(gen, "onNetGone", String.valueOf(pid), "");
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') return new String(line.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
            if (line.size() > 1 << 20) break;
            line.write(c);
        }
        return null;
    }

    /** Sorts a new connection: an app player, a browser asking for the game, or a browser joining. */
    private void greet(int gen, int pid, Socket s) {
        Peer p = new Peer(s);
        boolean joined = false;
        try {
            s.setSoTimeout(10000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String first = readLine(in);
            if (first == null || gen != run) return;
            if (!first.startsWith("GET ")) {            // app player
                s.setSoTimeout(0);
                peers.put(pid, p);
                joined = true;
                js(gen, "onNet", String.valueOf(pid), first);
                String line;
                while (gen == run && (line = readLine(in)) != null) js(gen, "onNet", String.valueOf(pid), line);
                return;
            }
            String path = first.split(" ")[1], key = null, header;
            while ((header = readLine(in)) != null && !header.isEmpty())
                if (header.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) key = header.substring(18).trim();
            OutputStream o = s.getOutputStream();
            if (key == null) { serve(o, path); return; }
            String accept = Base64.encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)), Base64.NO_WRAP);
            o.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                    + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            s.setSoTimeout(0);
            p.web = true;
            peers.put(pid, p);
            joined = true;
            frames(gen, pid, p, new DataInputStream(in));
        } catch (IOException | NoSuchAlgorithmException | ArrayIndexOutOfBoundsException ignored) {
        } finally {
            if (joined) gone(gen, pid, p);
            else p.close();
        }
    }

    private void serve(OutputStream o, String path) throws IOException {
        byte[] body = null;
        String type = "text/html; charset=utf-8";
        if (path.equals("/room")) {
            body = info.getBytes(StandardCharsets.UTF_8);
            type = "application/json";
        } else if (path.equals("/") || path.startsWith("/?") || path.equals("/index.html")) {
            try (InputStream page = getAssets().open("index.html")) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                for (int n; (n = page.read(buf)) != -1; ) all.write(buf, 0, n);
                body = all.toByteArray();
            }
        }
        String status = body == null ? "404 Not Found" : "200 OK";
        if (body == null) body = new byte[0];
        o.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        o.write(body);
        o.flush();
    }

    /** Reads WebSocket messages from a browser player. */
    private void frames(int gen, int pid, Peer p, DataInputStream in) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        while (gen == run) {
            int head = in.readUnsignedByte(), next = in.readUnsignedByte(), op = head & 15;
            long len = next & 127;
            if (len == 126) len = in.readUnsignedShort();
            else if (len == 127) len = in.readLong();
            if (len < 0 || len + message.size() > 1 << 20 || (next & 128) == 0) return;
            byte[] mask = new byte[4], data = new byte[(int) len];
            in.readFully(mask);
            in.readFully(data);
            for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
            if (op == 8) return;                                    // closed
            if (op == 9) { p.raw(frame(10, data)); continue; }      // ping
            if (op > 2) continue;
            message.write(data);
            if ((head & 128) != 0) {
                js(gen, "onNet", String.valueOf(pid), new String(message.toByteArray(), StandardCharsets.UTF_8));
                message.reset();
            }
        }
    }

    private static byte[] frame(int op, byte[] data) {
        ByteArrayOutputStream f = new ByteArrayOutputStream(data.length + 10);
        f.write(128 | op);
        if (data.length < 126) f.write(data.length);
        else if (data.length < 65536) { f.write(126); f.write(data.length >> 8); f.write(data.length & 255); }
        else { f.write(127); for (int i = 7; i >= 0; i--) f.write((int) ((long) data.length >> (8 * i)) & 255); }
        f.write(data, 0, data.length);
        return f.toByteArray();
    }

    /** The host's address on the Wi-Fi or hotspot, for browser players to type in. */
    private static String address() {
        String other = "";
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName();
                if (!n.isUp() || n.isLoopback() || name.matches("(rmnet|ccmni|tun|dummy).*")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String url = "http://" + a.getHostAddress() + ":" + TCP;
                    if (name.matches("(wlan|swlan|softap|ap).*")) return url;
                    other = url;
                }
            }
        } catch (SocketException ignored) {}
        return other;
    }

    /** Raw mouse input while playing: the cursor is hidden and never stops at the screen edge. */
    private void capture(boolean on) {
        if (Build.VERSION.SDK_INT < 26) return;
        turnX = turnY = 0;
        if (!on) { web.releasePointerCapture(); return; }
        web.setFocusableInTouchMode(true);
        web.requestFocus();
        web.setOnCapturedPointerListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_MOVE) {
                float x = 0, y = 0;
                for (int i = 0; i < e.getHistorySize(); i++) {
                    x += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, i);
                    y += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, i);
                }
                x += e.getAxisValue(MotionEvent.AXIS_RELATIVE_X);
                y += e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y);
                turnX += x;
                turnY += y;
                turn();
            } else if (a == MotionEvent.ACTION_BUTTON_PRESS || a == MotionEvent.ACTION_BUTTON_RELEASE) {
                int b = e.getActionButton() == MotionEvent.BUTTON_PRIMARY ? 0 : 2;
                page("onNativeButton(" + b + "," + (a == MotionEvent.ACTION_BUTTON_PRESS) + ")");
            } else if (a == MotionEvent.ACTION_SCROLL) {
                page("onNativeWheel()");
            }
            return true;
        });
        web.requestPointerCapture();
    }

    private float turnX, turnY;
    private boolean turning;

    /** Only one movement is ever on its way to the page; the rest add up meanwhile, so nothing queues. */
    private void turn() {
        if (turning || (turnX == 0 && turnY == 0)) return;
        turning = true;
        String call = "window.onNativeMouse&&onNativeMouse(" + turnX + "," + turnY + ")";
        turnX = turnY = 0;
        web.evaluateJavascript(call, done -> {
            turning = false;
            turn();
        });
    }

    private void page(String call) { web.evaluateJavascript("window." + call, null); }

    @Override public void onPointerCaptureChanged(boolean on) {
        super.onPointerCaptureChanged(on);
        page("onNativeLock&&onNativeLock(" + on + ")");
    }

    class Lan {
        @JavascriptInterface public void capture(boolean on) { runOnUiThread(() -> MainActivity.this.capture(on)); }
        @JavascriptInterface public String address() { return MainActivity.address(); }
        @JavascriptInterface public void stop() { stopLan(); }
        @JavascriptInterface public void info(String json) { info = json; }
        @JavascriptInterface public void kick(int pid) { Peer p = peers.get(pid); if (p != null) p.close(); }
        @JavascriptInterface public void send(int pid, String line) { Peer p = peers.get(pid); if (p != null) p.send(line); }

        @JavascriptInterface public void host(String json) {
            stopLan();
            info = json;
            final int gen = run;
            lock.acquire();
            awake.acquire();
            new Thread(() -> {
                try (DatagramSocket d = new DatagramSocket(null)) {
                    d.setReuseAddress(true);
                    d.bind(new InetSocketAddress(UDP));
                    udp = d;
                    byte[] buf = new byte[64];
                    while (gen == run) {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        d.receive(p);
                        byte[] yes = ("SJ2!" + info).getBytes(StandardCharsets.UTF_8);
                        if (new String(buf, 0, p.getLength()).equals("SJ2?")) d.send(new DatagramPacket(yes, yes.length, p.getSocketAddress()));
                    }
                } catch (IOException ignored) {}
            }).start();
            new Thread(() -> {
                try (ServerSocket ss = new ServerSocket()) {
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(TCP));
                    server = ss;
                    for (int next = 1; gen == run; next++) {
                        final Socket s = ss.accept();
                        s.setTcpNoDelay(true);
                        final int pid = next;
                        new Thread(() -> greet(gen, pid, s)).start();
                    }
                } catch (IOException e) {
                    js(gen, "onLanError", "Couldn't host. Check Wi-Fi or hotspot and try again.", "");
                }
            }).start();
        }

        @JavascriptInterface public void find() {
            stopLan();
            final int gen = run;
            lock.acquire();
            new Thread(() -> {
                try (DatagramSocket d = new DatagramSocket()) {
                    udp = d;
                    d.setBroadcast(true);
                    d.setSoTimeout(300);
                    byte[] ask = "SJ2?".getBytes(), buf = new byte[2048];
                    for (int i = 0; i < 10 && gen == run; i++) {
                        shout(d, ask, InetAddress.getByName("255.255.255.255"));
                        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                            for (InterfaceAddress a : n.getInterfaceAddresses())
                                if (a.getBroadcast() != null) shout(d, ask, a.getBroadcast());
                        try {
                            while (gen == run) {
                                DatagramPacket p = new DatagramPacket(buf, buf.length);
                                d.receive(p);
                                String t = new String(buf, 0, p.getLength(), StandardCharsets.UTF_8);
                                if (t.startsWith("SJ2!")) js(gen, "onRoom", p.getAddress().getHostAddress(), t.substring(4));
                            }
                        } catch (SocketTimeoutException ignored) {}
                    }
                } catch (IOException ignored) {}
            }).start();
        }

        @JavascriptInterface public void connect(String ip) {
            stopLan();
            final int gen = run;
            awake.acquire();
            new Thread(() -> {
                try {
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress(ip, TCP), 5000);
                    s.setTcpNoDelay(true);
                    Peer p = new Peer(s);
                    peers.put(0, p);
                    js(gen, "onNetUp", "", "");
                    listen(gen, 0, p);
                } catch (IOException e) {
                    js(gen, "onLanError", "Couldn't join that room.", "");
                }
            }).start();
        }

        private void shout(DatagramSocket d, byte[] msg, InetAddress to) {
            try { d.send(new DatagramPacket(msg, msg.length, to, UDP)); } catch (IOException ignored) {}
        }
    }
}
