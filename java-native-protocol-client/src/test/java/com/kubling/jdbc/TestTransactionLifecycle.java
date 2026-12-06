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
package com.kubling.jdbc;

import com.kubling.client.RequestMessage;
import com.kubling.client.ResultsMessage;
import com.kubling.client.TransactionCapabilities;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.xa.XATransactionException;
import com.kubling.client.xa.XidImpl;
import com.kubling.net.CommunicationException;
import com.kubling.net.KublingURL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import javax.sql.ConnectionEventListener;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.kubling.jdbc.TestTransactionIsolation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(20)
@SuppressWarnings("deprecation") // Exercise the existing statement-level execution property overrides.
public class TestTransactionLifecycle {
    @Test
    public void testManualModeBeforeBeginAndActiveLocalGuard() throws Exception {
        for (TransactionCapabilities descriptor : new TransactionCapabilities[]{null, supported()}) {
            try (Peer peer = new Peer(descriptor)) {
                peer.connection.setAutoCommit(false);
                peer.connection.setTransactionIsolation(4);
                assertFalse(peer.connection.isInLocalTxn());
                verifyNoInteractions(peer.dqp);
                try (var statement = peer.connection.createStatement()) {
                    statement.execute("select 1");
                }
                assertTrue(peer.connection.isInLocalTxn());
                assertDoesNotThrow(() -> peer.connection.setTransactionIsolation(4));
                assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(8));
                assertEquals(4, peer.connection.getTransactionIsolation());
                peer.connection.commit();
                assertFalse(peer.connection.isInLocalTxn());
                assertFalse(peer.connection.getAutoCommit());
                peer.connection.setTransactionIsolation(8);
                verify(peer.dqp).begin();
                verify(peer.dqp).commit();
                verify(peer.dqp, never()).rollback();
            }
        }
    }

    @Test
    public void testBeginMustCompleteBeforeSQL() throws Exception {
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            ResultsFuture<Void> begin = new ResultsFuture<>();
            doReturn(begin).when(peer.dqp).begin();
            peer.connection.setAutoCommit(false);
            ResultsFuture<Boolean> execution = statement.submitExecute("select 1", null);
            assertFalse(execution.isDone());
            assertFalse(peer.connection.isInLocalTxn());
            assertFalse(peer.connection.getAutoCommit());
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(8));
            assertDoesNotThrow(() -> peer.connection.setTransactionIsolation(2));
            assertThrows(SQLException.class, peer.connection::commit);
            verify(peer.dqp, never()).executeRequest(anyLong(), any());
            begin.getResultsReceiver().receiveResults(null);
            assertTrue(execution.get(1, TimeUnit.SECONDS));
            assertTrue(peer.connection.isInLocalTxn());
            ArgumentCaptor<RequestMessage> request = ArgumentCaptor.forClass(RequestMessage.class);
            verify(peer.dqp).executeRequest(anyLong(), request.capture());
            assertEquals(2, request.getValue().getTransactionIsolation());
        }
    }

    @Test
    public void testWaitingDrivesBeginAndQueryOIOFutures() throws Exception {
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            ReadDrivenFuture<Void> begin = new ReadDrivenFuture<>(null);
            ReadDrivenFuture<ResultsMessage> query = new ReadDrivenFuture<>(rows());
            doReturn(begin).when(peer.dqp).begin();
            when(peer.dqp.executeRequest(anyLong(), any())).thenReturn(query);
            peer.connection.setAutoCommit(false);
            ResultsFuture<Boolean> result = statement.submitExecute("select 1", null);
            assertFalse(result.isDone());
            assertTrue(result.get(2, TimeUnit.SECONDS));
            assertTrue(begin.reads > 0);
            assertTrue(query.reads > 0);
            assertTrue(statement.getResultSet().next());
            assertEquals(1, statement.getResultSet().getInt(1));
        }
    }

    @Test
    public void testFailedBeginNeverSendsSQLOrRestoresUnconfirmedState() throws Exception {
        for (boolean immediate : new boolean[]{false, true}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                ResultsFuture<Void> begin = new ResultsFuture<>();
                doReturn(begin).when(peer.dqp).begin();
                peer.connection.setTransactionIsolation(4);
                peer.connection.setAutoCommit(false);
                if (immediate) {
                    begin.getResultsReceiver().exceptionOccurred(new CommunicationException("begin failed"));
                    assertThrows(SQLException.class, () -> statement.execute("select 1"));
                } else {
                    ResultsFuture<Boolean> result = statement.submitExecute("select 1", null);
                    begin.getResultsReceiver().exceptionOccurred(new CommunicationException("begin failed"));
                    assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
                }
                assertFalse(peer.connection.isInLocalTxn());
                assertEquals(4, peer.connection.getTransactionIsolation());
                assertTrue(peer.connection.isClosed());
                assertFalse(peer.connection.isValid(0));
                assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(2));
                verify(peer.server).abort();
                verify(peer.dqp, never()).executeRequest(anyLong(), any());
            }
        }
    }

    @Test
    public void testFailedBeginDuringStartKeepsTemporarySelection() throws Exception {
        for (boolean synch : new boolean[]{true, false}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                ResultsFuture<Void> begin = new ResultsFuture<>();
                doReturn(begin).when(peer.dqp).begin();
                if (synch) {
                    begin.getResultsReceiver().exceptionOccurred(new CommunicationException("lost begin reply"));
                    assertThrows(SQLException.class,
                            () -> statement.execute("start transaction isolation level serializable"));
                } else {
                    var result = statement.submitExecute("start transaction isolation level serializable", null);
                    begin.getResultsReceiver().exceptionOccurred(new CommunicationException("lost begin reply"));
                    assertThrows(ExecutionException.class, result::get);
                }
                assertEquals(8, peer.connection.getTransactionIsolation());
                assertTrue(peer.connection.isClosed());
            }
        }
    }

    @Test
    public void testTemporaryCharacteristicsRestoreAfterConfirmedCommitOrRollback() throws Exception {
        for (String end : new String[]{"commit", "rollback", "abort"}) {
            for (String characteristic : new String[]{"isolation level serializable", "read only"}) {
                try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                    statement.execute("start transaction " + characteristic);
                    assertTrue(peer.connection.isInLocalTxn());
                    assertFalse(peer.connection.getAutoCommit());
                    assertEquals(characteristic.startsWith("isolation") ? 8 : 2,
                            peer.connection.getTransactionIsolation());
                    assertEquals(characteristic.equals("read only"), peer.connection.isReadOnly());
                    statement.execute(end);
                    assertFalse(peer.connection.isInLocalTxn());
                    assertTrue(peer.connection.getAutoCommit());
                    assertEquals(2, peer.connection.getTransactionIsolation());
                    assertFalse(peer.connection.isReadOnly());
                    peer.connection.setTransactionIsolation(4);
                }
            }
        }
    }

    @Test
    public void testJDBCFinalizationModesAndFreshBegin() throws Exception {
        for (String method : new String[]{"commit", "rollback", "setAutoCommit"}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                statement.execute("start transaction isolation level serializable");
                switch (method) {
                    case "commit" -> peer.connection.commit();
                    case "rollback" -> peer.connection.rollback();
                    default -> peer.connection.setAutoCommit(true);
                }
                assertFalse(peer.connection.isInLocalTxn());
                assertEquals(method.equals("setAutoCommit"), peer.connection.getAutoCommit());
                assertEquals(2, peer.connection.getTransactionIsolation());
                peer.connection.setTransactionIsolation(4);
                if (!method.equals("setAutoCommit")) {
                    statement.execute("select 1");
                    verify(peer.dqp, times(2)).begin();
                }
            }
        }
    }

    @Test
    public void testAsyncStartAndFinalizationOnlyMutateOnCompletion() throws Exception {
        for (boolean commit : new boolean[]{true, false}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                ResultsFuture<Void> begin = new ResultsFuture<>();
                ResultsFuture<Void> finish = new ResultsFuture<>();
                doReturn(begin).when(peer.dqp).begin();
                if (commit) {
                    doReturn(finish).when(peer.dqp).commit();
                } else {
                    doReturn(finish).when(peer.dqp).rollback();
                }
                var start = statement.submitExecute("start transaction isolation level serializable", null);
                assertFalse(start.isDone());
                assertFalse(peer.connection.isInLocalTxn());
                begin.getResultsReceiver().receiveResults(null);
                assertFalse(start.get(1, TimeUnit.SECONDS));
                assertTrue(peer.connection.isInLocalTxn());
                var end = statement.submitExecute(commit ? "commit" : "rollback", null);
                assertFalse(end.isDone());
                assertTrue(peer.connection.isInLocalTxn());
                assertFalse(peer.connection.getAutoCommit());
                assertEquals(8, peer.connection.getTransactionIsolation());
                assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(4));
                assertThrows(SQLException.class, () -> peer.connection.setAutoCommit(false));
                assertThrows(SQLException.class, peer.connection::rollback);
                finish.getResultsReceiver().receiveResults(null);
                assertFalse(end.get(1, TimeUnit.SECONDS));
                assertFalse(peer.connection.isInLocalTxn());
                assertTrue(peer.connection.getAutoCommit());
                assertEquals(2, peer.connection.getTransactionIsolation());
            }
        }
    }

    @Test
    public void testAsyncTransactionControlsDriveTheirOIOFuture() throws Exception {
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            ReadDrivenFuture<Void> begin = new ReadDrivenFuture<>(null);
            ReadDrivenFuture<Void> commit = new ReadDrivenFuture<>(null);
            doReturn(begin).when(peer.dqp).begin();
            doReturn(commit).when(peer.dqp).commit();
            assertFalse(statement.submitExecute("start transaction", null).get());
            assertTrue(peer.connection.isInLocalTxn());
            assertFalse(statement.submitExecute("commit", null).get());
            assertFalse(peer.connection.isInLocalTxn());
            assertTrue(peer.connection.getAutoCommit());
            assertTrue(begin.reads > 0 && commit.reads > 0);
        }
    }

    @Test
    public void testFailedFinalizationIsNotRestoredOrRetried() throws Exception {
        for (boolean commit : new boolean[]{true, false}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                statement.execute("start transaction isolation level serializable");
                ResultsFuture<Void> finish = new ResultsFuture<>();
                if (commit) {
                    doReturn(finish).when(peer.dqp).commit();
                } else {
                    doReturn(finish).when(peer.dqp).rollback();
                }
                var end = peer.connection.submitSetAutoCommitTrue(commit);
                finish.getResultsReceiver().exceptionOccurred(new CommunicationException("lost finish reply"));
                assertThrows(ExecutionException.class, end::get);
                assertTrue(peer.connection.isInLocalTxn());
                assertEquals(8, peer.connection.getTransactionIsolation());
                assertTrue(peer.connection.isClosed());
                assertThrows(SQLException.class, peer.connection::commit);
                assertThrows(SQLException.class, peer.connection::rollback);
                verify(peer.dqp, times(commit ? 1 : 0)).commit();
                verify(peer.dqp, times(commit ? 0 : 1)).rollback();
            }
        }
    }

    @Test
    public void testValidationFailureBeforeStartRestoresCharacteristics() throws Exception {
        try (Peer peer = new Peer(new TransactionCapabilities(true, Set.of(2), 2, "limited"));
             var statement = peer.connection.createStatement()) {
            assertThrows(SQLFeatureNotSupportedException.class,
                    () -> statement.execute("start transaction isolation level serializable"));
            assertEquals(2, peer.connection.getTransactionIsolation());
            assertFalse(peer.connection.isReadOnly());
            assertTrue(peer.connection.getAutoCommit());
            assertFalse(peer.connection.isInLocalTxn());
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testDisableLocalTxnIsLegacyOnly() throws Exception {
        Properties properties = new Properties();
        properties.setProperty(ExecutionProperties.DISABLE_LOCAL_TRANSACTIONS, "true");
        try (Peer legacy = new Peer(null, properties); var statement = legacy.connection.createStatement()) {
            legacy.connection.setAutoCommit(false);
            statement.execute("select 1");
            assertFalse(legacy.connection.isInLocalTxn());
            verify(legacy.dqp, never()).begin();
        }
        try (Peer peer = new Peer(supported(), properties); var statement = peer.connection.createStatement()) {
            assertThrows(SQLFeatureNotSupportedException.class, () -> peer.connection.setAutoCommit(false));
            assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("start transaction"));
            assertTrue(peer.connection.getAutoCommit());
            verifyNoInteractions(peer.dqp);
        }
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            peer.connection.setAutoCommit(false);
            peer.connection.setExecutionProperty(ExecutionProperties.DISABLE_LOCAL_TRANSACTIONS, "true");
            assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("select 1"));
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testAutoCommitTxnOffCannotWeakenNegotiatedRequests() throws Exception {
        for (boolean override : new boolean[]{false, true}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                if (override) {
                    statement.setExecutionProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, "OFF");
                } else {
                    peer.connection.setExecutionProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, "OFF");
                }
                assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("select 1"));
                verifyNoInteractions(peer.dqp);
                peer.connection.setAutoCommit(false);
                assertTrue(statement.execute("select 1"));
                assertTrue(peer.connection.isInLocalTxn());
                verify(peer.dqp).begin();
            }
        }
        try (Peer legacy = new Peer(null); var statement = legacy.connection.createStatement()) {
            statement.setExecutionProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, "OFF");
            assertTrue(statement.execute("select 1"));
            verify(legacy.dqp, never()).begin();
        }
    }

    @Test
    public void testNoTransactionsAllowsOrdinarySQLButRejectsForcedWrappingAndXA() throws Exception {
        try (Peer peer = new Peer(new TransactionCapabilities(false, Set.of(), 0, "none"));
             var statement = peer.connection.createStatement()) {
            assertTrue(statement.execute("select 1"));
            var request = ArgumentCaptor.forClass(RequestMessage.class);
            verify(peer.dqp).executeRequest(anyLong(), request.capture());
            assertEquals(0, request.getValue().getTransactionIsolation());
            statement.setExecutionProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, "ON");
            assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("select 1"));
            assertThrows(SQLFeatureNotSupportedException.class,
                    () -> peer.connection.startTransaction(xid(1), XAResource.TMNOFLAGS, 0));
            verify(peer.dqp, never()).begin();
            verify(peer.dqp, never()).start(any(), anyInt(), anyInt());
        }
    }

    @Test
    public void testNegotiatedEmbeddedImplicitReauthenticationIsBlocked() throws Exception {
        for (String option : new String[]{KublingURL.CONNECTION.AUTO_FAILOVER,
                KublingURL.CONNECTION.PASSTHROUGH_AUTHENTICATION}) {
            Properties properties = new Properties();
            properties.setProperty(option, "true");
            try (Peer peer = new Peer(supported(), properties); var statement = peer.connection.createStatement()) {
                when(peer.server.isLocal()).thenReturn(true);
                assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("select 1"));
                assertThrows(SQLFeatureNotSupportedException.class, () -> peer.connection.setAutoCommit(false));
                verifyNoInteractions(peer.dqp);
            }
        }
        Properties derived = new Properties();
        derived.put(LocalProfile.DQP_WORK_CONTEXT, new Object());
        try (Peer peer = new Peer(supported(), derived); var statement = peer.connection.createStatement()) {
            when(peer.server.isLocal()).thenReturn(true);
            assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("select 1"));
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testXaAssociationAndIsolationPinAcrossSuspendAndResume() throws Exception {
        try (Peer peer = new Peer(supported())) {
            XidImpl xid = xid(1);
            peer.connection.setTransactionIsolation(4);
            peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0);
            assertEquals(xid, peer.connection.getTransactionXid());
            assertFalse(peer.connection.getAutoCommit());
            assertDoesNotThrow(() -> peer.connection.setTransactionIsolation(4));
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(8));
            assertThrows(SQLException.class, peer.connection::commit);
            peer.connection.endTransaction(xid, XAResource.TMSUSPEND);
            assertNull(peer.connection.getTransactionXid());
            assertTrue(peer.connection.getAutoCommit());
            peer.connection.setTransactionIsolation(8);
            assertThrows(SQLException.class, () -> peer.connection.startTransaction(xid, XAResource.TMRESUME, 0));
            verify(peer.dqp, never()).start(xid, XAResource.TMRESUME, 0);
            peer.connection.setTransactionIsolation(4);
            peer.connection.startTransaction(xid, XAResource.TMRESUME, 0);
            peer.connection.endTransaction(xid, XAResource.TMSUCCESS);
            peer.connection.commitTransaction(xid, true);
            peer.connection.setTransactionIsolation(8);
            peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0);
            assertEquals(xid, peer.connection.getTransactionXid());
        }
    }

    @Test
    public void testXaReadOnlyVoteReleasesPinButPreparedBranchRetainsIt() throws Exception {
        for (int vote : new int[]{XAResource.XA_RDONLY, XAResource.XA_OK}) {
            try (Peer peer = new Peer(supported())) {
                XidImpl xid = xid(1);
                peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0);
                peer.connection.endTransaction(xid, XAResource.TMSUCCESS);
                when(peer.dqp.prepare(xid)).thenReturn(completed(vote));
                assertEquals(vote, peer.connection.prepareTransaction(xid));
                peer.connection.setTransactionIsolation(4);
                if (vote == XAResource.XA_OK) {
                    assertThrows(SQLException.class,
                            () -> peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0));
                    peer.connection.commitTransaction(xid, false);
                }
                peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0);
                assertEquals(4, peer.connection.getTransactionIsolation());
            }
        }
    }

    @Test
    public void testXaCompletingDifferentBranchDoesNotClearActiveAssociation() throws Exception {
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            XidImpl first = xid(1);
            XidImpl second = xid(2);
            peer.connection.startTransaction(first, XAResource.TMNOFLAGS, 0);
            peer.connection.endTransaction(first, XAResource.TMSUSPEND);
            peer.connection.startTransaction(second, XAResource.TMNOFLAGS, 0);
            peer.connection.rollbackTransaction(first);
            assertEquals(second, peer.connection.getTransactionXid());
            assertFalse(peer.connection.getAutoCommit());
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(4));
            statement.setExecutionProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, "OFF");
            assertTrue(statement.execute("select 1"));
            verify(peer.dqp, never()).begin();
        }
    }

    @Test
    public void testXaStateAndXidAreNotChangedBeforeStartOrEndCompletion() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Peer peer = new Peer(supported())) {
            XidImpl xid = xid(1);
            ResultsFuture<Void> start = new ResultsFuture<>();
            CountDownLatch sent = new CountDownLatch(1);
            doAnswer(invocation -> { sent.countDown(); return start; })
                    .when(peer.dqp).start(any(), anyInt(), anyInt());
            var starting = executor.submit(() -> {
                peer.connection.startTransaction(xid, XAResource.TMNOFLAGS, 0);
                return null;
            });
            assertTrue(sent.await(1, TimeUnit.SECONDS));
            assertNull(peer.connection.getTransactionXid());
            assertTrue(peer.connection.getAutoCommit());
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(4));
            start.getResultsReceiver().receiveResults(null);
            starting.get(1, TimeUnit.SECONDS);
            xid.getGlobalTransactionId()[0] = 9;
            XidImpl copy = peer.connection.getTransactionXid();
            assertEquals(xid(1), copy);
            copy.getBranchQualifier()[0] = 9;
            assertEquals(xid(1), peer.connection.getTransactionXid());
            ResultsFuture<Void> end = new ResultsFuture<>();
            CountDownLatch endingSent = new CountDownLatch(1);
            doAnswer(invocation -> { endingSent.countDown(); return end; })
                    .when(peer.dqp).end(any(), anyInt());
            var ending = executor.submit(() -> {
                peer.connection.endTransaction(xid(1), XAResource.TMSUSPEND);
                return null;
            });
            assertTrue(endingSent.await(1, TimeUnit.SECONDS));
            assertEquals(xid(1), peer.connection.getTransactionXid());
            assertFalse(peer.connection.getAutoCommit());
            end.getResultsReceiver().receiveResults(null);
            ending.get(1, TimeUnit.SECONDS);
            assertNull(peer.connection.getTransactionXid());
            assertTrue(peer.connection.getAutoCommit());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testXaConfirmedRollbackDiffersFromCommunicationFailure() throws Exception {
        for (boolean confirmed : new boolean[]{true, false}) {
            try (Peer peer = new Peer(supported())) {
                XidImpl xid = xid(1);
                XAConnectionImpl xa = new XAConnectionImpl(peer.connection);
                xa.start(xid, XAResource.TMNOFLAGS);
                xa.end(xid, XAResource.TMSUCCESS);
                ResultsFuture<Integer> prepare = new ResultsFuture<>();
                when(peer.dqp.prepare(xid)).thenReturn(prepare);
                Throwable cause = confirmed ? new XATransactionException(new XAException(XAException.XA_RBROLLBACK))
                        : new CommunicationException("lost prepare reply");
                prepare.getResultsReceiver().exceptionOccurred(cause);
                XAException error = assertThrows(XAException.class, () -> xa.prepare(xid));
                if (confirmed) {
                    assertEquals(XAException.XA_RBROLLBACK, error.errorCode);
                    assertFalse(peer.connection.isClosed());
                    peer.connection.setTransactionIsolation(4);
                    xa.start(xid, XAResource.TMNOFLAGS);
                    verify(peer.server, never()).abort();
                } else {
                    assertTrue(peer.connection.isClosed());
                    assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(4));
                    verify(peer.server).abort();
                }
            }
        }
    }

    @Test
    public void testInvalidXaPrepareVoteCannotLeaveUsableConnection() throws Exception {
        for (Integer vote : new Integer[]{null, 99}) {
            try (Peer peer = new Peer(supported())) {
                peer.connection.startTransaction(xid(1), XAResource.TMNOFLAGS, 0);
                peer.connection.endTransaction(xid(1), XAResource.TMSUCCESS);
                when(peer.dqp.prepare(any())).thenReturn(completed(vote));
                assertThrows(SQLException.class, () -> peer.connection.prepareTransaction(xid(1)));
                assertTrue(peer.connection.isClosed());
                verify(peer.server).abort();
            }
        }
    }

    @Test
    public void testCancelAndClosePendingBeginPreventLateSQL() throws Exception {
        for (String action : new String[]{"cancel", "statement-close", "connection-close", "timeout"}) {
            try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
                ResultsFuture<Void> begin = new ResultsFuture<>();
                doReturn(begin).when(peer.dqp).begin();
                peer.connection.setAutoCommit(false);
                var result = statement.submitExecute("select 1", null);
                switch (action) {
                    case "cancel" -> statement.cancel();
                    case "statement-close" -> statement.close();
                    case "connection-close" -> peer.connection.close();
                    default -> statement.timeoutOccurred();
                }
                assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
                begin.getResultsReceiver().receiveResults(null);
                assertFalse(peer.connection.isInLocalTxn());
                assertTrue(peer.connection.isClosed());
                assertDoesNotThrow(statement::close);
                verify(peer.dqp, never()).executeRequest(anyLong(), any());
                verify(peer.dqp, never()).closeRequest(anyLong());
                verify(peer.dqp, never()).cancelRequest(anyLong());
                verify(peer.server).abort();
            }
        }
    }

    @Test
    public void testCancelWhileBeginSendIsBlocked() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            CountDownLatch sending = new CountDownLatch(1);
            CountDownLatch aborted = new CountDownLatch(1);
            doAnswer(invocation -> { aborted.countDown(); return null; }).when(peer.server).abort();
            doAnswer(invocation -> {
                sending.countDown();
                assertTrue(aborted.await(2, TimeUnit.SECONDS));
                throw new XATransactionException(new CommunicationException("begin write aborted"));
            }).when(peer.dqp).begin();
            peer.connection.setAutoCommit(false);
            var execution = executor.submit(() -> assertThrows(SQLException.class, () -> statement.execute("select 1")));
            assertTrue(sending.await(1, TimeUnit.SECONDS));
            assertDoesNotThrow(statement::cancel);
            assertTrue(aborted.await(1, TimeUnit.SECONDS));
            assertNotNull(execution.get(1, TimeUnit.SECONDS));
            assertTrue(peer.connection.isClosed());
            verify(peer.dqp, never()).executeRequest(anyLong(), any());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testCloseDuringFinalizationCannotReviveStateOnLateSuccess() throws Exception {
        try (Peer peer = new Peer(supported()); var statement = peer.connection.createStatement()) {
            statement.execute("start transaction isolation level serializable");
            ResultsFuture<Void> commit = new ResultsFuture<>();
            doReturn(commit).when(peer.dqp).commit();
            var result = statement.submitExecute("commit", null);
            statement.close();
            assertThrows(ExecutionException.class, () -> result.get(1, TimeUnit.SECONDS));
            commit.getResultsReceiver().receiveResults(null);
            assertTrue(peer.connection.isInLocalTxn());
            assertEquals(8, peer.connection.getTransactionIsolation());
            assertTrue(peer.connection.isClosed());
        }
    }

    @Test
    public void testCallerTimeoutDoesNotPretendTransactionCompleted() throws Exception {
        try (Peer peer = new Peer(supported())) {
            peer.connection.startLocalTransaction();
            ResultsFuture<Void> commit = new ResultsFuture<>();
            doReturn(commit).when(peer.dqp).commit();
            var result = peer.connection.submitSetAutoCommitTrue(true);
            assertThrows(TimeoutException.class, () -> result.get(1, TimeUnit.MILLISECONDS));
            assertFalse(result.isDone());
            assertTrue(peer.connection.isInLocalTxn());
            assertFalse(peer.connection.getAutoCommit());
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(4));
            commit.getResultsReceiver().receiveResults(null);
            result.get(1, TimeUnit.SECONDS);
            assertFalse(peer.connection.isInLocalTxn());
            assertTrue(peer.connection.getAutoCommit());
        }
    }

    @Test
    public void testPoolRejectsUncertainAndDetachedXaConnections() throws Exception {
        for (boolean prepared : new boolean[]{false, true}) {
            try (Peer peer = new Peer(supported())) {
                XAConnectionImpl pool = new XAConnectionImpl(peer.connection);
                ConnectionEventListener events = mock(ConnectionEventListener.class);
                pool.addConnectionEventListener(events);
                Connection logical = pool.getConnection();
                if (prepared) {
                    pool.start(xid(1), XAResource.TMNOFLAGS);
                    pool.end(xid(1), XAResource.TMSUCCESS);
                    pool.prepare(xid(1));
                } else {
                    peer.connection.startLocalTransaction();
                    ResultsFuture<Void> rollback = new ResultsFuture<>();
                    rollback.getResultsReceiver().exceptionOccurred(new CommunicationException("rollback lost"));
                    doReturn(rollback).when(peer.dqp).rollback();
                }
                assertThrows(SQLException.class, logical::close);
                verify(events).connectionErrorOccurred(any());
                verify(events, never()).connectionClosed(any());
                assertTrue(peer.connection.isClosed());
                assertThrows(SQLException.class, pool::getConnection);
                verify(peer.server).abort();
                if (prepared) {
                    verify(peer.dqp, never()).rollback(any());
                    verify(peer.dqp, never()).rollback();
                }
                pool.close();
                verify(peer.server).close();
            }
        }
    }

    @Test
    public void testReauthenticationCannotRunDuringTransactionsOrPendingCompletion() throws Exception {
        try (Peer peer = new Peer(supported())) {
            peer.connection.startLocalTransaction();
            assertThrows(SQLException.class, () -> peer.connection.changeUser("new-user", "password"));
            ResultsFuture<Void> rollback = new ResultsFuture<>();
            doReturn(rollback).when(peer.dqp).rollback();
            var result = peer.connection.submitSetAutoCommitTrue(false);
            assertThrows(SQLException.class, () -> peer.connection.changeUser("new-user", "password"));
            rollback.getResultsReceiver().receiveResults(null);
            result.get();
            peer.connection.startTransaction(xid(1), XAResource.TMNOFLAGS, 0);
            peer.connection.endTransaction(xid(1), XAResource.TMSUSPEND);
            assertThrows(SQLException.class, () -> peer.connection.changeUser("new-user", "password"));
            verify(peer.server, never()).authenticate();
        }
    }

    @Test
    public void testPoolIsNotifiedWhenTransactionFailureHasNoTransportExceptionCause() throws Exception {
        try (Peer peer = new Peer(supported())) {
            XAConnectionImpl pool = new XAConnectionImpl(peer.connection);
            ConnectionEventListener events = mock(ConnectionEventListener.class);
            pool.addConnectionEventListener(events);
            Connection logical = pool.getConnection();
            peer.connection.startLocalTransaction();
            doThrow(new XATransactionException(new Exception("unconfirmed commit"))).when(peer.dqp).commit();
            assertThrows(SQLException.class, logical::commit);
            verify(events).connectionErrorOccurred(any());
            verify(events, never()).connectionClosed(any());
            assertTrue(peer.connection.isClosed());
            assertThrows(SQLException.class, pool::getConnection);
        }
    }

    @Test
    public void testCloseDuringAuthenticationCannotInstallNewCapabilities() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Peer peer = new Peer(null)) {
            CountDownLatch authenticating = new CountDownLatch(1);
            CountDownLatch authenticated = new CountDownLatch(1);
            doAnswer(invocation -> {
                authenticating.countDown();
                assertTrue(authenticated.await(2, TimeUnit.SECONDS));
                return null;
            }).when(peer.server).authenticate();
            var change = executor.submit(() -> assertThrows(SQLException.class,
                    () -> peer.connection.changeUser("new-user", "password")));
            assertTrue(authenticating.await(1, TimeUnit.SECONDS));
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(4));
            peer.connection.close();
            peer.capabilities.set(java.util.Optional.of(supported()));
            authenticated.countDown();
            assertNotNull(change.get(1, TimeUnit.SECONDS));
            assertTrue(peer.connection.isClosed());
            assertTrue(peer.connection.getTransactionCapabilities().isEmpty());
            verify(peer.server).abort();
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static XidImpl xid(int id) {
        return new XidImpl(42, new byte[]{(byte) id}, new byte[]{1});
    }

    private static ResultsMessage rows() {
        ResultsMessage result = new ResultsMessage(List.of(List.of(1)), new String[]{"v"}, new String[]{"integer"});
        result.setFirstRow(1);
        result.setLastRow(1);
        result.setFinalRow(1);
        return result;
    }

    /** Like native OIO: completion happens only when get() supplies the reader thread. */
    private static final class ReadDrivenFuture<T> extends ResultsFuture<T> {
        private final T value;
        private int reads;

        ReadDrivenFuture(T value) {
            this.value = value;
        }

        private void read() {
            if (!isDone()) {
                reads++;
                getResultsReceiver().receiveResults(value);
            }
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            read();
            return super.get();
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            read();
            return super.get(timeout, unit);
        }
    }
}
