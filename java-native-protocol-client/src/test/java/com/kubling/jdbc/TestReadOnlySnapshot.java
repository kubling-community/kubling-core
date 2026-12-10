/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.jdbc;

import com.kubling.client.DQP;
import com.kubling.client.ReadOnlySnapshotCapabilities;
import com.kubling.client.ResultsMessage;
import com.kubling.client.TransactionCapabilities;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.xa.XidImpl;
import com.kubling.core.AuthorizationDeniedException;
import com.kubling.net.CommunicationException;
import com.kubling.net.ServerConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import javax.sql.ConnectionEventListener;
import javax.transaction.xa.XAResource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.kubling.client.ReadOnlySnapshotCapabilities.*;
import static com.kubling.jdbc.TestTransactionIsolation.completed;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Client protocol/lifecycle tests with a simulated RM. No physical snapshot guarantee is certified here. */
@Timeout(15)
public class TestReadOnlySnapshot {
    @Test
    public void testDriverNormalizesOptionAndExposesChoices() throws Exception {
        Properties properties = new Properties();
        properties.setProperty("READONLYSNAPSHOT", REQUIRED);
        KublingDriver.parseURL("jdbc:kubling:test@mm://127.0.0.1:31000;readOnlySnapshot=off", properties);
        assertEquals(REQUIRED, properties.getProperty(PROPERTY));
        assertTrue(isRequired(properties));
        var choices = java.util.Arrays.stream(new KublingDriver().getPropertyInfo(
                "jdbc:kubling:test@mm://127.0.0.1:31000", new Properties()))
                .filter(property -> PROPERTY.equals(property.name)).findFirst().orElseThrow();
        assertArrayEquals(new String[]{OFF, REQUIRED}, choices.choices);
        assertEquals(REQUIRED, new JDBCURL("jdbc:kubling:test@mm://127.0.0.1:31000;READONLYSNAPSHOT=required")
                .getProperties().getProperty(PROPERTY));
    }

    @Test
    public void testNoOptInPreservesOrdinaryAutocommitAndIsolationMetadata() throws Exception {
        for (ReadOnlySnapshotCapabilities descriptor : new ReadOnlySnapshotCapabilities[]{null,
                new ReadOnlySnapshotCapabilities(true, NONE, "policy:1")}) {
            try (Peer peer = new Peer(descriptor, new Properties())) {
                assertTrue(peer.connection.getAutoCommit());
                assertFalse(peer.connection.isReadOnly());
                assertFalse(peer.connection.getMetaData().supportsTransactionIsolationLevel(8));
                assertTrue(peer.connection.createStatement().execute("select 1"));
                verify(peer.dqp, never()).begin();
                assertTrue(peer.connection.getReadOnlySnapshotId().isEmpty());
            }
        }
    }

    @Test
    public void testUnsupportedAndInvalidRequiredConfigurationsCannotExecuteApplicationQueries() throws Exception {
        for (ReadOnlySnapshotCapabilities descriptor : new ReadOnlySnapshotCapabilities[]{null,
                new ReadOnlySnapshotCapabilities(false, NONE, "policy:1"),
                new ReadOnlySnapshotCapabilities(true, NONE, "policy:1")}) {
            try (Peer peer = new Peer(descriptor, required())) {
                assertState("0A000", peer.connection::createStatement);
                assertFalse(peer.connection.isValid(0));
                verify(peer.dqp, never()).begin();
                verify(peer.dqp, never()).executeRequest(anyLong(), any());
            }
        }
        Properties invalid = required();
        invalid.setProperty(PROPERTY, "optional");
        try (Peer peer = new Peer(null, invalid)) {
            assertState("HY024", peer.connection::createStatement);
            verifyNoInteractions(peer.dqp);
        }
        try (Peer peer = new Peer(accepted(), new Properties())) {
            assertState("08S01", peer.connection::createStatement);
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testRequiredSnapshotHasIndependentManualLifecycle() throws Exception {
        try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
            assertTrue(peer.connection.getTransactionCapabilities().isEmpty());
            assertTrue(peer.connection.getReadOnlySnapshotCapabilities().orElseThrow().isAccepted());
            assertTrue(peer.connection.isReadOnly());
            assertFalse(peer.connection.getMetaData().supportsTransactionIsolationLevel(8));
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, peer.connection.getTransactionIsolation());
            assertState("25000", () -> statement.execute("select first_table"));
            verify(peer.dqp, never()).begin();
            verify(peer.dqp, never()).executeRequest(anyLong(), any());
            peer.connection.setAutoCommit(false);
            assertTrue(statement.execute("select first_table"));
            assertEquals("snapshot:1", peer.connection.getReadOnlySnapshotId().orElseThrow());
            assertTrue(statement.execute("select previously_unread_table"));
            assertEquals("snapshot:1", peer.connection.getReadOnlySnapshotId().orElseThrow());
            verify(peer.dqp).begin();
            peer.connection.commit();
            assertTrue(peer.connection.getReadOnlySnapshotId().isEmpty());
            assertFalse(peer.connection.getAutoCommit());
            statement.execute("select first_table");
            assertEquals("snapshot:2", peer.connection.getReadOnlySnapshotId().orElseThrow());
            peer.connection.rollback();
            assertTrue(peer.connection.getReadOnlySnapshotId().isEmpty());
            statement.execute("select first_table");
            peer.connection.setAutoCommit(true);
            assertTrue(peer.connection.getReadOnlySnapshotId().isEmpty());
            assertState("25000", () -> statement.execute("select first_table"));
            assertTrue(peer.connection.getReadOnlySnapshotCapabilities().orElseThrow().isAccepted());
            assertFalse(peer.connection.getMetaData().supportsTransactionIsolationLevel(8));
            verify(peer.dqp, times(3)).begin();
            verify(peer.dqp, times(2)).commit();
            verify(peer.dqp).rollback();
        }
    }

    @Test
    public void testBeginMustConfirmSnapshotBeforeApplicationDispatch() throws Exception {
        try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
            ResultsFuture<Object> begin = new ResultsFuture<>();
            doReturn(begin).when(peer.dqp).begin();
            peer.connection.setAutoCommit(false);
            ResultsFuture<Boolean> execution = statement.submitExecute("select 1", null);
            assertFalse(execution.isDone());
            assertTrue(peer.connection.getReadOnlySnapshotId().isEmpty());
            verify(peer.dqp, never()).executeRequest(anyLong(), any());
            begin.getResultsReceiver().receiveResults(accepted().beginResponse("snapshot:confirmed"));
            assertTrue(execution.get(1, TimeUnit.SECONDS));
            assertEquals("snapshot:confirmed", peer.connection.getReadOnlySnapshotId().orElseThrow());
            verify(peer.dqp).executeRequest(anyLong(), any());
        }
    }

    @Test
    public void testUnconfirmedAndChangedBeginResponsesNeverFallBackToOrdinaryTransaction() throws Exception {
        List<Object> responses = new ArrayList<>();
        responses.add(null);
        responses.add("ordinary success");
        responses.add(new ReadOnlySnapshotCapabilities(true, LOCAL_READ_ONLY, "changed").beginResponse("id"));
        var noId = accepted().beginResponse("id");
        noId.remove(SNAPSHOT_ID);
        responses.add(noId);
        for (Object response : responses) {
            try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
                doReturn(completed(response)).when(peer.dqp).begin();
                peer.connection.setAutoCommit(false);
                assertState("08S01", () -> statement.execute("select 1"));
                assertTrue(peer.connection.isClosed());
                verify(peer.server).abort();
                verify(peer.dqp, never()).executeRequest(anyLong(), any());
            }
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testConnectionAndStatementPropertiesCannotSilentlyDisableRequiredMode() throws Exception {
        Properties properties = required();
        try (Peer peer = new Peer(accepted(), properties); var statement = peer.connection.createStatement()) {
            properties.setProperty(PROPERTY, OFF);
            statement.setExecutionProperty(PROPERTY, OFF);
            assertState("25006", () -> peer.connection.setReadOnly(false));
            assertState("25000", () -> statement.execute("select 1"));
            peer.connection.setAutoCommit(false);
            assertTrue(statement.execute("select 1"));
            assertTrue(peer.connection.getReadOnlySnapshotId().isPresent());
        }
    }

    @Test
    public void testLocalTransactionBypassAndXaAreNotSupported() throws Exception {
        Properties properties = required();
        properties.setProperty(ExecutionProperties.DISABLE_LOCAL_TRANSACTIONS, "true");
        try (Peer peer = new Peer(accepted(), properties); var statement = peer.connection.createStatement()) {
            assertState("0A000", () -> peer.connection.setAutoCommit(false));
            assertState("25000", () -> statement.execute("select 1"));
            verify(peer.dqp, never()).begin();
            verify(peer.dqp, never()).executeRequest(anyLong(), any());
        }
        try (Peer peer = new Peer(accepted(), required())) {
            XidImpl xid = new XidImpl(1, new byte[]{1}, new byte[]{1});
            assertState("0A000", () -> peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0));
            assertState("0A000", () -> peer.connection.recoverTransaction(XAResource.TMSTARTRSCAN));
            verify(peer.dqp, never()).start(any(), anyInt(), anyInt());
            verify(peer.dqp, never()).recover(anyInt());
        }
    }

    @Test
    public void testServerEnforcesReadOnlyAndAuthorizationClassificationIsPreserved() throws Exception {
        try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
            peer.connection.setAutoCommit(false);
            ResultsMessage denied = rows();
            denied.setException(new AuthorizationDeniedException("read-only policy rejected this write"));
            when(peer.dqp.executeRequest(anyLong(), any())).thenReturn(completed(denied));
            assertState("42501", () -> statement.execute("update server_must_reject set value=1"));
            verify(peer.dqp).executeRequest(anyLong(), argThat(request ->
                    request.getCommandString().startsWith("update server_must_reject")));
            assertFalse(peer.connection.isClosed());
            assertEquals("snapshot:1", peer.connection.getReadOnlySnapshotId().orElseThrow());
        }
    }

    @Test
    public void testPoolReuseRollsBackSnapshotAndRetainsRequiredMode() throws Exception {
        try (Peer peer = new Peer(accepted(), required())) {
            XAConnectionImpl pool = new XAConnectionImpl(peer.connection);
            ConnectionEventListener events = mock(ConnectionEventListener.class);
            pool.addConnectionEventListener(events);
            Connection first = pool.getConnection();
            first.setAutoCommit(false);
            first.createStatement().execute("select 1");
            assertTrue(first.unwrap(KublingConnection.class).getReadOnlySnapshotId().isPresent());
            first.close();
            verify(peer.dqp).rollback();
            verify(events).connectionClosed(any());
            verify(events, never()).connectionErrorOccurred(any());
            assertTrue(peer.connection.getReadOnlySnapshotId().isEmpty());
            Connection next = pool.getConnection();
            assertState("25000", () -> next.createStatement().execute("select 1"));
            next.setAutoCommit(false);
            next.createStatement().execute("select 1");
            assertEquals("snapshot:2", peer.connection.getReadOnlySnapshotId().orElseThrow());
            assertEquals(accepted(), peer.connection.getReadOnlySnapshotCapabilities().orElseThrow());
            next.close();
            pool.close();
            verify(peer.server, never()).abort();
        }
    }

    @Test
    public void testPhysicalCloseReleasesSessionWithoutCommitOrXaWork() throws Exception {
        try (Peer peer = new Peer(accepted(), required())) {
            peer.connection.setAutoCommit(false);
            peer.connection.createStatement().execute("select 1");
            peer.connection.close();
            assertTrue(peer.connection.isClosed());
            verify(peer.server).close();
            verify(peer.dqp, never()).commit();
            verify(peer.dqp, never()).commit(any(), anyBoolean());
            verify(peer.server, never()).abort();
        }
    }

    @Test
    public void testChangedSessionMissingDescriptorAndChangedRevisionInvalidateConnection() throws Exception {
        for (String change : new String[]{"session", "missing", "revision"}) {
            try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
                peer.connection.setAutoCommit(false);
                statement.execute("select 1");
                switch (change) {
                    case "session" -> peer.logon.set(logon(accepted(), 2));
                    case "missing" -> peer.logon.set(logon(null, 1));
                    default -> peer.logon.get().addProperty(REVISION, "changed");
                }
                assertState("08S01", () -> statement.execute("select next_table"));
                assertTrue(peer.connection.isClosed());
                verify(peer.dqp).executeRequest(anyLong(), any());
                verify(peer.dqp).begin();
                verify(peer.server).abort();
            }
        }
    }

    @Test
    public void testIdleReauthenticationRequiresSameRevisionAndNoActiveSnapshot() throws Exception {
        try (Peer peer = new Peer(accepted(), required())) {
            doAnswer(invocation -> { peer.logon.set(logon(accepted(), 2)); return null; })
                    .when(peer.server).authenticate();
            peer.connection.changeUser("new-user", "password");
            peer.connection.setAutoCommit(false);
            peer.connection.createStatement().execute("select 1");
            assertState("25000", () -> peer.connection.changeUser("third-user", "password"));
            peer.connection.rollback();
            doAnswer(invocation -> { peer.logon.get().addProperty(REVISION, "changed"); return null; })
                    .when(peer.server).authenticate();
            assertState("08S01", () -> peer.connection.changeUser("third-user", "password"));
            verify(peer.server).abort();
        }
    }

    @Test
    public void testExternalTransactionHintsCannotBypassSnapshotAcknowledgement() throws Exception {
        for (boolean active : new boolean[]{false, true}) {
            try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
                peer.connection.setAutoCommit(false);
                if (active) {
                    statement.execute("select first_table");
                }
                peer.connection.setInLocalTxn(!active);
                assertState("08S01", () -> statement.execute("select next_table"));
                verify(peer.dqp, times(active ? 1 : 0)).executeRequest(anyLong(), any());
                verify(peer.server).abort();
            }
        }
    }

    @Test
    public void testCommunicationFailureCannotKeepSnapshotUsable() throws Exception {
        try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
            peer.connection.setAutoCommit(false);
            ResultsFuture<ResultsMessage> failed = new ResultsFuture<>();
            failed.getResultsReceiver().exceptionOccurred(new CommunicationException("lost snapshot session"));
            when(peer.dqp.executeRequest(anyLong(), any())).thenReturn(failed);
            assertState("08S01", () -> statement.execute("select 1"));
            assertTrue(peer.connection.isClosed());
            verify(peer.server).abort();
            assertState("08S01", () -> peer.connection.createStatement().execute("select next_table"));
        }
    }

    @Test
    public void testCancelAndTimeoutInvalidateActiveSnapshotAndNotifyPool() throws Exception {
        for (boolean timeout : new boolean[]{false, true}) {
            try (Peer peer = new Peer(accepted(), required())) {
                XAConnectionImpl pool = new XAConnectionImpl(peer.connection);
                ConnectionEventListener events = mock(ConnectionEventListener.class);
                pool.addConnectionEventListener(events);
                Connection logical = pool.getConnection();
                logical.setAutoCommit(false);
                StatementImpl statement = (StatementImpl) logical.createStatement();
                ResultsFuture<ResultsMessage> query = new ResultsFuture<>();
                when(peer.dqp.executeRequest(anyLong(), any())).thenReturn(query);
                doAnswer(invocation -> {
                    query.getResultsReceiver().exceptionOccurred(new CommunicationException("transport aborted"));
                    return null;
                }).when(peer.server).abort();
                ResultsFuture<Boolean> result = statement.submitExecute("select 1", null);
                if (timeout) {
                    statement.timeoutOccurred();
                } else {
                    statement.cancel();
                }
                assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
                assertTrue(peer.connection.isClosed());
                assertState("08S01", logical::close);
                verify(events).connectionErrorOccurred(any());
                verify(events, never()).connectionClosed(any());
                verify(peer.dqp, never()).cancelRequest(anyLong());
                verify(peer.dqp, never()).closeRequest(anyLong());
                verify(peer.server).abort();
                pool.close();
            }
        }
    }

    @Test
    public void testQueryTimeoutRetainsTimeoutSqlState() throws Exception {
        try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
            peer.connection.setAutoCommit(false);
            ResultsFuture<ResultsMessage> query = new ResultsFuture<>();
            when(peer.dqp.executeRequest(anyLong(), any())).thenReturn(query);
            doAnswer(invocation -> {
                query.getResultsReceiver().exceptionOccurred(new CommunicationException("transport aborted"));
                return null;
            }).when(peer.server).abort();
            statement.setQueryTimeout(1);
            assertState("HYT00", () -> statement.execute("select 1"));
            assertTrue(peer.connection.isClosed());
            verify(peer.server).abort();
        }
    }

    @Test
    public void testCancelDuringBeginRejectsLateAcknowledgement() throws Exception {
        try (Peer peer = new Peer(accepted(), required()); var statement = peer.connection.createStatement()) {
            ResultsFuture<Object> begin = new ResultsFuture<>();
            doReturn(begin).when(peer.dqp).begin();
            peer.connection.setAutoCommit(false);
            ResultsFuture<Boolean> result = statement.submitExecute("select 1", null);
            statement.cancel();
            begin.getResultsReceiver().receiveResults(accepted().beginResponse("too-late"));
            assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
            assertTrue(peer.connection.isClosed());
            verify(peer.server).abort();
            verify(peer.dqp, never()).executeRequest(anyLong(), any());
        }
    }

    private static void assertState(String state, Executable operation) {
        assertEquals(state, assertThrows(SQLException.class, operation).getSQLState());
    }

    private static Properties required() {
        Properties result = new Properties();
        result.setProperty(PROPERTY, REQUIRED);
        return result;
    }

    private static ReadOnlySnapshotCapabilities accepted() {
        return new ReadOnlySnapshotCapabilities(true, LOCAL_READ_ONLY, "policy:1");
    }

    private static LogonResult logon(ReadOnlySnapshotCapabilities capabilities, long session) {
        LogonResult result = new LogonResult(new SessionToken(session, "user"), "vdb", "cluster");
        if (capabilities != null) {
            capabilities.writeTo(result);
        }
        return result;
    }

    private static ResultsMessage rows() {
        ResultsMessage result = new ResultsMessage(List.of(List.of(1)), new String[]{"v"}, new String[]{"integer"});
        result.setFirstRow(1);
        result.setLastRow(1);
        result.setFinalRow(1);
        return result;
    }

    private static final class Peer implements AutoCloseable {
        private final ServerConnection server = mock(ServerConnection.class);
        private final DQP dqp = mock(DQP.class);
        private final AtomicReference<LogonResult> logon;
        private final ConnectionImpl connection;

        private Peer(ReadOnlySnapshotCapabilities descriptor, Properties properties) throws Exception {
            logon = new AtomicReference<>(logon(descriptor, 1));
            when(server.getLogonResult()).thenAnswer(invocation -> logon.get());
            when(server.getReadOnlySnapshotCapabilities()).thenAnswer(invocation -> parse(logon.get()));
            when(server.getTransactionCapabilities()).thenReturn(Optional.<TransactionCapabilities>empty());
            when(server.getService(DQP.class)).thenReturn(dqp);
            when(server.isOpen(anyLong())).thenReturn(true);
            AtomicInteger begins = new AtomicInteger();
            when(dqp.begin()).thenAnswer(invocation -> descriptor != null && descriptor.isAccepted()
                    ? completed(descriptor.beginResponse("snapshot:" + begins.incrementAndGet()))
                    : ResultsFuture.NULL_FUTURE);
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).commit();
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).rollback();
            when(dqp.executeRequest(anyLong(), any())).thenAnswer(invocation -> completed(rows()));
            connection = new ConnectionImpl(server, properties, "jdbc:kubling:test");
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }
}
