package com.limelight.binding.input.capture;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight asynchronous UDP client for the Moonlight Windows 11 Precision Touchpad Bridge
 * (MPTP v1). Never performs network or DNS I/O on the calling (UI/input) thread.
 */
public class TouchpadBridgeClient {
    public static final int DEFAULT_PORT = 47995;

    static final byte PROTOCOL_VERSION = 1;
    static final byte PACKET_PING = 0x01;
    static final byte PACKET_PONG = 0x02;
    static final byte PACKET_FRAME = 0x03;
    static final byte PACKET_RESET = 0x04;
    static final byte PACKET_ACTION = 0x05;

    static final byte PONG_FLAG_API_READY = 0x01;

    public static final byte CONTACT_DOWN = 0x01;
    public static final byte CONTACT_MOVE = 0x02;
    public static final byte CONTACT_UP = 0x03;
    public static final byte CONTACT_CANCEL = 0x04;

    private static final int MAX_QUEUE_SIZE = 64;
    private static final long INITIAL_RETRY_MS = 350L;
    private static final long PING_INTERVAL_DISCONNECTED_MS = 2500L;
    private static final long PING_INTERVAL_CONNECTED_MS = 3500L;
    private static final long PONG_TIMEOUT_MS = 9000L;

    public interface Listener {
        void onBridgeStateChanged(boolean connected);
    }

    public static final class Contact {
        public final int pointerId;
        public final byte state;
        public final int xHimetric;
        public final int yHimetric;

        public Contact(int pointerId, byte state, int xHimetric, int yHimetric) {
            this.pointerId = pointerId;
            this.state = state;
            this.xHimetric = xHimetric;
            this.yHimetric = yHimetric;
        }
    }

    private static final class QueuedPacket {
        final byte[] data;
        final boolean droppable;

        QueuedPacket(byte[] data, boolean droppable) {
            this.data = data;
            this.droppable = droppable;
        }
    }

    private final String host;
    private final int port;
    private final Listener listener;
    private final LinkedBlockingQueue<QueuedPacket> sendQueue = new LinkedBlockingQueue<>(MAX_QUEUE_SIZE);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean bridgeConnected = new AtomicBoolean(false);
    private final AtomicInteger seqCounter = new AtomicInteger((int) (System.nanoTime() & 0x7FFFFFFF));

    private volatile DatagramSocket socket;
    private volatile InetAddress targetAddress;
    private volatile long lastPongTimeMs = 0L;
    private Thread senderThread;
    private Thread receiverThread;

    public TouchpadBridgeClient(String host, int port, Listener listener) {
        this.host = host;
        this.port = port;
        this.listener = listener;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        if (host == null || host.isEmpty()) {
            running.set(false);
            return;
        }

        senderThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runSenderLoop();
            }
        }, "MoonlightPtpSender");
        senderThread.setDaemon(true);
        senderThread.start();
    }

    public boolean isBridgeConnected() {
        return running.get() && bridgeConnected.get();
    }

    public void sendFrame(int deviceWidthMmX10, int deviceHeightMmX10, Contact[] contacts, int count) {
        if (!running.get() || !bridgeConnected.get() || contacts == null || count <= 0) {
            return;
        }
        int clampedCount = Math.min(count, 5);
        boolean hasCriticalTransition = false;
        for (int i = 0; i < clampedCount; i++) {
            byte s = contacts[i].state;
            if (s == CONTACT_DOWN || s == CONTACT_UP || s == CONTACT_CANCEL) {
                hasCriticalTransition = true;
                break;
            }
        }
        byte[] payload = encodeFramePacket(nextSeq(), deviceWidthMmX10, deviceHeightMmX10, contacts, clampedCount);
        enqueue(payload, !hasCriticalTransition);
    }

    public void sendReset() {
        if (!running.get()) {
            return;
        }
        byte[] payload = encodeSimplePacket(PACKET_RESET, (byte) 0, nextSeq());
        enqueue(payload, false);
    }

    public void sendAction(byte actionCode) {
        if (!running.get() || !bridgeConnected.get()) {
            return;
        }
        byte[] payload = encodeSimplePacket(PACKET_ACTION, actionCode, nextSeq());
        enqueue(payload, false);
    }

    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (senderThread != null) {
            senderThread.interrupt();
        }
        if (receiverThread != null) {
            receiverThread.interrupt();
        }
        updateBridgeState(false);
    }

    private void enqueue(byte[] payload, boolean droppable) {
        QueuedPacket pkt = new QueuedPacket(payload, droppable);
        if (sendQueue.offer(pkt)) {
            return;
        }
        if (droppable) {
            // Queue congested: drop this redundant MOVE frame rather than blocking UI thread
            return;
        }
        // Critical packet (DOWN/UP/RESET/PING): evict oldest item to make room
        sendQueue.poll();
        sendQueue.offer(pkt);
    }

    private void runSenderLoop() {
        try {
            InetAddress resolved = InetAddress.getByName(host);
            DatagramSocket sock = new DatagramSocket();
            sock.setSoTimeout(500);
            targetAddress = resolved;
            socket = sock;

            receiverThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runReceiverLoop(sock);
                }
            }, "MoonlightPtpReceiver");
            receiverThread.setDaemon(true);
            receiverThread.start();

            // Send initial PING immediately
            sendPingNow(sock, resolved);
            long startMs = nowMs();
            boolean sentQuickRetry = false;
            long lastPingMs = startMs;

            while (running.get() && !sock.isClosed()) {
                QueuedPacket pkt = sendQueue.poll(200L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (pkt != null) {
                    DatagramPacket dp = new DatagramPacket(pkt.data, pkt.data.length, resolved, port);
                    try {
                        sock.send(dp);
                    } catch (Exception ignored) {
                    }
                }

                long now = nowMs();
                boolean connected = bridgeConnected.get();
                if (connected && (now - lastPongTimeMs) > PONG_TIMEOUT_MS) {
                    updateBridgeState(false);
                    connected = false;
                }

                if (!connected && !sentQuickRetry && (now - startMs) >= INITIAL_RETRY_MS) {
                    sentQuickRetry = true;
                    lastPingMs = now;
                    sendPingNow(sock, resolved);
                } else {
                    long interval = connected ? PING_INTERVAL_CONNECTED_MS : PING_INTERVAL_DISCONNECTED_MS;
                    if ((now - lastPingMs) >= interval) {
                        lastPingMs = now;
                        sendPingNow(sock, resolved);
                    }
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Host unreachable or socket setup error -> remain gracefully disconnected
        } finally {
            DatagramSocket sock = socket;
            InetAddress addr = targetAddress;
            if (sock != null && !sock.isClosed()) {
                if (addr != null) {
                    try {
                        byte[] resetBytes = encodeSimplePacket(PACKET_RESET, (byte) 0, nextSeq());
                        sock.send(new DatagramPacket(resetBytes, resetBytes.length, addr, port));
                    } catch (Exception ignored) {
                    }
                }
                try {
                    sock.close();
                } catch (Exception ignored) {
                }
            }
            updateBridgeState(false);
        }
    }

    private void runReceiverLoop(DatagramSocket sock) {
        byte[] buf = new byte[64];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        while (running.get() && !sock.isClosed()) {
            try {
                sock.receive(dp);
                int len = dp.getLength();
                if (isValidReadyPong(buf, len)) {
                    lastPongTimeMs = nowMs();
                    updateBridgeState(true);
                }
            } catch (SocketTimeoutException ignored) {
                // Normal poll timeout
            } catch (Exception ignored) {
                if (!running.get() || sock.isClosed()) {
                    break;
                }
            }
        }
    }

    private void sendPingNow(DatagramSocket sock, InetAddress addr) {
        byte[] ping = encodeSimplePacket(PACKET_PING, (byte) 0, nextSeq());
        try {
            sock.send(new DatagramPacket(ping, ping.length, addr, port));
        } catch (Exception ignored) {
        }
    }

    private void updateBridgeState(boolean connected) {
        if (bridgeConnected.compareAndSet(!connected, connected)) {
            if (listener != null) {
                listener.onBridgeStateChanged(connected);
            }
        }
    }

    private int nextSeq() {
        return seqCounter.incrementAndGet();
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    static boolean isValidReadyPong(byte[] buf, int len) {
        if (buf == null || len < 12) {
            return false;
        }
        return buf[0] == 0x4D && buf[1] == 0x50 && buf[2] == 0x54 && buf[3] == 0x50 &&
                buf[4] == PROTOCOL_VERSION &&
                buf[5] == PACKET_PONG &&
                (buf[6] & PONG_FLAG_API_READY) != 0;
    }

    static byte[] encodeSimplePacket(byte packetType, byte paramByte, int seq) {
        byte[] out = new byte[12];
        out[0] = 0x4D; // 'M'
        out[1] = 0x50; // 'P'
        out[2] = 0x54; // 'T'
        out[3] = 0x50; // 'P'
        out[4] = PROTOCOL_VERSION;
        out[5] = packetType;
        out[6] = paramByte;
        out[7] = 0;
        writeIntBE(out, 8, seq);
        return out;
    }

    static byte[] encodeFramePacket(int seq, int deviceWidthMmX10, int deviceHeightMmX10,
                                    Contact[] contacts, int count) {
        int n = Math.max(0, Math.min(5, count));
        byte[] out = new byte[16 + n * 8];
        out[0] = 0x4D;
        out[1] = 0x50;
        out[2] = 0x54;
        out[3] = 0x50;
        out[4] = PROTOCOL_VERSION;
        out[5] = PACKET_FRAME;
        out[6] = (byte) n;
        out[7] = 0;
        writeIntBE(out, 8, seq);
        writeShortBE(out, 12, clampUShort(deviceWidthMmX10));
        writeShortBE(out, 14, clampUShort(deviceHeightMmX10));

        int offset = 16;
        for (int i = 0; i < n; i++) {
            Contact c = contacts[i];
            out[offset] = (byte) (c.pointerId & 0xFF);
            out[offset + 1] = c.state;
            writeShortBE(out, offset + 2, clampUShort(c.xHimetric));
            writeShortBE(out, offset + 4, clampUShort(c.yHimetric));
            out[offset + 6] = 0;
            out[offset + 7] = 0;
            offset += 8;
        }
        return out;
    }

    private static int clampUShort(int val) {
        if (val < 0) return 0;
        if (val > 0xFFFF) return 0xFFFF;
        return val;
    }

    private static void writeShortBE(byte[] buf, int offset, int val) {
        buf[offset] = (byte) ((val >> 8) & 0xFF);
        buf[offset + 1] = (byte) (val & 0xFF);
    }

    private static void writeIntBE(byte[] buf, int offset, int val) {
        buf[offset] = (byte) ((val >> 24) & 0xFF);
        buf[offset + 1] = (byte) ((val >> 16) & 0xFF);
        buf[offset + 2] = (byte) ((val >> 8) & 0xFF);
        buf[offset + 3] = (byte) (val & 0xFF);
    }
}
