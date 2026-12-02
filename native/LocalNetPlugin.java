package com.deaddeal.game;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(name = "LocalNet")
public class LocalNetPlugin extends Plugin {

    private static final String GAME_ID = "dead-deal";
    private static final int TCP_PORT = 47631;
    private static final int UDP_PORT = 47632;

    private final ExecutorService exec = Executors.newCachedThreadPool();
    private final Map<String, JSObject> rooms = new ConcurrentHashMap<>();

    private ServerSocket serverSocket;
    private Socket clientSocket;
    private BufferedWriter clientOut;
    private BufferedReader clientIn;
    private DatagramSocket beaconSocket;
    private DatagramSocket discoverSocket;
    private WifiManager.MulticastLock multicastLock;

    private Thread acceptThread;
    private Thread readThread;
    private Thread beaconThread;
    private Thread discoverThread;

    private volatile boolean hosting = false;
    private volatile boolean discovering = false;
    private volatile boolean connected = false;
    private volatile String roomCode = "";

    private final Object sendLock = new Object();

    @PluginMethod
    public void startHost(PluginCall call) {
        stopAllInternal();
        String room = call.getString("room", String.valueOf(1000 + (int) (Math.random() * 9000)));
        int port = call.getInt("port", TCP_PORT);
        roomCode = room;

        try {
            serverSocket = new ServerSocket(port);
            serverSocket.setReuseAddress(true);
            hosting = true;
            acquireMulticast();

            acceptThread = new Thread(() -> {
                while (hosting) {
                    try {
                        Socket s = serverSocket.accept();
                        attachClient(s);
                    } catch (Exception e) {
                        if (hosting) emitError("accept: " + e.getMessage());
                        break;
                    }
                }
            }, "dd-accept");
            acceptThread.start();

            startBeacon(port);

            JSObject ret = new JSObject();
            ret.put("room", room);
            ret.put("ip", localIp());
            ret.put("port", port);
            call.resolve(ret);
        } catch (Exception e) {
            hosting = false;
            call.reject("Не удалось открыть комнату: " + e.getMessage());
        }
    }

    @PluginMethod
    public void stopHost(PluginCall call) {
        hosting = false;
        closeServer();
        call.resolve();
    }

    @PluginMethod
    public void startDiscovery(PluginCall call) {
        if (discovering) {
            call.resolve();
            return;
        }
        rooms.clear();
        discovering = true;
        acquireMulticast();

        discoverThread = new Thread(() -> {
            try {
                discoverSocket = new DatagramSocket(null);
                discoverSocket.setReuseAddress(true);
                discoverSocket.setBroadcast(true);
                discoverSocket.bind(new InetSocketAddress(UDP_PORT));
                discoverSocket.setSoTimeout(400);

                byte[] buf = new byte[2048];
                while (discovering) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        discoverSocket.receive(p);
                        String raw = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                        JSONObject j = new JSONObject(raw);
                        if (!GAME_ID.equals(j.optString("game"))) continue;

                        String room = j.optString("room");
                        String ip = j.optString("ip");
                        int port = j.optInt("port", TCP_PORT);
                        if (room.isEmpty() || ip.isEmpty()) continue;

                        JSObject roomObj = new JSObject();
                        roomObj.put("room", room);
                        roomObj.put("ip", ip);
                        roomObj.put("port", port);
                        roomObj.put("name", j.optString("name", "DEAD DEAL"));
                        roomObj.put("ts", System.currentTimeMillis());
                        rooms.put(room + "@" + ip, roomObj);
                        notifyListeners("room", roomObj);
                    } catch (SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        if (discovering) emitError("discovery: " + e.getMessage());
                    }
                }
            } catch (Exception e) {
                discovering = false;
                emitError("discovery bind: " + e.getMessage());
            }
        }, "dd-discover");
        discoverThread.start();
        call.resolve();
    }

    @PluginMethod
    public void stopDiscovery(PluginCall call) {
        discovering = false;
        closeDiscover();
        call.resolve();
    }

    @PluginMethod
    public void connect(PluginCall call) {
        String ip = call.getString("ip");
        int port = call.getInt("port", TCP_PORT);
        if (ip == null || ip.isEmpty()) {
            call.reject("ip required");
            return;
        }
        closeClient();

        exec.execute(() -> {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(ip, port), 4500);
                s.setTcpNoDelay(true);
                attachClient(s);
                call.resolve();
            } catch (Exception e) {
                call.reject("Не удалось подключиться: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void send(PluginCall call) {
        String data = call.getString("data", "");
        synchronized (sendLock) {
            if (clientOut == null) {
                call.reject("no connection");
                return;
            }
            try {
                clientOut.write(data);
                clientOut.write("\n");
                clientOut.flush();
                call.resolve();
            } catch (Exception e) {
                emitClose("send: " + e.getMessage());
                call.reject(e.getMessage());
            }
        }
    }

    @PluginMethod
    public void close(PluginCall call) {
        closeClient();
        call.resolve();
    }

    @PluginMethod
    public void stopAll(PluginCall call) {
        stopAllInternal();
        call.resolve();
    }

    @PluginMethod
    public void getIp(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("ip", localIp());
        call.resolve(ret);
    }

    @PluginMethod
    public void getRooms(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("rooms", new JSONArray(rooms.values()));
        call.resolve(ret);
    }

    private void acquireMulticast() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) return;
            WifiManager wm = (WifiManager) getContext()
                    .getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            multicastLock = wm.createMulticastLock("dd-local-net");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticast() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
        multicastLock = null;
    }

    private void attachClient(Socket s) {
        closeClient();
        try {
            clientSocket = s;
            clientOut = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            clientIn = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            connected = true;
            discovering = false;
            closeDiscover();

            JSObject ret = new JSObject();
            ret.put("ip", s.getInetAddress().getHostAddress());
            ret.put("port", s.getPort());
            notifyListeners("open", ret);

            readThread = new Thread(() -> {
                try {
                    String line;
                    while (connected && (line = clientIn.readLine()) != null) {
                        if (line.isEmpty()) continue;
                        JSObject msg = new JSObject();
                        msg.put("data", line);
                        notifyListeners("message", msg);
                    }
                } catch (Exception e) {
                    if (connected) emitClose("read: " + e.getMessage());
                } finally {
                    if (connected) emitClose("closed");
                }
            }, "dd-read");
            readThread.start();
        } catch (Exception e) {
            emitError("attach: " + e.getMessage());
        }
    }

    private void startBeacon(int port) {
        beaconThread = new Thread(() -> {
            try {
                beaconSocket = new DatagramSocket();
                beaconSocket.setBroadcast(true);
                while (hosting) {
                    JSONObject j = new JSONObject();
                    j.put("game", GAME_ID);
                    j.put("room", roomCode);
                    j.put("ip", localIp());
                    j.put("port", port);
                    j.put("name", "DEAD DEAL");
                    byte[] data = j.toString().getBytes(StandardCharsets.UTF_8);

                    sendBroadcast(data, "255.255.255.255");
                    Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
                    while (ifs.hasMoreElements()) {
                        NetworkInterface ni = ifs.nextElement();
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                            InetAddress b = ia.getBroadcast();
                            if (b != null) sendBroadcast(data, b.getHostAddress());
                        }
                    }
                    Thread.sleep(800);
                }
            } catch (Exception ignored) {
            }
        }, "dd-beacon");
        beaconThread.start();
    }

    private void sendBroadcast(byte[] data, String addr) {
        try {
            DatagramPacket p = new DatagramPacket(data, data.length, InetAddress.getByName(addr), UDP_PORT);
            beaconSocket.send(p);
        } catch (Exception ignored) {
        }
    }

    private String localIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    private void emitError(String message) {
        JSObject o = new JSObject();
        o.put("message", message);
        notifyListeners("error", o);
    }

    private void emitClose(String reason) {
        connected = false;
        JSObject o = new JSObject();
        o.put("reason", reason);
        notifyListeners("close", o);
    }

    private void closeServer() {
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        serverSocket = null;
        if (beaconSocket != null) beaconSocket.close();
        beaconSocket = null;
    }

    private void closeDiscover() {
        try {
            if (discoverSocket != null) discoverSocket.close();
        } catch (Exception ignored) {
        }
        discoverSocket = null;
    }

    private void closeClient() {
        connected = false;
        synchronized (sendLock) {
            try {
                if (clientSocket != null) clientSocket.close();
            } catch (Exception ignored) {
            }
            clientSocket = null;
            clientOut = null;
            clientIn = null;
        }
    }

    private void stopAllInternal() {
        hosting = false;
        discovering = false;
        closeServer();
        closeDiscover();
        closeClient();
        releaseMulticast();
    }

    @Override
    protected void handleOnDestroy() {
        stopAllInternal();
        exec.shutdownNow();
    }
}