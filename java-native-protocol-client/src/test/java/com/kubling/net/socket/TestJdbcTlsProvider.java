/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kubling.net.socket;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Provider;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

public class TestJdbcTlsProvider {

    private static final String SERVER_ALIAS = "kubling_server";
    private static final String CLIENT_ALIAS = "kubling_client";

    @TempDir
    Path temporary;

    static Properties properties(String provider) {
        Properties props = new Properties();
        props.setProperty(SocketUtil.PROVIDER, provider);
        props.setProperty(SocketUtil.ALLOW_ANON, "false");
        props.setProperty(SocketUtil.KEYSTORE_TYPE, "PKCS12");
        props.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "tls/truststore.p12");
        props.setProperty(SocketUtil.TRUSTSTORE_PASSWORD, "changeit");
        return props;
    }

    @Test
    public void testExplicitProviderWithoutGlobalRegistration() throws Exception {
        Provider[] before = Security.getProviders();
        assertNull(JdbcTlsProvider.select(null));
        assertNull(JdbcTlsProvider.select("default"));
        Provider bcjsse = JdbcTlsProvider.select(" BCJSSE ");
        assertEquals("BCJSSE", bcjsse.getName());
        assertNotSame(bcjsse, Security.getProvider("BCJSSE"));
        assertSame(bcjsse, SSLContext.getInstance("TLSv1.3", bcjsse).getProvider());
        assertArrayEquals(before, Security.getProviders());
        GeneralSecurityException invalid = assertThrows(GeneralSecurityException.class,
                () -> JdbcTlsProvider.select("unknown"));
        assertTrue(invalid.getMessage().contains("default or bcjsse"));
        assertThrows(GeneralSecurityException.class, () -> JdbcTlsProvider.select(""));
    }

    @Test
    public void testBcjsseToJdkHandshakeAndExactEcho() throws Exception {
        Provider[] before = Security.getProviders();
        try (TlsServer server = new TlsServer("server.p12", false, "TLSv1.3")) {
            try (SSLSocket socket = connect(properties("bcjsse"), server)) {
                assertTrue(socket.getClass().getName().startsWith("org.bouncycastle.jsse."));
                assertEquals("TLSv1.3", socket.getSession().getProtocol());
                echo(socket);
            }
            assertEquals("none", server.completion.get(10, TimeUnit.SECONDS));
        }
        assertArrayEquals(before, Security.getProviders());
    }

    @Test
    public void testJdkDefaultAndConfiguredTls12() throws Exception {
        for (String provider : List.of("default", "bcjsse")) {
            Properties props = properties(provider);
            props.setProperty(SocketUtil.PROTOCOL, "TLSv1.2");
            try (TlsServer server = new TlsServer("server.p12", false, "TLSv1.2")) {
                try (SSLSocket socket = connect(props, server)) {
                    assertEquals("TLSv1.2", socket.getSession().getProtocol());
                    echo(socket);
                }
                server.completion.get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    public void testMutualAuthenticationAndAlias() throws Exception {
        Properties props = properties("bcjsse");
        props.setProperty(SocketUtil.KEYSTORE_FILENAME, "tls/client.p12");
        props.setProperty(SocketUtil.KEYSTORE_PASSWORD, "changeit");
        props.setProperty(SocketUtil.KEY_PASSWORD, "changeit");
        props.setProperty(SocketUtil.KEYSTORE_ALIAS, CLIENT_ALIAS);
        try (TlsServer server = new TlsServer("server.p12", true, "TLSv1.3")) {
            try (SSLSocket socket = connect(props, server)) {
                echo(socket);
            }
            assertEquals("CN=Kubling Client", server.completion.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testMutualAuthenticationWithJksAndSeparateKeyPassword() throws Exception {
        KeyStore source = SocketUtil.loadKeyStore("tls/client.p12", "changeit", "PKCS12");
        KeyStore keys = KeyStore.getInstance("JKS");
        keys.load(null, null);
        keys.setKeyEntry(CLIENT_ALIAS, source.getKey(CLIENT_ALIAS, "changeit".toCharArray()),
                "private-key-password".toCharArray(), source.getCertificateChain(CLIENT_ALIAS));
        Path keystore = temporary.resolve("client.jks");
        try (var out = Files.newOutputStream(keystore)) {
            keys.store(out, "store-password".toCharArray());
        }
        KeyStore trusted = SocketUtil.loadKeyStore("tls/truststore.p12", "changeit", "PKCS12");
        KeyStore trust = KeyStore.getInstance("JKS");
        trust.load(null, null);
        trust.setCertificateEntry("server-ca", trusted.getCertificate("server-ca"));
        Path truststore = temporary.resolve("trust.jks");
        try (var out = Files.newOutputStream(truststore)) {
            trust.store(out, "trust-password".toCharArray());
        }
        Properties props = properties("bcjsse");
        props.setProperty(SocketUtil.KEYSTORE_TYPE, "JKS");
        props.setProperty(SocketUtil.KEYSTORE_FILENAME, keystore.toString());
        props.setProperty(SocketUtil.KEYSTORE_PASSWORD, "store-password");
        props.setProperty(SocketUtil.KEY_PASSWORD, "private-key-password");
        props.setProperty(SocketUtil.KEYSTORE_ALIAS, CLIENT_ALIAS);
        props.setProperty(SocketUtil.TRUSTSTORE_FILENAME, truststore.toString());
        props.setProperty(SocketUtil.TRUSTSTORE_PASSWORD, "trust-password");
        try (TlsServer server = new TlsServer("server.p12", true, "TLSv1.3")) {
            try (SSLSocket socket = connect(props, server)) {
                echo(socket);
            }
            assertEquals("CN=Kubling Client", server.completion.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testInvalidTrustAndExpiredCertificateAreRejected() throws Exception {
        for (String provider : List.of("default", "bcjsse")) {
            Properties unrelated = properties(provider);
            unrelated.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "tls/unrelated-truststore.p12");
            assertCertificateRejected(unrelated, "server.p12", CertificateException.class);
            Properties expired = properties(provider);
            expired.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "tls/expired-truststore.p12");
            assertCertificateRejected(expired, "expired-server.p12", CertificateExpiredException.class);
        }
    }

    @Test
    public void testExpiredFixtureUsesItsOwnTrustedCliHierarchy() throws Exception {
        KeyStore keys = SocketUtil.loadKeyStore("tls/expired-server.p12", "changeit", "PKCS12");
        var chain = keys.getCertificateChain(SERVER_ALIAS);
        assertEquals(3, chain.length);
        KeyStore trust = SocketUtil.loadKeyStore("tls/expired-truststore.p12", "changeit", "PKCS12");
        assertEquals(trust.getCertificate("server-ca"), chain[2]);
        assertNotEquals(SocketUtil.loadKeyStore("tls/truststore.p12", "changeit", "PKCS12")
                .getCertificate("server-ca"), chain[2]);
        for (int i = 0; i < chain.length; i++) {
            X509Certificate certificate = (X509Certificate) chain[i];
            assertThrows(CertificateExpiredException.class, certificate::checkValidity);
            certificate.verify(chain[Math.min(i + 1, chain.length - 1)].getPublicKey());
        }
    }

    private void assertCertificateRejected(Properties props, String store,
            Class<? extends CertificateException> reason) throws Exception {
        try (TlsServer server = new TlsServer(store, false, "TLSv1.3")) {
            IOException rejected = assertThrows(IOException.class, () -> {
                try (SSLSocket ignored = connect(props, server)) {
                    fail("Certificate was accepted");
                }
            });
            assertTrue(hasCause(rejected, reason), rejected.toString());
            assertThrows(ExecutionException.class, () -> server.completion.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testMissingClientCertificateIsRejected() throws Exception {
        try (TlsServer server = new TlsServer("server.p12", true, "TLSv1.3")) {
            assertThrows(IOException.class, () -> {
                try (SSLSocket socket = connect(properties("bcjsse"), server)) {
                    echo(socket);
                }
            });
            assertThrows(ExecutionException.class, () -> server.completion.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testInvalidStorePasswordAndKeyAliasFail() {
        Properties props = properties("bcjsse");
        props.setProperty(SocketUtil.TRUSTSTORE_PASSWORD, "wrong-password");
        assertThrows(IOException.class, () -> SocketUtil.getClientSSLSocketFactory(props));
        props.setProperty(SocketUtil.TRUSTSTORE_PASSWORD, "changeit");
        props.setProperty(SocketUtil.KEYSTORE_FILENAME, "tls/client.p12");
        props.setProperty(SocketUtil.KEYSTORE_PASSWORD, "changeit");
        props.setProperty(SocketUtil.KEYSTORE_ALIAS, "missing-alias");
        assertThrows(GeneralSecurityException.class, () -> SocketUtil.getClientSSLSocketFactory(props));
        props.setProperty(SocketUtil.KEYSTORE_ALIAS, CLIENT_ALIAS);
        props.setProperty(SocketUtil.KEY_PASSWORD, "wrong-key-password");
        assertThrows(GeneralSecurityException.class, () -> SocketUtil.getClientSSLSocketFactory(props));
    }

    @Test
    public void testSeparateFactoriesKeepProviderAndTrustSettings() throws Exception {
        Properties first = properties("bcjsse");
        Properties second = properties("default");
        second.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "tls/unrelated-truststore.p12");
        SocketUtil.SSLSocketFactory bc = SocketUtil.getClientSSLSocketFactory(first);
        SocketUtil.SSLSocketFactory jdk = SocketUtil.getClientSSLSocketFactory(second);
        try (TlsServer server = new TlsServer("server.p12", false, "TLSv1.3")) {
            try (SSLSocket socket = (SSLSocket) bc.getSocket("localhost", server.port())) {
                socket.setSoTimeout(5000);
                socket.startHandshake();
                echo(socket);
            }
            server.completion.get(10, TimeUnit.SECONDS);
        }
        try (TlsServer server = new TlsServer("server.p12", false, "TLSv1.3")) {
            assertThrows(IOException.class, () -> {
                try (SSLSocket socket = (SSLSocket) jdk.getSocket("localhost", server.port())) {
                    socket.setSoTimeout(5000);
                    socket.startHandshake();
                }
            });
            assertThrows(ExecutionException.class, () -> server.completion.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testDefaultWithoutBcJarsAndExplicitProviderMissing() throws Exception {
        runChild("default", "none", false);
        runChild("bcjsse", "none", false);
        runChild("bcjsse", "bcprov", false);
    }

    @Test
    public void testSystemTruststoreWithSelectedBcProvider() throws Exception {
        runChild("bcjsse", "all", true);
    }

    private void runChild(String provider, String bcClasspath, boolean systemTruststore) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String filtered = String.join(File.pathSeparator,
                Arrays.stream(classpath.split(Pattern.quote(File.pathSeparator)))
                        .filter(entry -> {
                            String name = new File(entry).getName();
                            return "all".equals(bcClasspath)
                                    || ("bcprov".equals(bcClasspath)
                                        ? !name.startsWith("bcprov-jdk18on")
                                        : !name.matches("bc(tls|prov|util)-jdk18on-.*\\.jar"));
                        })
                        .toList());
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        if (systemTruststore) {
            command.add("-Djavax.net.ssl.trustStore=" + Path.of(getClass().getResource("/tls/truststore.p12").toURI()));
            command.add("-Djavax.net.ssl.trustStorePassword=changeit");
            command.add("-Djavax.net.ssl.trustStoreType=PKCS12");
        }
        command.addAll(List.of("-cp", filtered, IsolatedClient.class.getName(), provider,
                Boolean.toString(!"all".equals(bcClasspath) && "bcjsse".equals(provider)),
                Boolean.toString(systemTruststore)));
        Path log = temporary.resolve(provider + "-" + bcClasspath + ".log");
        Process child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(25, TimeUnit.SECONDS), "TLS child did not finish");
            assertEquals(0, child.exitValue(), Files.readString(log));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    public static final class IsolatedClient {
        public static void main(String[] args) throws Exception {
            Properties props = properties(args[0]);
            Provider[] before = Security.getProviders();
            if (Boolean.parseBoolean(args[1])) {
                GeneralSecurityException missing = assertThrows(GeneralSecurityException.class,
                        () -> SocketUtil.getClientSSLSocketFactory(props));
                assertTrue(missing.getMessage().contains("Unable to initialize BCJSSE"));
            } else {
                if (Boolean.parseBoolean(args[2])) {
                    props.remove(SocketUtil.TRUSTSTORE_FILENAME);
                    props.remove(SocketUtil.TRUSTSTORE_PASSWORD);
                }
                try (TlsServer server = new TlsServer("server.p12", false, "TLSv1.3")) {
                    try (SSLSocket socket = connect(props, server)) {
                        echo(socket);
                    }
                    server.completion.get(10, TimeUnit.SECONDS);
                }
            }
            // Legacy shared APIs must not select BCJSSE, even if the property is present.
            props.setProperty(SocketUtil.PROVIDER, "bcjsse");
            SocketUtil.getSSLSocketFactory(props);
            assertArrayEquals(before, Security.getProviders());
        }
    }

    private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static SSLSocket connect(Properties props, TlsServer server) throws Exception {
        SSLSocket socket = (SSLSocket) SocketUtil.getClientSSLSocketFactory(props).getSocket("localhost", server.port());
        try {
            socket.setSoTimeout(5000);
            socket.startHandshake();
            return socket;
        } catch (Exception e) {
            socket.close();
            throw e;
        }
    }

    private static void echo(SSLSocket socket) throws IOException {
        byte[] expected = new byte[1024];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) i;
        }
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(expected.length);
        out.write(expected);
        out.flush();
        assertArrayEquals(expected, new DataInputStream(socket.getInputStream()).readNBytes(expected.length));
    }

    private static final class TlsServer implements AutoCloseable {
        private final SSLServerSocket listener;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Future<String> completion;

        private TlsServer(String store, boolean clientAuth, String protocol) throws Exception {
            SSLContext context = SocketUtil.getSSLContext("tls/" + store, "changeit", "tls/server-truststore.p12",
                    "changeit", null, "PKCS12", protocol, SERVER_ALIAS, "changeit", false, false);
            listener = (SSLServerSocket) context.getServerSocketFactory()
                    .createServerSocket(0, 1, InetAddress.getLoopbackAddress());
            listener.setSoTimeout(5000);
            listener.setNeedClientAuth(clientAuth);
            completion = executor.submit(() -> {
                try (SSLSocket socket = (SSLSocket) listener.accept()) {
                    socket.setSoTimeout(5000);
                    socket.startHandshake();
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    int count = in.readInt();
                    assertEquals(1024, count);
                    byte[] bytes = in.readNBytes(count);
                    assertEquals(count, bytes.length);
                    socket.getOutputStream().write(bytes);
                    socket.getOutputStream().flush();
                    try {
                        return socket.getSession().getPeerPrincipal().getName();
                    } catch (SSLPeerUnverifiedException e) {
                        return "none";
                    }
                }
            });
        }

        private int port() {
            return listener.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            listener.close();
            completion.cancel(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
