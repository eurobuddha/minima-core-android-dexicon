package com.eurobuddha.dexicon.relay;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/** 0.3.82 diagnostics (owner incident 1 Dec 2026): a failed relay request says which half failed — "connect/TLS: …"
 *  (nothing answered the connection) or "reply: …" (connected, then the reply never came) — and a working request is
 *  unchanged, a POST body included. Real sockets on 127.0.0.1; no Android. */
public class HttpTransportTest {

    @Test public void aRefusedConnectionIsNamedConnectTls() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = s.getLocalPort(); }   // closed: refused
        try { new HttpTransport(2_000).get("http://127.0.0.1:" + port + "/dex/book"); fail("must fail"); }
        catch (IOException e) { assertTrue(e.getMessage(), e.getMessage().startsWith("connect/TLS: ")); assertNotNull(e.getCause()); }
    }

    @Test public void aSilentServerIsNamedReplyAndKeepsTheReadTimeout() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread th = new Thread(() -> { try (Socket c = s.accept()) { Thread.sleep(3_000); } catch (Exception ignored) {} });
            th.setDaemon(true); th.start();
            long t0 = System.currentTimeMillis();
            try { new HttpTransport(300).get("http://127.0.0.1:" + s.getLocalPort() + "/dex/book"); fail("must time out"); }
            catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith("reply: "));
                assertTrue("the read timeout is the cause", e.getCause() instanceof SocketTimeoutException);
            }
            assertTrue("the 300 ms read timeout still applies", System.currentTimeMillis() - t0 < 2_500);
        }
    }

    @Test public void aWorkingPostIsUnchanged() throws Exception {
        AtomicReference<String> got = new AtomicReference<>();
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread th = new Thread(() -> serveOnce(s, got, "{\"ok\":true}"));
            th.setDaemon(true); th.start();
            String reply = new HttpTransport(5_000).post("http://127.0.0.1:" + s.getLocalPort() + "/dex/publish", "{\"t\":\"order\"}");
            th.join(5_000);
            assertEquals("{\"ok\":true}", reply);
            assertEquals("{\"t\":\"order\"}", got.get());
        }
    }

    /** One HTTP/1.1 exchange: read the request (headers + Content-Length body), answer 200 with {@code reply}. */
    private static void serveOnce(ServerSocket s, AtomicReference<String> body, String reply) {
        try (Socket c = s.accept()) {
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            int len = 0; String line;
            while ((line = in.readLine()) != null && !line.isEmpty())
                if (line.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(line.substring(15).trim());
            char[] b = new char[len]; int n = 0;
            while (n < len) { int r = in.read(b, n, len - n); if (r < 0) break; n += r; }
            body.set(new String(b, 0, n));
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            OutputStream o = c.getOutputStream();
            o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + out.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            o.write(out); o.flush();
        } catch (IOException ignored) {}
    }
}
