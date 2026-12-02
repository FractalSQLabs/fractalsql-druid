/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Locale;

/**
 * One HTTP/1.1 request to Druid over its own connection. A broker may end a chunked answer with a trailer that stricter
 * clients reject, so the exchange is done here.
 */
final class Http1 {

    private Http1() {}

    private static final long MAX_RESPONSE = 256L << 20;
    private static final int CONNECT_MS = 10_000;

    static final class Url {
        boolean tls;
        String host;
        String port;
        String prefix;
    }

    static final class Response {
        final int status;
        final byte[] body;

        Response(int status, byte[] body)
        {
            this.status = status;
            this.body = body;
        }

        String text()
        {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    static Url parse(String u)
    {
        final Url out = new Url();
        final String rest;
        if (u.startsWith("https://")) {
            out.tls = true;
            rest = u.substring(8);
        } else if (u.startsWith("http://")) {
            rest = u.substring(7);
        } else {
            throw Support.connectivity("the Druid URL must start with http:// or https://");
        }
        final int slash = rest.indexOf('/');
        final String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        out.prefix = slash < 0 ? "" : rest.substring(slash).replaceAll("/+$", "");
        final int colon = hostPort.lastIndexOf(':');
        if (colon >= 0 && hostPort.indexOf(']') < 0) {
            out.port = hostPort.substring(colon + 1);
            out.host = hostPort.substring(0, colon);
        } else {
            out.host = hostPort;
            out.port = out.tls ? "443" : "80";
        }
        if (out.host.isEmpty()) {
            throw Support.connectivity("the Druid URL has no host");
        }
        return out;
    }

    private static Socket connect(Url u, int timeoutMs)
    {
        final InetAddress[] addresses;
        final int port;
        try {
            port = Integer.parseInt(u.port);
            if (port < 0 || port > 65535) {
                throw new NumberFormatException();
            }
            addresses = InetAddress.getAllByName(u.host);
        } catch (UnknownHostException | NumberFormatException e) {
            throw Support.connectivity("cannot resolve the Druid host " + u.host);
        }
        String reason = "connect failed";
        for (InetAddress address : addresses) {
            final Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(address, port), CONNECT_MS);
                s.setSoTimeout(Math.max(0, timeoutMs));
                return s;
            } catch (IOException e) {
                reason = String.valueOf(e.getMessage());
                close(s);
            }
        }
        throw Support.connectivity("cannot connect to Druid at " + u.host + ":" + u.port + ": " + reason);
    }

    private static void close(Socket s)
    {
        try {
            s.close();
        } catch (IOException e) {
            // already unusable
        }
    }

    /* The certificates trusted: those of SSL_CERT_FILE when it is set, otherwise the Java runtime's. */
    private static TrustManager[] trusted() throws GeneralSecurityException, IOException
    {
        final String file = Support.env("SSL_CERT_FILE", "");
        if (file.isEmpty()) {
            return null;
        }
        final KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (InputStream in = Files.newInputStream(Path.of(file))) {
            int i = 0;
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("ca" + i++, c);
            }
        }
        final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory.getTrustManagers();
    }

    /* Used only when the operator sets DRUID_TLS_INSECURE: the connection is encrypted and the peer is not checked. */
    private static final class Unchecked extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) {}

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket) {}

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, javax.net.ssl.SSLEngine engine) {}

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, javax.net.ssl.SSLEngine engine) {}

        @Override
        public X509Certificate[] getAcceptedIssuers()
        {
            return new X509Certificate[0];
        }
    }

    private static Socket secure(Socket plain, Url u, boolean insecure)
    {
        try {
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, insecure ? new TrustManager[] {new Unchecked()} : trusted(), null);
            final SSLSocket s = (SSLSocket) context.getSocketFactory()
                    .createSocket(plain, u.host, plain.getPort(), true);
            final SSLParameters p = s.getSSLParameters();
            p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            if (!insecure) {
                p.setEndpointIdentificationAlgorithm("HTTPS");
            }
            s.setSSLParameters(p);
            s.startHandshake();
            return s;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            close(plain);
            throw Support.connectivity("TLS handshake with Druid failed");
        }
    }

    private static byte[] readAll(Socket s, boolean tls)
    {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buffer = new byte[65536];
        try {
            final InputStream in = s.getInputStream();
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                if (out.size() + (long) n > MAX_RESPONSE) {
                    throw Support.connectivity("the Druid response was larger than the " + (MAX_RESPONSE >> 20)
                            + " MiB limit");
                }
                out.write(buffer, 0, n);
            }
        } catch (SocketTimeoutException e) {
            throw Support.connectivity(tls ? "the Druid call failed or timed out" : "the Druid call timed out");
        } catch (IOException e) {
            // A reset after data has arrived ends the answer; its framing is checked below.
            if (tls && out.size() == 0) {
                throw Support.connectivity("the Druid call failed or timed out");
            }
        }
        return out.toByteArray();
    }

    private static int find(byte[] data, int from, String what)
    {
        outer:
        for (int i = from; i + what.length() <= data.length; i++) {
            for (int j = 0; j < what.length(); j++) {
                if (data[i + j] != what.charAt(j)) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static byte[] dechunk(byte[] data, int from)
    {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        int p = from;
        while (p < data.length) {
            final int eol = find(data, p, "\r\n");
            if (eol < 0) {
                break;
            }
            final String line = new String(data, p, eol - p, StandardCharsets.ISO_8859_1).stripLeading();
            int digits = 0;
            long length = 0;
            while (digits < line.length() && Character.digit(line.charAt(digits), 16) >= 0 && length <= MAX_RESPONSE) {
                length = length * 16 + Character.digit(line.charAt(digits++), 16);
            }
            if (digits == 0) {
                throw Support.connectivity("Druid sent a malformed chunked response");
            }
            p = eol + 2;
            if (length == 0 || p + length > data.length) {
                break;
            }
            out.write(data, p, (int) length);
            p += (int) length + 2;
        }
        return out.toByteArray();
    }

    static Response request(Url u, String method, String path, byte[] body, String authorization, int timeoutMs,
            boolean insecure)
    {
        Socket s = connect(u, timeoutMs);
        if (u.tls) {
            s = secure(s, u, insecure);
        }
        try (Socket open = s) {
            final StringBuilder head = new StringBuilder(method).append(' ').append(u.prefix).append(path)
                    .append(" HTTP/1.1\r\nHost: ").append(u.host).append(':').append(u.port)
                    .append("\r\nConnection: close\r\nAccept: application/json\r\n");
            if (!authorization.isEmpty()) {
                head.append("Authorization: ").append(authorization).append("\r\n");
            }
            final boolean post = method.equals("POST");
            if (post) {
                head.append("Content-Type: application/json\r\nContent-Length: ").append(body.length).append("\r\n");
            }
            head.append("\r\n");
            try {
                open.getOutputStream().write(head.toString().getBytes(StandardCharsets.UTF_8));
                if (post) {
                    open.getOutputStream().write(body);
                }
                open.getOutputStream().flush();
            } catch (IOException e) {
                throw Support.connectivity("the Druid connection dropped while sending");
            }
            final byte[] raw = readAll(open, u.tls);
            final int end = find(raw, 0, "\r\n\r\n");
            if (end < 0 || find(raw, 0, "HTTP/") != 0) {
                throw Support.connectivity("Druid sent a malformed HTTP response");
            }
            final String headers = new String(raw, 0, end, StandardCharsets.ISO_8859_1);
            final String[] status = headers.split("\\s+", 3);
            int code = 0;
            if (status.length > 1) {
                final String digits = status[1].replaceAll("[^0-9].*$", "");
                code = digits.isEmpty() || digits.length() > 9 ? 0 : Integer.parseInt(digits);
            }
            final boolean chunked = headers.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked");
            final byte[] content = chunked ? dechunk(raw, end + 4)
                    : java.util.Arrays.copyOfRange(raw, end + 4, raw.length);
            return new Response(code, content);
        } catch (IOException e) {
            throw Support.connectivity("the Druid call failed or timed out");
        }
    }
}
