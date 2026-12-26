// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.media.AudioDeviceInfo;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Streams HDMI PCM over LAN/USB TCP to the GameSub-TV PC server and receives HUD JSON snapshots. */
final class PcOffloadSession {
    private static final String TAG = "GameSubPcOffload";
    static final int DEFAULT_TCP_PORT = 37890;
    private static final int UDP_DISCOVERY_PORT = 37891;
    private static final byte[] DISCOVER_MAGIC = "GAMESUB_DISCOVER_V1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FRAME_MAGIC = {'G', 'S', 'P', '1'};
    private static final int MSG_CONFIG = 1;
    private static final int MSG_PCM = 2;
    private static final int SAMPLES_PER_SECOND = 96_000; // 48 kHz * 2 ch

    static final class ServerEndpoint {
        final String host;
        final int port;
        final String name;
        final boolean ready;

        ServerEndpoint(String host, int port, String name, boolean ready) {
            this.host = host;
            this.port = port;
            this.name = name;
            this.ready = ready;
        }

        String displayLabel() {
            if ("127.0.0.1".equals(host)) return "USB 隧道直连";
            return name != null && !name.isEmpty() ? name + " (" + host + ")" : host;
        }
    }

    private static final class Packet {
        final byte[] pcm;
        final long endUs;
        final long sequence;

        Packet(short[] samples, int count, long endNs, long sequence) {
            byte[] bytes = new byte[count * 2];
            for (int i = 0; i < count; i++) {
                bytes[i * 2] = (byte) samples[i];
                bytes[i * 2 + 1] = (byte) (samples[i] >>> 8);
            }
            this.pcm = bytes;
            this.endUs = endNs / 1000L;
            this.sequence = sequence;
        }
    }

    private static final class Packetizer {
        // 50ms packets (4800 shorts = 9600 bytes) for ultra-low latency streaming
        private final short[] block = new short[SAMPLES_PER_SECOND / 20];
        private final LinkedBlockingDeque<Packet> queue;
        private long sequence;
        private int written;

        Packetizer(LinkedBlockingDeque<Packet> queue) {
            this.queue = queue;
        }

        void accept(short[] samples, int count) {
            long endNs = System.nanoTime();
            for (int at = 0; at < count; ) {
                int copy = Math.min(block.length - written, count - at);
                System.arraycopy(samples, at, block, written, copy);
                at += copy;
                written += copy;
                if (written == block.length) {
                    long blockEnd = endNs - (count - at) * 1_000_000_000L / SAMPLES_PER_SECOND;
                    Packet packet = new Packet(block, written, blockEnd, ++sequence);
                    while (!queue.offerLast(packet)) queue.pollFirst();
                    written = 0;
                }
            }
        }
    }

    /** Discover a ViceHUD PC server via LAN UDP broadcast, saved LAN IP, or USB adb-reverse. */
    static ServerEndpoint discover(int timeoutMs, String lastKnownHost) {
        // 1. Try LAN UDP broadcast + unicast to lastKnownHost
        ServerEndpoint lan = discoverUdp(timeoutMs, lastKnownHost);
        if (lan != null) return lan;
        // 2. Fallback: direct fast TCP handshake probe to lastKnownHost (in case router filters UDP broadcast)
        if (lastKnownHost != null && !lastKnownHost.isEmpty() && !"127.0.0.1".equals(lastKnownHost)) {
            if (verifyTcpHandshake(lastKnownHost, DEFAULT_TCP_PORT, 250)) {
                return new ServerEndpoint(lastKnownHost, DEFAULT_TCP_PORT, "局域网 PC", true);
            }
        }
        // 3. Fallback: probe 127.0.0.1:37890 (USB adb reverse) WITH real handshake verification
        // (adb reverse accepts TCP sockets even when the PC server is dead, then sends immediate EOF)
        if (verifyTcpHandshake("127.0.0.1", DEFAULT_TCP_PORT, 180)) {
            return new ServerEndpoint("127.0.0.1", DEFAULT_TCP_PORT, "USB 隧道直连", true);
        }
        return null;
    }

    private static boolean verifyTcpHandshake(String host, int port, int connectTimeoutMs) {
        try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            probe.setSoTimeout(350);
            DataInputStream in = new DataInputStream(probe.getInputStream());
            int len = in.readInt();
            if (len <= 0 || len > 4096) return false;
            byte[] buf = new byte[len];
            in.readFully(buf);
            String banner = new String(buf, StandardCharsets.UTF_8);
            return banner.contains("serverStatus");
        } catch (IOException ignored) {
            return false;
        }
    }

    private static ServerEndpoint discoverUdp(int timeoutMs, String lastKnownHost) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(Math.max(150, timeoutMs));
            sendBroadcast(sock, InetAddress.getByName("255.255.255.255"));
            if (lastKnownHost != null && !lastKnownHost.isEmpty() && !"127.0.0.1".equals(lastKnownHost)) {
                sendBroadcast(sock, InetAddress.getByName(lastKnownHost));
            }
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface iface = ifaces.nextElement();
                    if (!iface.isUp() || iface.isLoopback()) continue;
                    for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                        InetAddress bcast = ia.getBroadcast();
                        if (bcast != null) sendBroadcast(sock, bcast);
                    }
                }
            } catch (Exception ignored) {
            }

            byte[] buf = new byte[1024];
            long deadline = System.currentTimeMillis() + timeoutMs;
            ServerEndpoint fallback = null;
            while (System.currentTimeMillis() < deadline) {
                int remain = (int) Math.max(50, deadline - System.currentTimeMillis());
                sock.setSoTimeout(remain);
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(resp);
                } catch (SocketTimeoutException timeout) {
                    break;
                }
                String text = new String(resp.getData(), resp.getOffset(), resp.getLength(), StandardCharsets.UTF_8);
                try {
                    JSONObject obj = new JSONObject(text);
                    if (!"gamesub-tv-pc".equals(obj.optString("service"))) continue;
                    String ip = resp.getAddress().getHostAddress();
                    int port = obj.optInt("port", DEFAULT_TCP_PORT);
                    String host = obj.optString("host", ip);
                    boolean ready = obj.optBoolean("ready", true);
                    ServerEndpoint ep = new ServerEndpoint(ip, port, host, ready);
                    if (ready) return ep;
                    fallback = ep;
                } catch (Exception ignored) {
                }
            }
            return fallback;
        } catch (Exception e) {
            Log.w(TAG, "udp_discover_failed", e);
            return null;
        } finally {
            if (sock != null) sock.close();
        }
    }

    private static void sendBroadcast(DatagramSocket sock, InetAddress addr) {
        try {
            DatagramPacket pkt = new DatagramPacket(DISCOVER_MAGIC, DISCOVER_MAGIC.length, addr, UDP_DISCOVERY_PORT);
            sock.send(pkt);
        } catch (IOException ignored) {
        }
    }

    /** Connect and run streaming session until interrupted or disconnected. Returns false if initial connect failed. */
    static boolean run(ServerEndpoint server, AudioDeviceInfo input,
            Consumer<JSONObject> snapshot, Consumer<String> status, boolean mediaStereoFilter) {
        Socket socket = new Socket();
        try {
            status.accept("正在连接 PC 算力节点 " + server.displayLabel() + "…");
            socket.connect(new InetSocketAddress(server.host, server.port), 2500);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15_000);
        } catch (IOException e) {
            Log.w(TAG, "pc_connect_failed " + server.host + ":" + server.port, e);
            closeQuietly(socket);
            return false;
        }

        Log.i(TAG, "pc_connected " + server.host + ":" + server.port);
        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicReference<String> ended = new AtomicReference<>();
        Thread capture = null;
        Thread reader = null;
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 32768));
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16384));

            double inputGain = "beekeeper".equals(Build.DEVICE) ? 12.0 : 1.0;
            byte[] cfgBytes = new JSONObject()
                    .put("sampleRate", 48000)
                    .put("channels", 2)
                    .put("inputGain", inputGain)
                    .put("mediaStereoFilter", mediaStereoFilter)
                    .toString().getBytes(StandardCharsets.UTF_8);
            writeFrame(out, MSG_CONFIG, 0, cfgBytes, System.nanoTime() / 1000L);
            out.flush();

            reader = new Thread(() -> {
                try {
                    while (!stopped.get() && !Thread.currentThread().isInterrupted()) {
                        int len;
                        try {
                            len = in.readInt();
                        } catch (SocketTimeoutException timeout) {
                            continue;
                        }
                        if (len <= 0 || len > 1_000_000) break;
                        byte[] data = new byte[len];
                        in.readFully(data);
                        JSONObject msg = new JSONObject(new String(data, StandardCharsets.UTF_8));
                        if (msg.has("serverStatus")) {
                            status.accept(msg.optString("serverStatus"));
                        } else {
                            snapshot.accept(msg);
                        }
                    }
                } catch (EOFException ignored) {
                    ended.compareAndSet(null, "PC 算力连接已断开");
                } catch (Exception e) {
                    if (!stopped.get()) {
                        Log.w(TAG, "pc_reader_failed", e);
                        ended.compareAndSet(null, "PC 算力连接中断");
                    }
                } finally {
                    stopped.set(true);
                }
            }, "GameSub PC Reader");
            reader.start();

            LinkedBlockingDeque<Packet> queue = new LinkedBlockingDeque<>(40);
            capture = new Thread(() -> {
                try {
                    String err = HdmiPcmCheck.capture(input, new Packetizer(queue)::accept);
                    if (err != null) ended.compareAndSet(null, err);
                } catch (RuntimeException failure) {
                    Log.w(TAG, "capture_failed", failure);
                    ended.compareAndSet(null, "HDMI 音频采集失败");
                } finally {
                    stopped.set(true);
                }
            }, "GameSub HDMI PCM");
            capture.setPriority(Thread.NORM_PRIORITY + 1);
            capture.start();

            status.accept("PC 算力协同中 · " + server.displayLabel());
            long previous = 0;
            while (!stopped.get() && !Thread.currentThread().isInterrupted()) {
                Packet pkt = queue.pollFirst(50, TimeUnit.MILLISECONDS);
                if (pkt == null) continue;
                int flags = (previous != 0 && pkt.sequence != previous + 1) ? 1 : 0;
                writeFrame(out, MSG_PCM, flags, pkt.pcm, pkt.endUs);
                out.flush();
                previous = pkt.sequence;
            }
            String reason = ended.get();
            if (reason != null && !Thread.currentThread().isInterrupted()) {
                status.accept(reason);
            }
            return true;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return true;
        } catch (Exception e) {
            Log.w(TAG, "pc_stream_failed", e);
            if (!Thread.currentThread().isInterrupted()) {
                status.accept("PC 算力连接中断");
            }
            return true;
        } finally {
            stopped.set(true);
            if (capture != null) capture.interrupt();
            if (reader != null) reader.interrupt();
            closeQuietly(socket);
            snapshot.accept(null);
        }
    }

    private static void writeFrame(DataOutputStream out, int type, int flags, byte[] payload, long tsUs)
            throws IOException {
        out.write(FRAME_MAGIC);
        out.writeByte(type);
        out.writeByte(flags);
        out.writeShort(0);
        out.writeInt(payload.length);
        out.writeLong(tsUs);
        if (payload.length > 0) {
            out.write(payload);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private PcOffloadSession() {}
}
