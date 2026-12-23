package com.topstep.trading.orderflow;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A loopback WebSocket server the test scripts by hand, down to single frames. */
final class FakeHub implements AutoCloseable {
    static final String RS = "\u001e";
    private final ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
    private final BlockingQueue<Connection> accepted = new LinkedBlockingQueue<>();
    volatile String refuseWith;   // e.g. "429 Too Many Requests"

    FakeHub() throws IOException {
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    Connection c = new Connection(server.accept());
                    if (c.open(refuseWith)) c.readLoop();
                    accepted.add(c);
                }
            } catch (Exception e) {
                // closed
            }
        }, "fake-hub");
        t.setDaemon(true);
        t.start();
    }

    String url() { return "http://127.0.0.1:" + server.getLocalPort() + "/hubs/market"; }

    Connection next() throws InterruptedException {
        Connection c = accepted.poll(10, TimeUnit.SECONDS);
        if (c == null) throw new AssertionError("no connection");
        return c;
    }

    boolean quietFor(long millis) throws InterruptedException { return accepted.poll(millis, TimeUnit.MILLISECONDS) == null; }

    @Override
    public void close() throws IOException { server.close(); }

    static final class Connection {
        private final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        String requestLine;

        Connection(Socket s) throws IOException {
            socket = s;
            in = new DataInputStream(s.getInputStream());
            out = s.getOutputStream();
        }

        boolean open(String refuseWith) throws Exception {
            requestLine = line();
            String key = null;
            for (String l; !(l = line()).isEmpty(); ) {
                if (l.toLowerCase().startsWith("sec-websocket-key:")) key = l.substring(18).trim();
            }
            if (refuseWith != null) {
                out.write(("HTTP/1.1 " + refuseWith + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes());
                socket.close();
                return false;
            }
            byte[] sha = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes());
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                    + Base64.getEncoder().encodeToString(sha) + "\r\n\r\n").getBytes());
            return true;
        }

        private String line() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (int c; (c = in.read()) != '\n'; ) {
                if (c < 0) throw new IOException("eof");
                if (c != '\r') b.write(c);
            }
            return b.toString(StandardCharsets.US_ASCII);
        }

        void readLoop() {
            Thread t = new Thread(() -> {
                try {
                    while (true) {
                        int op = in.readUnsignedByte() & 0x0f;
                        int len = in.readUnsignedByte() & 0x7f;
                        if (len == 126) len = in.readUnsignedShort();
                        byte[] mask = in.readNBytes(4);
                        byte[] data = in.readNBytes(len);
                        for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
                        if (op != 1) continue;
                        for (String r : new String(data, StandardCharsets.UTF_8).split(RS)) received.add(r);
                    }
                } catch (IOException e) {
                    received.add("<closed>");
                }
            }, "fake-hub-read");
            t.setDaemon(true);
            t.start();
        }

        String take() throws InterruptedException {
            String s = received.poll(10, TimeUnit.SECONDS);
            if (s == null) throw new AssertionError("client sent nothing");
            return s;
        }

        /** Handshake and confirm {@code n} subscriptions; returns the subscribe messages. */
        String[] accept(int n) throws Exception {
            if (!take().equals("{\"protocol\":\"json\",\"version\":1}")) throw new AssertionError("handshake");
            send("{}" + RS);
            String[] subs = new String[n];
            for (int i = 0; i < n; i++) subs[i] = take();
            for (int i = 0; i < n; i++) send("{\"type\":3,\"invocationId\":\"" + i + "\",\"result\":{\"success\":true,\"errorCode\":0}}" + RS);
            return subs;
        }

        void send(String text) throws IOException { frame(true, 1, text); }

        synchronized void frame(boolean fin, int opcode, String text) throws IOException {
            byte[] d = text.getBytes(StandardCharsets.UTF_8);
            out.write((fin ? 0x80 : 0) | opcode);
            if (d.length < 126) {
                out.write(d.length);
            } else {
                out.write(126);
                out.write(d.length >> 8);
                out.write(d.length);
            }
            out.write(d);
            out.flush();
        }

        void drop() throws IOException { socket.close(); }
    }
}
