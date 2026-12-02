/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A server's TLS identity from PEM files: a certificate chain and an unencrypted private key. */
final class Pem {

    private Pem() {}

    private static final Pattern BLOCK =
            Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    private static final byte[] RSA_ALGORITHM = {
        0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00};
    private static final byte[] EC_PUBLIC_KEY = {
        0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01};

    /** Thrown with the reason a file could not be used. */
    static final class Unusable extends Exception {
        private static final long serialVersionUID = 1L;

        Unusable(String message)
        {
            super(message);
        }
    }

    static SSLContext server(String certificateFile, String keyFile) throws Unusable
    {
        final Certificate[] chain;
        try {
            chain = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(Files.readAllBytes(Path.of(certificateFile))))
                    .toArray(new Certificate[0]);
            if (chain.length == 0) {
                throw new Unusable("no certificate in the file");
            }
        } catch (IOException | GeneralSecurityException | RuntimeException | Unusable e) {
            throw new Unusable("failed to load TLS cert file '" + certificateFile + "': " + reason(e));
        }
        final PrivateKey key;
        try {
            key = privateKey(new String(Files.readAllBytes(Path.of(keyFile)), StandardCharsets.ISO_8859_1));
        } catch (IOException | GeneralSecurityException | RuntimeException | Unusable e) {
            throw new Unusable("failed to load TLS key file '" + keyFile + "': " + reason(e));
        }
        try {
            matches(key, chain[0]);
            final KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            final char[] password = new char[0];
            store.setKeyEntry("server", key, password, chain);
            final KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, password);
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return context;
        } catch (IOException | GeneralSecurityException | RuntimeException | Unusable e) {
            throw new Unusable("TLS certificate and private key do not match: " + reason(e));
        }
    }

    private static String reason(Exception e)
    {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static void matches(PrivateKey key, Certificate certificate) throws GeneralSecurityException, Unusable
    {
        final String algorithm;
        switch (key.getAlgorithm()) {
            case "RSA":
                algorithm = "SHA256withRSA";
                break;
            case "EC":
                algorithm = "SHA256withECDSA";
                break;
            case "DSA":
                algorithm = "SHA256withDSA";
                break;
            case "RSASSA-PSS":
                return;   // the handshake itself checks this pair
            default:
                algorithm = key.getAlgorithm();
        }
        final byte[] probe = "key check".getBytes(StandardCharsets.US_ASCII);
        final Signature sign = Signature.getInstance(algorithm);
        sign.initSign(key);
        sign.update(probe);
        final byte[] signature = sign.sign();
        final Signature verify = Signature.getInstance(algorithm);
        verify.initVerify(certificate.getPublicKey());
        verify.update(probe);
        if (!verify.verify(signature)) {
            throw new Unusable("key values mismatch");
        }
    }

    private static PrivateKey privateKey(String text) throws GeneralSecurityException, Unusable
    {
        final Matcher m = BLOCK.matcher(text);
        while (m.find()) {
            final String kind = m.group(1);
            if (!kind.endsWith("PRIVATE KEY")) {
                continue;
            }
            if (m.group(2).contains("ENCRYPTED") || kind.startsWith("ENCRYPTED")) {
                throw new Unusable("the key is encrypted; an unencrypted key is needed");
            }
            final byte[] der = Base64.getMimeDecoder().decode(m.group(2).trim());
            final byte[] pkcs8;
            if (kind.equals("RSA PRIVATE KEY")) {
                pkcs8 = wrap(RSA_ALGORITHM, der);
            } else if (kind.equals("EC PRIVATE KEY")) {
                pkcs8 = wrap(sequence(concat(EC_PUBLIC_KEY, curveOf(der))), der);
            } else if (kind.equals("PRIVATE KEY")) {
                pkcs8 = der;
            } else {
                throw new Unusable("unsupported key type " + kind);
            }
            GeneralSecurityException last = null;
            for (String algorithm : new String[] {"RSA", "EC", "EdDSA", "RSASSA-PSS", "DSA"}) {
                try {
                    return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
                } catch (GeneralSecurityException e) {
                    last = e;
                }
            }
            throw last;
        }
        throw new Unusable("no private key in the file");
    }

    // -- just enough DER to put the older key forms into PKCS#8 --------------

    private static byte[] concat(byte[]... parts)
    {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }

    private static byte[] element(int tag, byte[] content)
    {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(tag);
        final int n = content.length;
        if (n < 128) {
            out.write(n);
        } else {
            final int bytes = n < 0x100 ? 1 : n < 0x10000 ? 2 : 3;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) {
                out.write(n >>> (8 * i));
            }
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] sequence(byte[] content)
    {
        return element(0x30, content);
    }

    private static byte[] wrap(byte[] algorithm, byte[] key)
    {
        return sequence(concat(new byte[] {0x02, 0x01, 0x00}, algorithm, element(0x04, key)));
    }

    /* The curve an EC key names, in its optional [0] field. */
    private static byte[] curveOf(byte[] der) throws Unusable
    {
        int[] outer = read(der, 0);
        int at = outer[1];
        while (at < outer[2]) {
            final int[] e = read(der, at);
            if (e[0] == 0xa0) {
                return java.util.Arrays.copyOfRange(der, e[1], e[2]);
            }
            at = e[2];
        }
        throw new Unusable("the EC key does not name its curve");
    }

    private static int[] read(byte[] der, int at) throws Unusable
    {
        if (at + 2 > der.length) {
            throw new Unusable("the key is truncated");
        }
        final int tag = der[at] & 0xff;
        int length = der[at + 1] & 0xff;
        int start = at + 2;
        if (length >= 128) {
            final int bytes = length & 0x7f;
            if (bytes > 3 || start + bytes > der.length) {
                throw new Unusable("the key is malformed");
            }
            length = 0;
            for (int i = 0; i < bytes; i++) {
                length = (length << 8) | (der[start++] & 0xff);
            }
        }
        if (start + length > der.length) {
            throw new Unusable("the key is truncated");
        }
        return new int[] {tag, start, start + length};
    }
}
