/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.net.socket;

import com.kubling.client.ReadOnlySnapshotCapabilities;
import com.kubling.client.TransactionCapabilities;
import com.kubling.client.security.ILogon;
import com.kubling.client.security.InvalidSessionException;
import com.kubling.client.security.LogonException;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.util.ResultsReceiver;
import com.kubling.core.KublingException;
import com.kubling.core.crypto.NullCryptor;
import com.kubling.jdbc.KublingSQLException;
import com.kubling.net.CommunicationException;
import com.kubling.net.KublingURL;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static com.kubling.client.ReadOnlySnapshotCapabilities.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Native session negotiation with a simulated transport, not physical snapshot certification. */
public class TestReadOnlySnapshotNegotiation {
    @Test
    public void testPassiveOfferDoesNotActivateSnapshotOrJdbcIsolation() throws Exception {
        ReadOnlySnapshotCapabilities advertised = new ReadOnlySnapshotCapabilities(true, NONE, "resource:1");
        try (Peer peer = new Peer(result(advertised, 1))) {
            Properties credentials = new Properties();
            credentials.setProperty(ACCEPTED_MODE, LOCAL_READ_ONLY);
            SocketServerConnection connection = peer.connect(credentials);
            assertEquals(advertised, connection.getReadOnlySnapshotCapabilities().orElseThrow());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon).logon(sent.capture());
            assertTrue(isOfferedBy(sent.getValue()));
            assertFalse(isRequestedBy(sent.getValue()));
            assertNull(sent.getValue().getProperty(ACCEPTED_MODE));
            assertEquals("1", sent.getValue().getProperty(TransactionCapabilities.CLIENT_VERSION));
            assertEquals(LOCAL_READ_ONLY, credentials.getProperty(ACCEPTED_MODE));
        }
    }

    @Test
    public void testExplicitAcceptanceWorksWithoutTransactionDescriptorAndIsImmutable() throws Exception {
        LogonResult response = result(accepted(), 1);
        try (Peer peer = new Peer(response)) {
            SocketServerConnection connection = peer.connect(required());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            assertEquals(accepted(), connection.getReadOnlySnapshotCapabilities().orElseThrow());
            response.addProperty(REVISION, "mutated");
            assertEquals("resource:1", connection.getReadOnlySnapshotCapabilities().orElseThrow().getRevision());
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon).logon(sent.capture());
            assertTrue(isRequestedBy(sent.getValue()));
        }
    }

    @Test
    public void testOldUnsupportedUnacceptedAndFutureServersRejectRequiredMode() throws Exception {
        List<LogonResult> responses = new ArrayList<>();
        responses.add(result(null, 1));
        responses.add(result(new ReadOnlySnapshotCapabilities(false, NONE, "resource:1"), 1));
        responses.add(result(new ReadOnlySnapshotCapabilities(true, NONE, "resource:1"), 1));
        LogonResult future = result(accepted(), 1);
        future.addProperty(VERSION, "2");
        responses.add(future);
        for (LogonResult response : responses) {
            try (Peer peer = new Peer(response)) {
                KublingException error = assertThrows(KublingException.class, () -> peer.connect(required()));
                assertEquals("0A000", KublingSQLException.create(error).getSQLState());
                verify(peer.instance).shutdown();
                verify(peer.logon, never()).logoff();
            }
        }
    }

    @Test
    public void testMalformedAndUnsolicitedAcceptanceAreProtocolErrors() throws Exception {
        LogonResult malformed = result(accepted(), 1);
        malformed.addProperty(SUPPORTED, Boolean.TRUE);
        for (LogonResult response : List.of(malformed, result(accepted(), 1))) {
            try (Peer peer = new Peer(response)) {
                KublingException error = assertThrows(KublingException.class,
                        () -> peer.connect(new Properties()));
                assertEquals("08S01", KublingSQLException.create(error).getSQLState());
                verify(peer.instance).shutdown();
            }
        }
    }

    @Test
    public void testInvalidOptionIsNotAnAuthenticationFailure() throws Exception {
        try (Peer peer = new Peer(result(null, 1))) {
            Properties properties = new Properties();
            properties.setProperty(PROPERTY, "best-effort");
            KublingException error = assertThrows(KublingException.class, () -> peer.connect(properties));
            assertEquals("HY024", KublingSQLException.create(error).getSQLState());
            verifyNoInteractions(peer.logon);
        }
    }

    @Test
    public void testIdleReauthenticationPinsModeEvenIfOriginalPropertiesAreChanged() throws Exception {
        try (Peer peer = new Peer(result(accepted(), 1))) {
            Properties properties = required();
            SocketServerConnection connection = peer.connect(properties);
            properties.setProperty(PROPERTY, OFF);
            when(peer.logon.logon(any(Properties.class))).thenReturn(result(accepted(), 2));
            connection.authenticate();
            assertEquals(accepted(), connection.getReadOnlySnapshotCapabilities().orElseThrow());
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon, times(2)).logon(sent.capture());
            assertTrue(isRequestedBy(sent.getAllValues().get(1)));
        }
    }

    @Test
    public void testReauthenticationCannotChangeRevisionLoseModeOrNegotiateFutureVersion() throws Exception {
        LogonResult future = result(accepted(), 2);
        future.addProperty(VERSION, "2");
        for (LogonResult next : List.of(result(null, 2), future,
                result(new ReadOnlySnapshotCapabilities(true, LOCAL_READ_ONLY, "changed"), 2),
                result(new ReadOnlySnapshotCapabilities(true, NONE, "resource:1"), 2))) {
            try (Peer peer = new Peer(result(accepted(), 1))) {
                SocketServerConnection connection = peer.connect(required());
                when(peer.logon.logon(any(Properties.class))).thenReturn(next);
                CommunicationException failure = assertThrows(CommunicationException.class, connection::authenticate);
                assertEquals("08S01", KublingSQLException.create(failure).getSQLState());
                assertNull(connection.getLogonResult());
                assertTrue(connection.getReadOnlySnapshotCapabilities().isEmpty());
                verify(peer.instance).shutdown();
            }
        }
    }

    @Test
    public void testAcceptedModeCannotResumeOnReplacementTransportWithoutJdbcDescriptor() throws Exception {
        try (Peer peer = new Peer(result(accepted(), 1))) {
            SocketServerConnection connection = peer.connect(required());
            connection.setFailOver(true);
            when(peer.instance.isOpen()).thenReturn(false);
            assertThrows(CommunicationException.class, connection::selectServerInstance);
            assertNull(connection.getLogonResult());
            assertTrue(connection.getReadOnlySnapshotCapabilities().isEmpty());
            verify(peer.factory).getServerInstance(any());
            verify(peer.logon, never()).assertIdentity(any());
        }
    }

    @Test
    public void testInvalidSessionCannotSilentlyResumeSnapshot() throws Exception {
        try (Peer peer = new Peer(result(accepted(), 1))) {
            SocketServerConnection connection = peer.connect(required());
            doAnswer(invocation -> {
                ResultsReceiver<Object> receiver = invocation.getArgument(1);
                receiver.exceptionOccurred(new InvalidSessionException("expired"));
                return null;
            }).when(peer.instance).send(any(), any(), any());
            assertThrows(InvalidSessionException.class, () -> connection.getService(ILogon.class)
                    .assertIdentity(connection.getLogonResult().getSessionToken()));
            assertNull(connection.getLogonResult());
            assertTrue(connection.getReadOnlySnapshotCapabilities().isEmpty());
            assertThrows(CommunicationException.class, connection::selectServerInstance);
            verify(peer.instance).shutdown();
        }
    }

    @Test
    public void testAsynchronousSessionLossInvalidatesSnapshotDescriptor() throws Exception {
        try (Peer peer = new Peer(result(accepted(), 1))) {
            SocketServerConnection connection = peer.connect(required());
            AtomicReference<ResultsReceiver<Object>> receiver = new AtomicReference<>();
            doAnswer(invocation -> { receiver.set(invocation.getArgument(1)); return null; })
                    .when(peer.instance).send(any(), any(), any());
            ResultsFuture<?> response = connection.getService(ILogon.class).ping();
            assertNotNull(receiver.get());
            receiver.get().exceptionOccurred(new InvalidSessionException("expired after dispatch"));
            assertThrows(ExecutionException.class, response::get);
            assertNull(connection.getLogonResult());
            assertTrue(connection.getReadOnlySnapshotCapabilities().isEmpty());
            verify(peer.instance).shutdown();
        }
    }

    @Test
    public void testAbortDoesNotRecursivelyAbortOtherPendingFutures() throws Exception {
        try (Peer peer = new Peer(result(accepted(), 1))) {
            SocketServerConnection connection = peer.connect(required());
            List<ResultsReceiver<Object>> receivers = new ArrayList<>();
            doAnswer(invocation -> { receivers.add(invocation.getArgument(1)); return null; })
                    .when(peer.instance).send(any(), any(), any());
            ResultsFuture<?> first = connection.getService(ILogon.class).ping();
            ResultsFuture<?> second = connection.getService(ILogon.class).ping();
            doAnswer(invocation -> {
                receivers.get(1).exceptionOccurred(new CommunicationException("transport shutdown"));
                return null;
            }).when(peer.instance).shutdown();
            receivers.getFirst().exceptionOccurred(new InvalidSessionException("expired after dispatch"));
            assertThrows(ExecutionException.class, first::get);
            assertThrows(ExecutionException.class, second::get);
            assertNull(connection.getLogonResult());
            verify(peer.instance).shutdown();
        }
    }

    @Test
    public void testAuthenticationClassificationIsPreserved() throws Exception {
        try (Peer peer = new Peer(result(accepted(), 1))) {
            when(peer.logon.logon(any(Properties.class))).thenThrow(new LogonException("rejected"));
            KublingException error = assertThrows(KublingException.class, () -> peer.connect(required()));
            assertEquals("28000", KublingSQLException.create(error).getSQLState());
        }
    }

    private static Properties required() {
        Properties properties = new Properties();
        properties.setProperty(PROPERTY, REQUIRED);
        return properties;
    }

    private static ReadOnlySnapshotCapabilities accepted() {
        return new ReadOnlySnapshotCapabilities(true, LOCAL_READ_ONLY, "resource:1");
    }

    private static LogonResult result(ReadOnlySnapshotCapabilities descriptor, long session) {
        LogonResult result = new LogonResult(new SessionToken(session, "user"), "vdb", "cluster");
        if (descriptor != null) {
            descriptor.writeTo(result);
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
            when(instance.getServerVersion()).thenReturn("26.7.1");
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
