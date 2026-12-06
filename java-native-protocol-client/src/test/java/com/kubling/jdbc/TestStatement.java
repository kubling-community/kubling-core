/*
 * Copyright Red Hat, Inc. and/or its affiliates
 * and other contributors as indicated by the @author tags and
 * the COPYRIGHT.txt file distributed with this work.
 *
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

/*
 * This file was modified as part of the Kubling project.
 */

package com.kubling.jdbc;

import com.kubling.client.DQP;
import com.kubling.client.RequestMessage;
import com.kubling.client.ResultsMessage;
import com.kubling.client.SourceWarning;
import com.kubling.client.util.ExceptionUtil;
import com.kubling.client.util.ResultsFuture;
import com.kubling.core.ExecutionDiagnosticException;
import com.kubling.core.KublingComponentException;
import com.kubling.core.util.UnitTestUtil;
import com.kubling.net.ServerConnection;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.sql.*;
import java.util.List;
import java.util.Properties;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;

import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("nls")
public class TestStatement {

    @Test
    public void testBatchExecution() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.getConnectionProps()).thenReturn(new Properties());
        DQP dqp = Mockito.mock(DQP.class);
        ResultsFuture<ResultsMessage> results = new ResultsFuture<>();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), Mockito.any())).thenReturn(results);
        ResultsMessage rm = new ResultsMessage();
        rm.setResults(new List<?>[]{List.of(1), List.of(2)});
        rm.setUpdateResult(true);
        results.getResultsReceiver().receiveResults(rm);
        Mockito.when(conn.getDQP()).thenReturn(dqp);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        statement.clearBatch(); //previously caused npe
        statement.addBatch("delete from table");
        statement.addBatch("delete from table1");
        assertArrayEquals(new int[]{1, 2}, statement.executeBatch());
    }

    @Test
    public void testWarnings() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.getConnectionProps()).thenReturn(new Properties());
        DQP dqp = Mockito.mock(DQP.class);
        ResultsFuture<ResultsMessage> results = new ResultsFuture<>();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), Mockito.any())).thenReturn(results);
        ResultsMessage rm = new ResultsMessage();
        rm.setResults(new List<?>[]{List.of(1)});
        rm.setWarnings(List.of(new Throwable()));
        rm.setColumnNames(new String[]{"expr1"});
        rm.setDataTypes(new String[]{"string"});
        results.getResultsReceiver().receiveResults(rm);
        Mockito.when(conn.getDQP()).thenReturn(dqp);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY) {
            @Override
            protected TimeZone getServerTimeZone() {
                return null;
            }
        };
        statement.execute("select 'a'");
        assertNotNull(statement.getResultSet());
        SQLWarning warning = statement.getWarnings();
        assertNotNull(warning);
        assertNull(warning.getNextWarning());
    }

    @Test
    public void testStructuredWarningsThroughStatement() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.getConnectionProps()).thenReturn(new Properties());
        DQP dqp = Mockito.mock(DQP.class);
        ResultsFuture<ResultsMessage> results = new ResultsFuture<>();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), Mockito.any())).thenReturn(results);
        Mockito.when(conn.getDQP()).thenReturn(dqp);

        ResultsMessage message = new ResultsMessage();
        message.setResults(new List<?>[]{List.of(1)});
        message.setColumnNames(new String[]{"expr1"});
        message.setDataTypes(new String[]{"integer"});
        message.setFirstRow(1);
        message.setLastRow(1);
        message.setFinalRow(1);
        message.setWarnings(List.<Throwable>of(
                new SourceWarning("model-1", "connector-1",
                        new ExecutionDiagnosticException(
                                "SLOW_TARGET", "target was slow", "target-1", false), false),
                new SourceWarning("model-2", "connector-2",
                        new ExecutionDiagnosticException(
                                "SOURCE_UNAVAILABLE", "target failed", "target-2", true), true),
                new SourceWarning("model-3", "connector-3", new Exception("legacy source warning"), false),
                new Exception("plain legacy warning")));
        results.getResultsReceiver().receiveResults(UnitTestUtil.helpSerialize(message));

        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY) {
            @Override
            protected TimeZone getServerTimeZone() {
                return null;
            }
        };
        assertTrue(statement.execute("select 1"));

        KublingSQLWarning general = assertInstanceOf(KublingSQLWarning.class, statement.getWarnings());
        assertEquals("connector-1", general.getSourceName());
        assertEquals("model-1", general.getModelName());
        assertNull(general.getSQLState());
        assertEquals(0, general.getErrorCode());
        ExecutionDiagnosticException generalCause =
                assertInstanceOf(ExecutionDiagnosticException.class, general.getCause());
        assertEquals("SLOW_TARGET", generalCause.getCode());
        assertEquals("target was slow", generalCause.getMessage());
        assertEquals("target-1", generalCause.getTarget());
        assertFalse(generalCause.isRetryable());

        PartialResultsWarning partial =
                assertInstanceOf(PartialResultsWarning.class, general.getNextWarning());
        assertNull(partial.getSQLState());
        assertEquals(0, partial.getErrorCode());
        assertEquals(1, partial.getFailedConnectors().size());
        SQLException connectorFailure = partial.getConnectorException("connector-2");
        assertNotNull(connectorFailure);
        assertNotEquals("SOURCE_UNAVAILABLE", connectorFailure.getSQLState());
        assertEquals(0, connectorFailure.getErrorCode());
        SourceWarning partialSource = assertInstanceOf(SourceWarning.class, connectorFailure.getCause());
        assertEquals("model-2", partialSource.getModelName());
        assertEquals("connector-2", partialSource.getConnectorBindingName());
        assertTrue(partialSource.isPartialResultsError());
        ExecutionDiagnosticException partialCause =
                assertInstanceOf(ExecutionDiagnosticException.class, partialSource.getCause());
        assertEquals("SOURCE_UNAVAILABLE", partialCause.getCode());
        assertEquals("target failed", partialCause.getMessage());
        assertEquals("target-2", partialCause.getTarget());
        assertTrue(partialCause.isRetryable());

        KublingSQLWarning legacySource =
                assertInstanceOf(KublingSQLWarning.class, partial.getNextWarning());
        assertEquals("connector-3", legacySource.getSourceName());
        assertEquals("model-3", legacySource.getModelName());
        assertEquals("legacy source warning", legacySource.getCause().getMessage());

        KublingSQLWarning plain =
                assertInstanceOf(KublingSQLWarning.class, legacySource.getNextWarning());
        assertEquals("plain legacy warning", plain.getCause().getMessage());
        assertNull(plain.getNextWarning());
    }

    @Test
    public void testSanitizedWarningRolesAndLegacySQLState() {
        SourceWarning ordinary = new SourceWarning(
                "model-3", "connector-3", new Exception("internal detail"), false);
        SourceWarning sanitizedOrdinary =
                assertInstanceOf(SourceWarning.class, ExceptionUtil.sanitize(ordinary, false));
        KublingSQLWarning general =
                assertInstanceOf(KublingSQLWarning.class, WarningUtil.createWarning(sanitizedOrdinary));
        assertEquals("model-3", general.getModelName());
        assertEquals("connector-3", general.getSourceName());
        assertNull(general.getSQLState());

        SourceWarning partial = new SourceWarning(
                "model-2", "connector-2",
                new ExecutionDiagnosticException(
                        "SOURCE_UNAVAILABLE", "client-safe message", "target-2", true), true);
        SourceWarning sanitizedPartial =
                assertInstanceOf(SourceWarning.class, ExceptionUtil.sanitize(partial, false));
        PartialResultsWarning partialWarning =
                assertInstanceOf(PartialResultsWarning.class, WarningUtil.createWarning(sanitizedPartial));
        SourceWarning source = assertInstanceOf(SourceWarning.class,
                partialWarning.getConnectorException("connector-2").getCause());
        assertTrue(source.isPartialResultsError());
        assertEquals("model-2", source.getModelName());
        ExecutionDiagnosticException diagnostic =
                assertInstanceOf(ExecutionDiagnosticException.class, source.getCause());
        assertEquals("SOURCE_UNAVAILABLE", diagnostic.getCode());
        assertEquals("target-2", diagnostic.getTarget());
        assertTrue(diagnostic.isRetryable());
    }

    @Test
    public void testGetMoreResults() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.getConnectionProps()).thenReturn(new Properties());
        DQP dqp = Mockito.mock(DQP.class);
        ResultsFuture<ResultsMessage> results = new ResultsFuture<>();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), (RequestMessage) Mockito.any())).thenReturn(results);
        ResultsMessage rm = new ResultsMessage();
        rm.setUpdateResult(true);
        rm.setColumnNames(new String[]{"expr1"});
        rm.setDataTypes(new String[]{"integer"});
        rm.setResults(new List<?>[]{List.of(1)});
        results.getResultsReceiver().receiveResults(rm);
        Mockito.when(conn.getDQP()).thenReturn(dqp);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY) {
            @Override
            protected TimeZone getServerTimeZone() {
                return null;
            }
        };
        statement.execute("update x set a = b");
        assertEquals(1, statement.getUpdateCount());
        statement.getMoreResults(Statement.CLOSE_ALL_RESULTS);
        assertEquals(-1, statement.getUpdateCount());

        statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY) {
            @Override
            protected TimeZone getServerTimeZone() {
                return null;
            }
        };
        statement.execute("update x set a = b");
        assertEquals(1, statement.getUpdateCount());
        statement.getMoreResults();
        assertEquals(-1, statement.getUpdateCount());
    }

    @Test
    public void testSetStatement() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertFalse(statement.execute("set foo bar"));
        Mockito.verify(conn).setExecutionProperty("foo", "bar");

        assertFalse(statement.execute("set foo 'b''ar' ; "));
        Mockito.verify(conn).setExecutionProperty("foo", "b'ar");

        assertFalse(statement.execute("set \"foo\" 'b''a1r' ; "));
        Mockito.verify(conn).setExecutionProperty("foo", "b'a1r");

        assertFalse(statement.execute("set \"foo\" = 'bar'; "));
        Mockito.verify(conn).setExecutionProperty("foo", "bar");
    }

    @Test
    public void testSetPayloadStatement() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Properties p = new Properties();
        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertFalse(statement.execute("set payload foo bar"));
    }

    @Test
    public void testSetAuthorizationStatement() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Properties p = new Properties();
        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertFalse(statement.execute("set session authorization bar"));
        Mockito.verify(conn).changeUser("bar", null);
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testPropertiesOverride() {
        ConnectionImpl conn = TestConnection.mockConnection();
        Properties p = new Properties();
        p.setProperty(ExecutionProperties.ANSI_QUOTED_IDENTIFIERS, Boolean.TRUE.toString());
        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertEquals(Boolean.TRUE.toString(), statement.getExecutionProperty(ExecutionProperties.ANSI_QUOTED_IDENTIFIERS));
        statement.setExecutionProperty(ExecutionProperties.ANSI_QUOTED_IDENTIFIERS, Boolean.FALSE.toString());
        assertEquals(Boolean.FALSE.toString(), statement.getExecutionProperty(ExecutionProperties.ANSI_QUOTED_IDENTIFIERS));
        assertEquals(Boolean.TRUE.toString(), p.getProperty(ExecutionProperties.ANSI_QUOTED_IDENTIFIERS));
    }

    @Test
    public void testTransactionStatements() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Properties p = new Properties();
        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertFalse(statement.execute("start transaction"));
        Mockito.verify(conn).checkCanStartTransaction();
        Mockito.verify(conn).submitStartLocalTransaction(statement);
        assertFalse(statement.execute("commit"));
        Mockito.verify(conn).submitSetAutoCommitTrue(true, statement);
        assertFalse(statement.execute("start transaction"));
        assertFalse(statement.execute("rollback"));
        Mockito.verify(conn).submitSetAutoCommitTrue(false, statement);
        assertFalse(statement.execute("abort transaction"));
        Mockito.verify(conn, Mockito.times(2)).submitSetAutoCommitTrue(false, statement);
        assertFalse(statement.execute("rollback work"));
        Mockito.verify(conn, Mockito.times(3)).submitSetAutoCommitTrue(false, statement);

        assertFalse(statement.execute("start transaction isolation level repeatable read"));
        Mockito.verify(conn).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
    }

    @Test
    public void testDisableLocalTransations() throws Exception {
        ServerConnection mock = Mockito.mock(ServerConnection.class);
        DQP dqp = Mockito.mock(DQP.class);
        Mockito.doReturn(ResultsFuture.NULL_FUTURE).when(dqp).begin();
        Mockito.when(mock.getService(DQP.class)).thenReturn(dqp);
        ConnectionImpl conn = new ConnectionImpl(mock, new Properties(), "x");
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertTrue(conn.getAutoCommit());
        statement.execute("set disablelocaltxn true");
        assertFalse(statement.execute("start transaction"));
        conn.beginLocalTxnIfNeeded();
        assertFalse(conn.isInLocalTxn());

        statement.execute("set disablelocaltxn false");
        assertFalse(statement.execute("start transaction"));
        conn.beginLocalTxnIfNeeded();
        assertTrue(conn.isInLocalTxn());
    }

    @Test
    public void testStartTransactionStartsImmediatelyAndRejectsNestedStart() throws Exception {
        ServerConnection serverConnection = Mockito.mock(ServerConnection.class);
        DQP dqp = Mockito.mock(DQP.class);
        Mockito.when(serverConnection.getService(DQP.class)).thenReturn(dqp);
        Mockito.doReturn(ResultsFuture.NULL_FUTURE).when(dqp).begin();
        Mockito.doReturn(ResultsFuture.NULL_FUTURE).when(dqp).rollback();
        ConnectionImpl conn = new ConnectionImpl(serverConnection, new Properties(), "x");
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);

        assertFalse(statement.execute("start transaction read only"));
        assertFalse(conn.getAutoCommit());
        assertTrue(conn.isInLocalTxn());
        assertTrue(conn.isReadOnly());
        Mockito.verify(dqp).begin();

        assertThrows(SQLException.class, () -> statement.execute("start transaction read write"));
        assertTrue(conn.isReadOnly());
        Mockito.verify(dqp).begin();

        assertFalse(statement.execute("rollback"));
        assertFalse(conn.isReadOnly());
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testTransactionStatementsAsynch() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.submitSetAutoCommitTrue(Mockito.anyBoolean(), Mockito.any()))
                .thenReturn((ResultsFuture) ResultsFuture.NULL_FUTURE);
        Properties p = new Properties();
        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        statement.submitExecute("start transaction", null);
        Mockito.verify(conn).checkCanStartTransaction();
        Mockito.verify(conn).submitStartLocalTransaction(statement);
        statement.submitExecute("commit", null);
        Mockito.verify(conn).submitSetAutoCommitTrue(true, statement);
        statement.submitExecute("start transaction", null);
        statement.submitExecute("rollback", null);
        Mockito.verify(conn).submitSetAutoCommitTrue(false, statement);
    }

    @Test
    public void testAsynchTimeout() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.getConnectionProps()).thenReturn(new Properties());
        final StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        DQP dqp = Mockito.mock(DQP.class);
        Mockito.when(statement.getDQP()).thenReturn(dqp);
        ResultsFuture<ResultsMessage> future = new ResultsFuture<>();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), Mockito.any())).thenReturn(future);
        for (int attempt = 0; attempt < 2; attempt++) {
            CountDownLatch cancelled = new CountDownLatch(1);
            Mockito.when(dqp.cancelRequest(0)).thenAnswer(invocation -> {
                cancelled.countDown();
                return true;
            });
            statement.setQueryTimeoutMS(1);
            try {
                statement.submitExecute("select 'hello world'", null);
            } catch (SQLException e) {
                // At 1 ms, timeout may precede dispatch; SQL must not be sent after that timeout.
                assertEquals(JDBCPlugin.Util.getString("MMStatement.Timeout_before_complete"), e.getMessage());
            }
            assertTrue(cancelled.await(2, TimeUnit.SECONDS));
        }
        Mockito.verify(dqp, Mockito.times(2)).cancelRequest(0);
    }

    @Test
    public void testTimeoutAbortsTransportWhileRequestIsBeingWritten() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Mockito.when(conn.getConnectionProps()).thenReturn(new Properties());
        ServerConnection serverConnection = Mockito.mock(ServerConnection.class);
        Mockito.when(serverConnection.isLocal()).thenReturn(false);
        Mockito.when(conn.getServerConnection()).thenReturn(serverConnection);
        DQP dqp = Mockito.mock(DQP.class);
        Mockito.when(conn.getDQP()).thenReturn(dqp);

        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            aborted.countDown();
            return null;
        }).when(serverConnection).abort();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), Mockito.any())).thenAnswer(invocation -> {
            writing.countDown();
            assertTrue(aborted.await(2, TimeUnit.SECONDS));
            throw new KublingComponentException("socket closed");
        });

        StatementImpl statement = new StatementImpl(
                conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> execution = executor.submit(() -> {
                try {
                    statement.submitExecute("select 'blocked write'", null);
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(writing.await(1, TimeUnit.SECONDS));
            // Trigger after the write starts; a short wall-clock timer can fire during setup under suite load.
            statement.timeoutOccurred();
            assertTrue(aborted.await(2, TimeUnit.SECONDS));
            ExecutionException exception = assertThrows(
                    ExecutionException.class,
                    () -> execution.get(2, TimeUnit.SECONDS));
            KublingSQLException timeout = assertInstanceOf(
                    KublingSQLException.class, exception.getCause().getCause());
            assertEquals(JDBCPlugin.Util.getString("MMStatement.Timeout_before_complete"), timeout.getMessage());
            assertEquals(-1, statement.getCurrentRequestID());
            Mockito.verify(dqp, Mockito.never()).cancelRequest(Mockito.anyLong());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testManualCancelDuringRequestWriteClosesCleanly() throws Exception {
        ServerConnection serverConnection = Mockito.mock(ServerConnection.class);
        DQP dqp = Mockito.mock(DQP.class);
        Mockito.when(serverConnection.getService(DQP.class)).thenReturn(dqp);
        Mockito.when(serverConnection.isLocal()).thenReturn(false);

        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            aborted.countDown();
            return null;
        }).when(serverConnection).abort();
        Mockito.when(dqp.executeRequest(Mockito.anyLong(), Mockito.any())).thenAnswer(invocation -> {
            writing.countDown();
            assertTrue(aborted.await(2, TimeUnit.SECONDS));
            throw new KublingComponentException("socket closed");
        });
        Mockito.when(dqp.closeRequest(Mockito.anyLong()))
                .thenThrow(new KublingComponentException("server connection is closed"));

        ConnectionImpl connection = new ConnectionImpl(serverConnection, new Properties(), "x");
        StatementImpl statement = connection.createStatement();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<SQLException> execution = executor.submit(() -> assertThrows(
                    SQLException.class,
                    () -> statement.submitExecute("select 'blocked write'", null)));

            assertTrue(writing.await(1, TimeUnit.SECONDS));
            statement.cancel();
            assertTrue(aborted.await(1, TimeUnit.SECONDS));
            assertNotNull(execution.get(2, TimeUnit.SECONDS));

            assertDoesNotThrow(statement::close);
            assertDoesNotThrow(connection::close);
            Mockito.verify(dqp, Mockito.never()).cancelRequest(Mockito.anyLong());
            Mockito.verify(dqp, Mockito.never()).closeRequest(Mockito.anyLong());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }

        ServerConnection replacementServerConnection = Mockito.mock(ServerConnection.class);
        DQP replacementDqp = Mockito.mock(DQP.class);
        Mockito.when(replacementServerConnection.getService(DQP.class)).thenReturn(replacementDqp);
        Mockito.when(replacementServerConnection.isLocal()).thenReturn(false);
        ResultsMessage response = new ResultsMessage();
        response.setUpdateResult(true);
        response.setResults(new List<?>[]{List.of(1)});
        ResultsFuture<ResultsMessage> responseFuture = new ResultsFuture<>();
        responseFuture.getResultsReceiver().receiveResults(response);
        Mockito.when(replacementDqp.executeRequest(Mockito.anyLong(), Mockito.any()))
                .thenReturn(responseFuture);

        try (ConnectionImpl replacementConnection = new ConnectionImpl(
                replacementServerConnection, new Properties(), "x");
             StatementImpl replacementStatement = replacementConnection.createStatement()) {
            assertEquals(1, replacementStatement.executeUpdate("update x set y = 1"));
        }
    }

    @Test
    public void testTimeoutProperty() throws Exception {
        ConnectionImpl conn = TestConnection.mockConnection();
        Properties p = new Properties();
        p.setProperty(ExecutionProperties.QUERYTIMEOUT, "2");
        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertEquals(2, statement.getQueryTimeout());
    }

    @Test
    public void testUseJDBC4ColumnNameAndLabelSemantics() {
        ConnectionImpl conn = TestConnection.mockConnection();
        Properties p = new Properties();
        p.setProperty(ExecutionProperties.JDBC4COLUMNNAMEANDLABELSEMANTICS, "false");

        Mockito.when(conn.getExecutionProperties()).thenReturn(p);
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertEquals(Boolean.FALSE.toString(),
                statement.getExecutionPropertyValue(ExecutionProperties.JDBC4COLUMNNAMEANDLABELSEMANTICS));

    }

    @Test
    public void testSet() {
        Matcher m = StatementImpl.SET_STATEMENT.matcher("set foo to 1");
        assertTrue(m.matches());
    }

    @Test
    public void testQuotedSet() {
        Matcher m = StatementImpl.SET_STATEMENT.matcher("set \"foo\"\"\" to 1");
        assertTrue(m.matches());
        assertEquals("\"foo\"\"\"", m.group(2));
        m = StatementImpl.SHOW_STATEMENT.matcher("show \"foo\"");
        assertTrue(m.matches());
    }

    @Test
    public void testSetTxnIsolationLevel() throws SQLException {
        ConnectionImpl conn = TestConnection.mockConnection();
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        assertFalse(statement.execute("set session characteristics as transaction isolation level read committed"));
        Mockito.verify(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertFalse(statement.execute("set session characteristics as transaction isolation level read uncommitted"));
        Mockito.verify(conn).setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
        assertFalse(statement.execute("set session characteristics as transaction isolation level serializable"));
        Mockito.verify(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        assertFalse(statement.execute("set session characteristics as transaction isolation level repeatable read"));
        Mockito.verify(conn).setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
    }

    @Test
    public void testShowTxnIsolationLevel() throws SQLException {
        ConnectionImpl conn = TestConnection.mockConnection();
        StatementImpl statement = new StatementImpl(conn, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY) {
            @Override
            protected TimeZone getServerTimeZone() {
                return TimeZone.getDefault();
            }
        };
        Mockito.when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        assertTrue(statement.execute("show transaction isolation level"));
        ResultSet rs = statement.getResultSet();
        rs.next();
        assertEquals("READ COMMITTED", rs.getString(1));
        assertFalse(rs.next());
    }

}
