/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.net.socket;

import com.kubling.client.DQP;
import com.kubling.client.RequestMessage;
import com.kubling.client.ResultsMessage;
import com.kubling.client.TransactionCapabilities;
import com.kubling.client.TransactionScopeCapabilities;
import com.kubling.client.security.ILogon;
import com.kubling.client.security.InvalidSessionException;
import com.kubling.client.security.LogonException;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.util.ResultsReceiver;
import com.kubling.core.AuthorizationDeniedException;
import com.kubling.core.KublingComponentException;
import com.kubling.core.KublingException;
import com.kubling.core.crypto.NullCryptor;
import com.kubling.jdbc.KublingSQLException;
import com.kubling.net.CommunicationException;
import com.kubling.net.KublingURL;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static com.kubling.client.TransactionScopeCapabilities.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Negotiation using simulated native services, not certification of physical resource isolation. */
public class TestTransactionScopeNegotiation {
    @Test
    public void testPassiveOfferCannotBeForgedIntoAcceptance() throws Exception {
        try (Peer peer = new Peer(result(null, 1))) {
            Properties claims = new Properties();
            claims.setProperty(ACCEPTED, "true");
            claims.setProperty(REQUESTED_ID, "forged");
            SocketServerConnection connection = peer.connect(claims);
            assertTrue(connection.getTransactionScopeCapabilities().isEmpty());
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon).logon(sent.capture());
            assertTrue(isOfferedBy(sent.getValue()));
            assertNull(sent.getValue().getProperty(REQUESTED_ID));
            assertNull(sent.getValue().getProperty(ACCEPTED));
        }
    }

    @Test
    public void testExplicitScopeAndGlobalDescriptorAreIndependentAndFrozen() throws Exception {
        LogonResult response = result(scope("portable-local", "r1"), 1);
        var global = new TransactionCapabilities(false, Set.of(), 0, "global");
        global.writeTo(response);
        try (Peer peer = new Peer(response)) {
            SocketServerConnection connection = peer.connect(required());
            assertEquals(global, connection.getTransactionCapabilities().orElseThrow());
            assertEquals(scope("portable-local", "r1"), connection.getTransactionScopeCapabilities().orElseThrow());
            response.addProperty(REVISION, "client mutation");
            assertEquals("r1", connection.getTransactionScopeCapabilities().orElseThrow().getRevision());
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon).logon(sent.capture());
            assertEquals("portable-local", sent.getValue().getProperty(REQUESTED_ID));
            assertNull(sent.getValue().getProperty(PROPERTY));
        }
    }

    @Test
    public void testOldRejectedUnsupportedAndFutureServersFailRequiredScope() throws Exception {
        List<LogonResult> responses = new ArrayList<>();
        responses.add(result(null, 1));
        LogonResult rejected = result(null, 1);
        writeRejectionTo(rejected);
        responses.add(rejected);
        responses.add(result(new TransactionScopeCapabilities("portable-local",
                new TransactionCapabilities(false, Set.of(), 0, "r1")), 1));
        LogonResult future = result(null, 1);
        future.addProperty(VERSION, "2");
        responses.add(future);
        for (LogonResult response : responses) {
            try (Peer peer = new Peer(response)) {
                assertFailure("0A000", () -> peer.connect(required()));
                verify(peer.instance).shutdown();
            }
        }
    }

    @Test
    public void testMalformedWrongIdentityAndUnrequestedResponsesFailProtocol() throws Exception {
        LogonResult malformed = result(scope("portable-local", "r1"), 1);
        malformed.addProperty(SUPPORTED, Boolean.TRUE);
        LogonResult noSession = new LogonResult();
        scope("portable-local", "r1").writeTo(noSession);
        for (LogonResult response : List.of(malformed, noSession, result(scope("other", "r1"), 1))) {
            try (Peer peer = new Peer(response)) {
                assertFailure("08S01", () -> peer.connect(required()));
            }
        }
        try (Peer peer = new Peer(result(scope("portable-local", "r1"), 1))) {
            assertFailure("08S01", () -> peer.connect(new Properties()));
        }
    }

    @Test
    public void testReauthenticationCannotRetargetThroughMutatedProperties() throws Exception {
        try (Peer peer = new Peer(result(scope("portable-local", "r1"), 1))) {
            Properties properties = required();
            SocketServerConnection connection = peer.connect(properties);
            properties.setProperty(PROPERTY, "different");
            properties.setProperty(REQUESTED_ID, "different");
            when(peer.logon.logon(any())).thenReturn(result(scope("portable-local", "r1"), 2));
            connection.authenticate();
            ArgumentCaptor<Properties> sent = ArgumentCaptor.forClass(Properties.class);
            verify(peer.logon, times(2)).logon(sent.capture());
            assertEquals("portable-local", sent.getAllValues().get(1).getProperty(REQUESTED_ID));
        }
    }

    @Test
    public void testReauthenticationRejectsLossAndAnyGuaranteeChange() throws Exception {
        var stronger = new TransactionScopeCapabilities("portable-local",
                new TransactionCapabilities(true, Set.of(2, 8), 2, "r1"));
        for (LogonResult next : List.of(result(null, 2), result(scope("portable-local", "r2"), 2),
                result(scope("other", "r1"), 2), result(stronger, 2))) {
            try (Peer peer = new Peer(result(scope("portable-local", "r1"), 1))) {
                SocketServerConnection connection = peer.connect(required());
                when(peer.logon.logon(any())).thenReturn(next);
                assertFailure("08S01", connection::authenticate);
                assertNull(connection.getLogonResult());
                assertTrue(connection.getTransactionScopeCapabilities().isEmpty());
                verify(peer.instance).shutdown();
            }
        }
    }

    @Test
    public void testSelectedScopeCannotFailOverWithoutGlobalV1() throws Exception {
        try (Peer peer = new Peer(result(scope("portable-local", "r1"), 1))) {
            SocketServerConnection connection = peer.connect(required());
            assertTrue(connection.getTransactionCapabilities().isEmpty());
            connection.setFailOver(true);
            when(peer.instance.isOpen()).thenReturn(false);
            assertFailure("08S01", connection::selectServerInstance);
            verify(peer.factory).getServerInstance(any());
            verify(peer.logon, never()).assertIdentity(any());
        }
    }

    @Test
    public void testAsyncLossAndSqlConnectionErrorsAbortWithoutRecursiveShutdown() throws Exception {
        for (boolean resultsMessage : new boolean[]{false, true}) {
            try (Peer peer = new Peer(result(scope("portable-local", "r1"), 1))) {
                SocketServerConnection connection = peer.connect(required());
                List<ResultsReceiver<Object>> receivers = new ArrayList<>();
                doAnswer(i -> { receivers.add(i.getArgument(1)); return null; })
                        .when(peer.instance).send(any(), any(), any());
                ResultsFuture<?> first = connection.getService(DQP.class).executeRequest(1, new RequestMessage());
                connection.getService(ILogon.class).ping();
                doAnswer(i -> {
                    receivers.get(1).exceptionOccurred(new CommunicationException("shutdown"));
                    return null;
                })
                        .when(peer.instance).shutdown();
                if (resultsMessage) {
                    ResultsMessage message = new ResultsMessage();
                    message.setException(new SQLException("session lost", "08S01", 31311));
                    receivers.getFirst().receiveResults(message);
                    assertSame(message, first.get());
                } else {
                    receivers.getFirst().exceptionOccurred(new InvalidSessionException("expired"));
                    assertThrows(java.util.concurrent.ExecutionException.class, first::get);
                }
                assertNull(connection.getLogonResult());
                assertTrue(connection.getTransactionScopeCapabilities().isEmpty());
                verify(peer.instance).shutdown();
            }
        }
    }

    @Test
    public void testSynchronousCommunicationFailureAbortsSelectedScope() throws Exception {
        try (Peer peer = new Peer(result(scope("portable-local", "r1"), 1))) {
            SocketServerConnection connection = peer.connect(required());
            doAnswer(i -> {
                ResultsReceiver<Object> receiver = i.getArgument(1);
                receiver.exceptionOccurred(new CommunicationException("connection lost"));
                return null;
            }).when(peer.instance).send(any(), any(), any());
            assertFailure("08S01", () -> connection.getService(ILogon.class)
                    .assertIdentity(connection.getLogonResult().getSessionToken()));
            assertTrue(connection.getTransactionScopeCapabilities().isEmpty());
            verify(peer.instance).shutdown();
        }
    }

    @Test
    public void testInvalidOptionAndAuthenticationAuthorizationKeepClassification() throws Exception {
        try (Peer peer = new Peer(result(null, 1))) {
            Properties invalid = required();
            invalid.put(PROPERTY, Boolean.TRUE);
            assertFailure("HY024", () -> peer.connect(invalid));
            verifyNoInteractions(peer.logon);
        }
        for (boolean authorization : new boolean[]{false, true}) {
            try (Peer peer = new Peer(result(null, 1))) {
                KublingException failure = authorization
                        ? new KublingComponentException(new AuthorizationDeniedException("denied"))
                        : new LogonException("rejected");
                when(peer.logon.logon(any())).thenThrow(failure);
                assertFailure(authorization ? "42501" : "28000", () -> peer.connect(required()));
            }
        }
    }

    private static void assertFailure(String state, org.junit.jupiter.api.function.Executable action) {
        assertEquals(state, KublingSQLException.create(assertThrows(KublingException.class, action)).getSQLState());
    }

    private static Properties required() {
        Properties properties = new Properties();
        properties.setProperty(PROPERTY, "portable-local");
        return properties;
    }

    private static TransactionScopeCapabilities scope(String id, String revision) {
        return new TransactionScopeCapabilities(id, new TransactionCapabilities(true, Set.of(2), 2, revision));
    }

    private static LogonResult result(TransactionScopeCapabilities scope, long session) {
        LogonResult result = new LogonResult(new SessionToken(session, "user"), "vdb", "cluster");
        if (scope != null) {
            scope.writeTo(result);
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
