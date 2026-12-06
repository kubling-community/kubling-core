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

import com.kubling.client.TransactionCapabilities;
import com.kubling.client.security.ILogon;
import com.kubling.client.security.InvalidSessionException;
import com.kubling.client.security.LogonException;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.util.ResultsReceiver;
import com.kubling.core.crypto.NullCryptor;
import com.kubling.jdbc.KublingSQLException;
import com.kubling.net.CommunicationException;
import com.kubling.net.ConnectionException;
import com.kubling.net.KublingURL;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class TestTransactionNegotiation {

    @Test
    public void testLegacyServerReceivesOnlyAClientOffer() throws Exception {
        try (Peer peer = new Peer(result(null, 1))) {
            Properties credentials = new Properties();
            credentials.setProperty(KublingURL.CONNECTION.USER_NAME, "client-user");
            credentials.setProperty(TransactionCapabilities.CLIENT_VERSION, "999");
            for (String key : List.of(TransactionCapabilities.VERSION, TransactionCapabilities.SUPPORTED,
                    TransactionCapabilities.ISOLATION_LEVELS, TransactionCapabilities.DEFAULT_ISOLATION,
                    TransactionCapabilities.REVISION)) {
                credentials.setProperty(key, "untrusted");
            }

            SocketServerConnection connection = peer.connect(credentials);

            assertTrue(connection.getTransactionCapabilities().isEmpty());
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon).logon(sent.capture());
            Properties offer = sent.getValue();
            assertNotSame(credentials, offer);
            assertTrue(TransactionCapabilities.isOfferedBy(offer));
            assertEquals("client-user", offer.getProperty(KublingURL.CONNECTION.USER_NAME));
            for (String key : List.of(TransactionCapabilities.VERSION, TransactionCapabilities.SUPPORTED,
                    TransactionCapabilities.ISOLATION_LEVELS, TransactionCapabilities.DEFAULT_ISOLATION,
                    TransactionCapabilities.REVISION)) {
                assertNull(offer.getProperty(key));
                assertEquals("untrusted", credentials.getProperty(key));
            }
            assertEquals("999", credentials.getProperty(TransactionCapabilities.CLIENT_VERSION));
            verify(peer.instance, never()).shutdown();
        }
    }

    @Test
    public void testValidDescriptorIsAnImmutableSessionSnapshot() throws Exception {
        LogonResult response = result(capabilities(), 1);
        try (Peer peer = new Peer(response)) {
            SocketServerConnection connection = peer.connect(new Properties());
            assertEquals(capabilities(), connection.getTransactionCapabilities().orElseThrow());

            response.addProperty(TransactionCapabilities.ISOLATION_LEVELS, "untrusted mutation");
            response.addProperty(TransactionCapabilities.REVISION, "changed");
            assertEquals(capabilities(), connection.getTransactionCapabilities().orElseThrow());
            assertThrows(UnsupportedOperationException.class,
                    () -> connection.getTransactionCapabilities().orElseThrow().getIsolationLevels().clear());
        }
    }

    @Test
    public void testExplicitNoTransactionsIsNegotiated() throws Exception {
        TransactionCapabilities none = new TransactionCapabilities(false, Set.of(), 0, "vdb:1");
        try (Peer peer = new Peer(result(none, 1))) {
            assertEquals(none, peer.connect(new Properties()).getTransactionCapabilities().orElseThrow());
        }
    }

    @Test
    public void testFutureVersionDoesNotAdvertiseV1Capabilities() throws Exception {
        LogonResult future = result(capabilities(), 1);
        future.addProperty(TransactionCapabilities.VERSION, "2");
        future.addProperty(TransactionCapabilities.SUPPORTED, "future syntax");
        try (Peer peer = new Peer(future)) {
            assertTrue(peer.connect(new Properties()).getTransactionCapabilities().isEmpty());
            verify(peer.instance, never()).shutdown();
        }
    }

    @Test
    public void testMalformedV1IsAProtocolErrorAndClosesTransport() throws Exception {
        for (Object value : new Object[]{null, true, "TRUE"}) {
            LogonResult malformed = result(capabilities(), 1);
            malformed.addProperty(TransactionCapabilities.SUPPORTED, value);
            try (Peer peer = new Peer(malformed)) {
                CommunicationException failure = assertThrows(CommunicationException.class,
                        () -> peer.connect(new Properties()));
                assertEquals("08S01", KublingSQLException.create(failure).getSQLState());
                assertInstanceOf(IllegalArgumentException.class, failure.getCause());
                assertTrue(failure.getMessage().contains(TransactionCapabilities.SUPPORTED));
                verify(peer.instance).shutdown();
                verify(peer.logon, never()).logoff();
            }
        }
    }

    @Test
    public void testReauthenticationKeepsTheSameContract() throws Exception {
        try (Peer peer = new Peer(result(capabilities(), 1))) {
            SocketServerConnection connection = peer.connect(new Properties());
            LogonResult next = result(capabilities(), 2);
            when(peer.logon.logon(any(Properties.class))).thenReturn(next);

            connection.authenticate();

            assertSame(next, connection.getLogonResult());
            assertEquals(capabilities(), connection.getTransactionCapabilities().orElseThrow());
            verify(peer.logon).logoff();
            verify(peer.instance, never()).shutdown();
        }
    }

    @Test
    public void testReauthenticationCannotChangeOrLoseTheContract() throws Exception {
        LogonResult future = result(capabilities(), 2);
        future.addProperty(TransactionCapabilities.VERSION, "2");
        List<LogonResult> incompatible = List.of(result(null, 2), future,
                result(new TransactionCapabilities(true, Set.of(2, 8), 2, "new-revision"), 2),
                result(new TransactionCapabilities(true, Set.of(2), 2, "vdb:1"), 2),
                result(new TransactionCapabilities(true, Set.of(2, 8), 8, "vdb:1"), 2),
                result(new TransactionCapabilities(false, Set.of(), 0, "vdb:1"), 2));
        for (LogonResult next : incompatible) {
            try (Peer peer = new Peer(result(capabilities(), 1))) {
                SocketServerConnection connection = peer.connect(new Properties());
                when(peer.logon.logon(any(Properties.class))).thenReturn(next);

                CommunicationException failure = assertThrows(CommunicationException.class, connection::authenticate);

                assertEquals("08S01", KublingSQLException.create(failure).getSQLState());
                assertNull(connection.getLogonResult());
                assertTrue(connection.getTransactionCapabilities().isEmpty());
                assertThrows(CommunicationException.class, connection::selectServerInstance);
                verify(peer.instance).shutdown();
                verify(peer.logon, never()).logoff();
            }
        }
    }

    @Test
    public void testMalformedReauthenticationDoesNotRetainOldCapabilities() throws Exception {
        try (Peer peer = new Peer(result(capabilities(), 1))) {
            SocketServerConnection connection = peer.connect(new Properties());
            LogonResult malformed = result(capabilities(), 2);
            malformed.addProperty(TransactionCapabilities.DEFAULT_ISOLATION, "0");
            when(peer.logon.logon(any(Properties.class))).thenReturn(malformed);

            assertThrows(CommunicationException.class, connection::authenticate);

            assertNull(connection.getLogonResult());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            verify(peer.instance).shutdown();
        }
    }

    @Test
    public void testRejectedAuthenticationKeepsTheExistingSessionAndClassification() throws Exception {
        LogonResult original = result(capabilities(), 1);
        try (Peer peer = new Peer(original)) {
            SocketServerConnection connection = peer.connect(new Properties());
            when(peer.logon.logon(any(Properties.class))).thenThrow(new LogonException("rejected"));

            ConnectionException failure = assertThrows(ConnectionException.class, connection::authenticate);

            assertEquals("28000", KublingSQLException.create(failure).getSQLState());
            assertSame(original, connection.getLogonResult());
            assertEquals(capabilities(), connection.getTransactionCapabilities().orElseThrow());
            verify(peer.instance, never()).shutdown();
            verify(peer.logon, never()).logoff();
        }
    }

    @Test
    public void testLegacySessionCanNegotiateDuringReauthentication() throws Exception {
        try (Peer peer = new Peer(result(null, 1))) {
            SocketServerConnection connection = peer.connect(new Properties());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            when(peer.logon.logon(any(Properties.class))).thenReturn(result(capabilities(), 2));

            connection.authenticate();

            assertEquals(capabilities(), connection.getTransactionCapabilities().orElseThrow());
        }
    }

    @Test
    public void testNegotiatedContractCannotResumeOnAnUnverifiedTransport() throws Exception {
        try (Peer peer = new Peer(result(capabilities(), 1))) {
            SocketServerConnection connection = peer.connect(new Properties());
            connection.setFailOver(true);
            when(peer.instance.isOpen()).thenReturn(false);

            CommunicationException failure = assertThrows(CommunicationException.class,
                    connection::selectServerInstance);

            assertEquals("08S01", KublingSQLException.create(failure).getSQLState());
            assertNull(connection.getLogonResult());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            verify(peer.factory).getServerInstance(any());
            verify(peer.instance).shutdown();
            verify(peer.logon, never()).assertIdentity(any());
        }
    }

    @Test
    public void testLegacySessionCanStillResumeOnAnotherTransport() throws Exception {
        LogonResult original = result(null, 1);
        try (Peer peer = new Peer(original)) {
            SocketServerConnection connection = peer.connect(new Properties());
            connection.setFailOver(true);
            ILogon resumedLogon = mock(ILogon.class);
            SocketServerInstance replacement = mock(SocketServerInstance.class);
            when(replacement.getService(ILogon.class)).thenReturn(resumedLogon);
            when(replacement.isOpen()).thenReturn(true);
            when(peer.instance.isOpen()).thenReturn(false);
            when(peer.factory.getServerInstance(any())).thenReturn(replacement);

            assertSame(replacement, connection.selectServerInstance());

            assertSame(original, connection.getLogonResult());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            verify(resumedLogon).assertIdentity(original.getSessionToken());
            verify(resumedLogon, never()).logon(any());
            verify(peer.instance).shutdown();
        }
    }

    @Test
    public void testInvalidSessionCannotSilentlyRenegotiateAsLegacy() throws Exception {
        try (Peer peer = new Peer(result(capabilities(), 1))) {
            SocketServerConnection connection = peer.connect(new Properties());
            doAnswer(invocation -> {
                ResultsReceiver<Object> receiver = invocation.getArgument(1);
                receiver.exceptionOccurred(new InvalidSessionException("expired"));
                return null;
            }).when(peer.instance).send(any(), any(), any());

            assertThrows(InvalidSessionException.class, () -> connection.getService(ILogon.class)
                    .assertIdentity(connection.getLogonResult().getSessionToken()));

            assertNull(connection.getLogonResult());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            assertThrows(CommunicationException.class, connection::selectServerInstance);
            verify(peer.instance).shutdown();
            verify(peer.logon).logon(any());
        }
    }

    private static TransactionCapabilities capabilities() {
        return new TransactionCapabilities(true, Set.of(2, 8), 2, "vdb:1");
    }

    private static LogonResult result(TransactionCapabilities capabilities, long session) {
        LogonResult result = new LogonResult(new SessionToken(session, "test-user"), "test-vdb", "test-cluster");
        if (capabilities != null) {
            capabilities.writeTo(result);
        }
        return result;
    }

    private static final class Peer implements AutoCloseable {
        private final ILogon logon = mock(ILogon.class);
        private final SocketServerInstance instance = mock(SocketServerInstance.class);
        private final SocketServerInstanceFactory factory = mock(SocketServerInstanceFactory.class);
        private SocketServerConnection connection;

        private Peer(LogonResult response) throws Exception {
            when(logon.logon(any(Properties.class))).thenReturn(response);
            doReturn(ResultsFuture.NULL_FUTURE).when(logon).logoff();
            when(instance.getService(ILogon.class)).thenReturn(logon);
            when(instance.getCryptor()).thenReturn(new NullCryptor());
            when(instance.getServerVersion()).thenReturn("26.6");
            when(instance.getSynchTimeout()).thenReturn(1000L);
            when(instance.isOpen()).thenReturn(true);
            when(factory.getServerInstance(any())).thenReturn(instance);
        }

        private SocketServerConnection connect(Properties properties) throws Exception {
            connection = new SocketServerConnection(factory, false,
                    new UrlServerDiscovery(new KublingURL("mm://127.0.0.1:31000")), properties);
            return connection;
        }

        @Override
        public void close() {
            if (connection != null) {
                connection.close();
            }
        }
    }
}
