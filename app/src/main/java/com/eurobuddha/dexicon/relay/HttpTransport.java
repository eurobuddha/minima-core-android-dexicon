package com.eurobuddha.dexicon.relay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** HttpURLConnection transport. Read timeout covers a 25 s long-poll; bodies are capped at 1 MB. */
public final class HttpTransport implements RelayClient.Transport {
    private static final int MAX = 1024 * 1024;
    private final int readTimeoutMs;

    public HttpTransport(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }
    public HttpTransport() { this(40_000); }

    @Override public String get(String url) throws IOException { return req("GET", url, null); }
    /** A POST on a pooled keep-alive socket the server already closed dies before reaching it, and Android never
     *  retries a POST: a cancel could silently miss a relay (26 Oct: 4 of 10 never reached hetzner). So a POST uses a
     *  fresh connection and is retried once; publishing the same envelope twice is harmless (the relay says "stale seq"). */
    @Override public String post(String url, String body) throws IOException {
        try { return req("POST", url, body); }
        catch (IOException first) { return req("POST", url, body); }
    }

    private String req(String method, String url, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(readTimeoutMs);
            c.setUseCaches(false);
            byte[] b = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
            if (b != null) {
                c.setRequestProperty("Connection", "close");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(b.length);
            }
            // Diagnostics (owner incident 1 Dec 2026: three relays "Read timed out" on one phone, nothing in the log): the
            // connection is opened on its own so a failure says WHICH half failed - connect/TLS (DNS, TCP, handshake) or
            // the reply (the server, or the path to it, went quiet after the connection was up). Same timeouts as before.
            try { c.connect(); }
            catch (IOException e) { throw new IOException("connect/TLS: " + e.getMessage(), e); }
            if (b != null) try (OutputStream o = c.getOutputStream()) { o.write(b); }
            int code; InputStream in; String text;
            try {
                code = c.getResponseCode();
                in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                text = in == null ? null : read(in);
            } catch (IOException e) { throw new IOException("reply: " + e.getMessage(), e); }
            if (text == null) throw new IOException("HTTP " + code);
            // The relay answers 4xx/5xx with a JSON {ok:false,error} body; hand it back so the caller can show the reason.
            if (code >= 400 && (text.isEmpty() || !text.trim().startsWith("{"))) throw new IOException("HTTP " + code);
            return text;
        } finally { c.disconnect(); }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream i = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192]; int n, total = 0;
            while ((n = i.read(buf)) != -1) { total += n; if (total > MAX) throw new IOException("relay reply too large"); out.write(buf, 0, n); }
            return out.toString("UTF-8");
        }
    }
}
