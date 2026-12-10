/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.jdbc;

import com.kubling.client.*;
import com.kubling.client.security.LogonException;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.xa.XidImpl;
import com.kubling.net.ConnectionException;
import com.kubling.net.ServerConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import javax.sql.ConnectionEventListener;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.kubling.client.TransactionScopeCapabilities.PROPERTY;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Client contract tests with simulated resource managers; they do not certify physical isolation. */
@Timeout(20)
public class TestTransactionScope {
    private static final TransactionCapabilities GLOBAL = new TransactionCapabilities(false, Set.of(), 0, "global");

    @Test
    public void testEffectiveMetadataDoesNotCertifyGlobalVdb() throws Exception {
        try (Peer scoped = new Peer(scope("portable-local", "r1"), GLOBAL, required());
             Peer ordinary = new Peer(null, GLOBAL, new Properties())) {
            assertFalse(ordinary.connection.getMetaData().supportsTransactions());
            assertEquals(0, ordinary.connection.getMetaData().getDefaultTransactionIsolation());
            assertEquals(GLOBAL, scoped.server.getTransactionCapabilities().orElseThrow());
            assertTrue(scoped.connection.getMetaData().supportsTransactions());
            assertEquals(2, scoped.connection.getMetaData().getDefaultTransactionIsolation());
            for (int level : new int[]{0, 1, 2, 4, 8}) {
                assertEquals(level == 2, scoped.connection.getMetaData().supportsTransactionIsolationLevel(level));
            }
            assertEquals("portable-local", scoped.connection.getTransactionScopeCapabilities().orElseThrow().getId());
            verifyNoInteractions(scoped.dqp, ordinary.dqp);
        }
    }

    @Test
    public void testRejectedLevelsAndOffNeverBeginOrSendApplicationSql() throws Exception {
        try (Peer peer = new Peer(scope("portable-local", "r1"), null, required())) {
            for (int level : new int[]{1, 4, 8}) {
                assertState("0A000", () -> peer.connection.setTransactionIsolation(level));
                assertEquals(2, peer.connection.getTransactionIsolation());
            }
            try (StatementImpl statement = peer.connection.createStatement()) {
                statement.setExecutionProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, "OFF");
                assertState("0A000", () -> statement.execute("select 1"));
            }
            assertTrue(peer.connection.getAutoCommit());
            assertFalse(peer.connection.isInLocalTxn());
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testLocalLifecycleAndOrdinaryBeginResponseRemainUnchanged() throws Exception {
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required());
             StatementImpl statement = peer.connection.createStatement()) {
            peer.connection.setAutoCommit(false);
            assertTrue(statement.execute("select 1"));
            peer.connection.commit();
            assertTrue(statement.execute("select 2"));
            peer.connection.rollback();
            verify(peer.dqp, times(2)).begin();
            verify(peer.dqp).commit();
            verify(peer.dqp).rollback();
            ArgumentCaptor<RequestMessage> request = ArgumentCaptor.forClass(RequestMessage.class);
            verify(peer.dqp, times(2)).executeRequest(anyLong(), request.capture());
            request.getAllValues().forEach(r -> assertEquals(2, r.getTransactionIsolation()));
            assertTrue(peer.connection.getReadOnlySnapshotCapabilities().isEmpty());
        }
    }

    @Test
    public void testScopeAndReadOnlySnapshotRequireIndependentAcceptance() throws Exception {
        Properties options = required();
        options.setProperty(ReadOnlySnapshotCapabilities.PROPERTY, ReadOnlySnapshotCapabilities.REQUIRED);
        try (Peer missingSnapshot = new Peer(scope("portable-local", "r1"), GLOBAL, options)) {
            assertState("0A000", missingSnapshot.connection::createStatement);
            verifyNoInteractions(missingSnapshot.dqp);
        }
        var snapshot = new ReadOnlySnapshotCapabilities(true, ReadOnlySnapshotCapabilities.LOCAL_READ_ONLY, "snap-r1");
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, options, snapshot, new HashSet<>())) {
            assertState("25000", () -> peer.connection.createStatement().execute("select 1"));
            peer.connection.setAutoCommit(false);
            try (StatementImpl statement = peer.connection.createStatement()) {
                assertTrue(statement.execute("select 1"));
                assertEquals("snapshot-id", peer.connection.getReadOnlySnapshotId().orElseThrow());
            }
            assertFalse(peer.connection.getMetaData().supportsTransactionIsolationLevel(8));
            assertState("0A000", () -> peer.connection.startTransaction(xid(), XAResource.TMNOFLAGS, 0));
        }
    }

    @Test
    public void testScopeCannotBeRetargetedThroughPropertiesSettersOrDerivedWrapper() throws Exception {
        Properties options = required();
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, options)) {
            options.setProperty(PROPERTY, "different");
            peer.connection.getConnectionProps().setProperty(PROPERTY, "different");
            peer.connection.setExecutionProperty(PROPERTY, "different");
            try (StatementImpl statement = peer.connection.createStatement()) {
                statement.setExecutionProperty(PROPERTY, "different");
                assertTrue(statement.execute("select 1"));
                assertEquals("portable-local", statement.getConnection()
                        .getTransactionScopeCapabilities().orElseThrow().getId());
            }
            ConnectionImpl different = new ConnectionImpl(peer.server, options, "jdbc:kubling:test");
            assertState("08S01", different::createStatement);
            ConnectionImpl missing = new ConnectionImpl(peer.server, new Properties(), "jdbc:kubling:test");
            assertState("08S01", missing::createStatement);
            assertEquals("portable-local", peer.connection.getTransactionScopeCapabilities().orElseThrow().getId());
        }
    }

    @Test
    public void testDriverRejectsMissingContractBeforeReturningConnectionAndAborts() throws Exception {
        try (Peer peer = new Peer(null, GLOBAL, new Properties())) {
            KublingDriver driver = new KublingDriver();
            driver.setSocketProfile((url, options) -> new ConnectionImpl(peer.server, options, url));
            assertState("0A000", () -> driver.connect(
                    "jdbc:kubling:test@mm://localhost:31000;transactionScope=portable-local", new Properties()));
            verify(peer.server).abort();
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testProfileCannotReturnAnExistingConnectionUnderAnotherScope() throws Exception {
        for (boolean unscoped : new boolean[]{false, true}) {
            try (Peer peer = new Peer(unscoped ? null : scope("portable-local", "r1"), null,
                    unscoped ? new Properties() : required())) {
                KublingDriver driver = new KublingDriver();
                driver.setSocketProfile((url, options) -> peer.connection);
                assertState(unscoped ? "0A000" : "08S01", () -> driver.connect(
                        "jdbc:kubling:test@mm://localhost:31000;transactionScope=other", new Properties()));
                verify(peer.server).abort();
                verifyNoInteractions(peer.dqp);
            }
        }
    }

    @Test
    public void testMissingScopeCannotDowngradeToPositiveGlobalV1() throws Exception {
        var global = new TransactionCapabilities(true, Set.of(2, 8), 8, "global");
        try (Peer peer = new Peer(null, global, required())) {
            assertState("0A000", peer.connection::createStatement);
            assertState("0A000", () -> peer.connection.setAutoCommit(false));
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testReauthenticationResponseMustPreserveScopeBeforeRecordingNewSession() throws Exception {
        for (String change : List.of("revision", "loss", "weaker", "default")) {
            try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required())) {
                doAnswer(i -> {
                    peer.logon.set(logon(2));
                    switch (change) {
                        case "loss" -> peer.scopes.set(Optional.empty());
                        case "weaker" -> peer.scopes.set(Optional.of(new TransactionScopeCapabilities("portable-local",
                                new TransactionCapabilities(true, Set.of(1), 1, "r1"))));
                        case "default" -> peer.scopes.set(Optional.of(new TransactionScopeCapabilities("portable-local",
                                new TransactionCapabilities(true, Set.of(2, 8), 8, "r1"))));
                        default -> peer.scopes.set(Optional.of(scope("portable-local", "r2")));
                    }
                    return null;
                }).when(peer.server).authenticate();
                assertState("08S01", () -> peer.connection.changeUser("other", "password"));
                assertTrue(peer.connection.isClosed());
                verify(peer.server).abort();
                verifyNoInteractions(peer.dqp);
            }
        }
    }

    @Test
    public void testDriverNormalizesUrlOptionAndPreservesApplicationInput() throws Exception {
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required())) {
            KublingDriver driver = new KublingDriver();
            driver.setSocketProfile((url, options) -> new ConnectionImpl(peer.server, options, url));
            Properties input = new Properties();
            try (ConnectionImpl connection = driver.connect(
                    "jdbc:kubling:test@mm://localhost:31000;TRANSACTIONSCOPE=portable-local", input)) {
                assertTrue(input.isEmpty());
                assertEquals("portable-local", connection.getTransactionScopeCapabilities().orElseThrow().getId());
            }
        }
    }

    @Test
    public void testUnexpectedSessionRevisionAndGuaranteeChangesInvalidateBeforeSql() throws Exception {
        for (String change : List.of("session", "no-token", "revision", "identity", "guarantees", "loss", "malformed")) {
            try (Peer peer = new Peer(scope("portable-local", "r1"), null, required())) {
                switch (change) {
                    case "session" -> peer.logon.set(logon(2));
                    case "no-token" -> peer.logon.set(new LogonResult());
                    case "revision" -> peer.scopes.set(Optional.of(scope("portable-local", "r2")));
                    case "identity" -> peer.scopes.set(Optional.of(scope("different", "r1")));
                    case "guarantees" -> peer.scopes.set(Optional.of(new TransactionScopeCapabilities("portable-local",
                            new TransactionCapabilities(true, Set.of(2, 8), 2, "r1"))));
                    case "loss" -> peer.scopes.set(Optional.empty());
                    default -> when(peer.server.getTransactionScopeCapabilities())
                            .thenThrow(new IllegalArgumentException("malformed"));
                }
                assertState("08S01", peer.connection::createStatement);
                assertTrue(peer.connection.isClosed());
                verify(peer.server).abort();
                verifyNoInteractions(peer.dqp);
            }
        }
    }

    @Test
    public void testExplicitIdleReauthenticationRequiresExactScopeAndKeepsIsolation() throws Exception {
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required())) {
            doAnswer(i -> { peer.logon.set(logon(2)); return null; }).when(peer.server).authenticate();
            peer.connection.changeUser("other", "password");
            assertEquals(2, peer.connection.getTransactionIsolation());
            assertEquals("r1", peer.connection.getTransactionScopeCapabilities().orElseThrow().getRevision());
            peer.scopes.set(Optional.empty());
            assertState("08S01", () -> peer.connection.changeUser("third", "password"));
            assertTrue(peer.connection.isClosed());
        }
    }

    @Test
    public void testActiveTransactionCannotReauthenticateAndAuthFailureKeeps28000() throws Exception {
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required())) {
            doThrow(new ConnectionException(new LogonException("rejected"))).when(peer.server).authenticate();
            assertState("28000", () -> peer.connection.changeUser("other", "password"));
            assertFalse(peer.connection.isClosed());
        }
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required())) {
            peer.connection.setAutoCommit(false);
            peer.connection.beginLocalTxnIfNeeded();
            assertThrows(SQLException.class, () -> peer.connection.changeUser("other", "password"));
            verify(peer.server, never()).authenticate();
            peer.connection.rollback();
        }
    }

    @Test
    public void testPoolRetainsScopeAndReportsProtocolLoss() throws Exception {
        try (Peer peer = new Peer(scope("portable-local", "r1"), GLOBAL, required())) {
            XAConnectionImpl pool = new XAConnectionImpl(peer.connection);
            ConnectionEventListener events = mock(ConnectionEventListener.class);
            pool.addConnectionEventListener(events);
            Connection first = pool.getConnection();
            first.setAutoCommit(false);
            first.createStatement().execute("select 1");
            peer.connection.getConnectionProps().setProperty(PROPERTY, "different");
            first.close();
            verify(peer.dqp).rollback();
            verify(events).connectionClosed(any());
            Connection next = pool.getConnection();
            assertEquals("portable-local", next.unwrap(KublingConnection.class)
                    .getTransactionScopeCapabilities().orElseThrow().getId());
            assertTrue(next.getAutoCommit());
            peer.scopes.set(Optional.of(scope("portable-local", "r2")));
            assertState("08S01", next::getAutoCommit);
            verify(events).connectionErrorOccurred(any());
            verify(peer.server).abort();
        }
    }

    @Test
    public void testSameRmDistinguishesScopeAndPreservesUnscopedComparison() throws Exception {
        try (Peer first = new Peer(scope("portable-local", "r1"), null, required());
             Peer same = new Peer(scope("portable-local", "r1"), null, required());
             Peer other = new Peer(scope("other", "r1"), null, options("other"));
             Peer ordinary = new Peer(null, null, new Properties());
             Peer secondOrdinary = new Peer(null, null, new Properties())) {
            XAConnectionImpl xa = new XAConnectionImpl(first.connection);
            assertTrue(xa.isSameRM(new XAConnectionImpl(same.connection)));
            assertFalse(xa.isSameRM(new XAConnectionImpl(other.connection)));
            assertFalse(xa.isSameRM(new XAConnectionImpl(ordinary.connection)));
            assertTrue(new XAConnectionImpl(ordinary.connection)
                    .isSameRM(new XAConnectionImpl(secondOrdinary.connection)));
        }
    }

    @Test
    public void testPreparedXaSurvivesLogicalPhysicalCloseAndRecovery() throws Exception {
        for (boolean commit : new boolean[]{true, false}) {
            Set<XidImpl> prepared = new HashSet<>();
            try (Peer first = new Peer(scope("portable-local", "r1"), GLOBAL, required(), null, prepared);
                 Peer recovery = new Peer(scope("portable-local", "r1"), GLOBAL, required(), null, prepared)) {
                XAConnectionImpl xa = new XAConnectionImpl(first.connection);
                ConnectionEventListener events = mock(ConnectionEventListener.class);
                xa.addConnectionEventListener(events);
                Connection logical = xa.getConnection();
                XidImpl xid = xid();
                xa.start(xid, XAResource.TMNOFLAGS);
                xa.end(xid, XAResource.TMSUCCESS);
                assertEquals(XAResource.XA_OK, xa.prepare(xid));
                logical.close();
                verify(events, never()).connectionClosed(any());
                verify(events, never()).connectionErrorOccurred(any());
                assertThrows(SQLException.class, xa::getConnection);
                xa.close();
                verify(first.server, never()).abort();
                verify(first.dqp, never()).rollback(any());
                XAConnectionImpl other = new XAConnectionImpl(recovery.connection);
                assertArrayEquals(new Xid[]{xid}, other.recover(XAResource.TMSTARTRSCAN));
                if (commit) {
                    other.commit(xid, false);
                } else {
                    other.rollback(xid);
                }
                assertEquals(0, other.recover(XAResource.TMENDRSCAN).length);
            }
        }
    }

    private static void assertState(String state, org.junit.jupiter.api.function.Executable action) {
        assertEquals(state, assertThrows(SQLException.class, action).getSQLState());
    }

    private static TransactionScopeCapabilities scope(String id, String revision) {
        return new TransactionScopeCapabilities(id, new TransactionCapabilities(true, Set.of(2), 2, revision));
    }

    private static Properties required() {
        return options("portable-local");
    }

    private static Properties options(String id) {
        Properties properties = new Properties();
        properties.setProperty(PROPERTY, id);
        return properties;
    }

    private static LogonResult logon(long session) {
        return new LogonResult(new SessionToken(session, "user"), "vdb", "cluster");
    }

    private static XidImpl xid() {
        return new XidImpl(31, new byte[]{1, 2, 3}, new byte[]{4});
    }

    private static <T> ResultsFuture<T> completed(T value) {
        ResultsFuture<T> result = new ResultsFuture<>();
        result.getResultsReceiver().receiveResults(value);
        return result;
    }

    private static final class Peer implements AutoCloseable {
        final ServerConnection server = mock(ServerConnection.class);
        final DQP dqp = mock(DQP.class);
        final AtomicReference<Optional<TransactionScopeCapabilities>> scopes;
        final AtomicReference<LogonResult> logon = new AtomicReference<>(logon(1));
        final ConnectionImpl connection;

        Peer(TransactionScopeCapabilities scope, TransactionCapabilities global, Properties properties)
                throws Exception {
            this(scope, global, properties, null, new HashSet<>());
        }

        Peer(TransactionScopeCapabilities scope, TransactionCapabilities global, Properties properties,
             ReadOnlySnapshotCapabilities snapshot, Set<XidImpl> prepared) throws Exception {
            scopes = new AtomicReference<>(Optional.ofNullable(scope));
            when(server.getLogonResult()).thenAnswer(i -> logon.get());
            when(server.getTransactionScopeCapabilities()).thenAnswer(i -> scopes.get());
            when(server.getTransactionCapabilities()).thenReturn(Optional.ofNullable(global));
            when(server.getReadOnlySnapshotCapabilities()).thenReturn(Optional.ofNullable(snapshot));
            when(server.getService(DQP.class)).thenReturn(dqp);
            when(server.isSameInstance(any())).thenReturn(true);
            when(dqp.begin()).thenAnswer(i -> snapshot == null ? ResultsFuture.NULL_FUTURE
                    : completed(snapshot.beginResponse("snapshot-id")));
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).commit();
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).rollback();
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).start(any(), anyInt(), anyInt());
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).end(any(), anyInt());
            when(dqp.prepare(any())).thenAnswer(i -> {
                prepared.add(i.getArgument(0));
                return completed(XAResource.XA_OK);
            });
            when(dqp.commit(any(), anyBoolean())).thenAnswer(i -> {
                prepared.remove(i.getArgument(0)); return ResultsFuture.NULL_FUTURE;
            });
            when(dqp.rollback(any())).thenAnswer(i -> {
                prepared.remove(i.getArgument(0)); return ResultsFuture.NULL_FUTURE;
            });
            when(dqp.recover(anyInt())).thenAnswer(i -> completed(prepared.toArray(Xid[]::new)));
            when(dqp.executeRequest(anyLong(), any())).thenAnswer(i -> {
                ResultsMessage message = new ResultsMessage();
                message.setColumnNames(new String[]{"v"});
                message.setDataTypes(new String[]{"integer"});
                message.setResults(new List<?>[]{List.of(1)});
                message.setFirstRow(1);
                message.setLastRow(1);
                message.setFinalRow(1);
                return completed(message);
            });
            connection = new ConnectionImpl(server, properties, "jdbc:kubling:test");
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }
}
