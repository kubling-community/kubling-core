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

import com.kubling.client.DQP;
import com.kubling.client.RequestMessage;
import com.kubling.client.ResultsMessage;
import com.kubling.client.TransactionCapabilities;
import com.kubling.client.security.LogonException;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.client.util.ResultsFuture;
import com.kubling.net.ConnectionException;
import com.kubling.net.ServerConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import javax.tools.ToolProvider;
import java.io.StringWriter;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(20)
public class TestTransactionIsolation {
    @TempDir
    Path temporary;

    @Test
    public void testMetadataAndInitialSelection() throws Exception {
        for (TransactionCapabilities descriptor : new TransactionCapabilities[]{null,
                new TransactionCapabilities(true, Set.of(1, 4, 8), 4, "vdb:1"),
                new TransactionCapabilities(false, Set.of(), 0, "vdb:1")}) {
            try (Peer peer = new Peer(descriptor)) {
                DatabaseMetaDataImpl metadata = peer.connection.getMetaData();
                boolean supported = descriptor == null || descriptor.supportsTransactions();
                int initial = descriptor == null ? 2 : descriptor.getDefaultIsolation();
                assertEquals(supported, metadata.supportsTransactions());
                assertEquals(initial, metadata.getDefaultTransactionIsolation());
                assertEquals(initial, peer.connection.getTransactionIsolation());
                for (int level : new int[]{-1, 0, 1, 2, 3, 4, 8, 16}) {
                    assertEquals(descriptor != null && descriptor.supportsIsolationLevel(level),
                            metadata.supportsTransactionIsolationLevel(level));
                }
                assertShow(peer.connection, initial == 0 ? "NONE" : initial == 4 ? "REPEATABLE READ" : "READ COMMITTED");
                verifyNoInteractions(peer.dqp);
                verify(peer.server).getTransactionCapabilities();
            }
        }
    }

    @Test
    public void testFourLevelsLegacyAndNegotiated() throws Exception {
        for (TransactionCapabilities descriptor : new TransactionCapabilities[]{null, supported()}) {
            try (Peer peer = new Peer(descriptor)) {
                for (int level : new int[]{1, 2, 4, 8}) {
                    peer.connection.setTransactionIsolation(level);
                    assertEquals(level, peer.connection.getTransactionIsolation());
                    if (descriptor != null) {
                        assertEquals(2, peer.connection.getMetaData().getDefaultTransactionIsolation());
                    }
                }
                verifyNoInteractions(peer.dqp);
            }
        }
    }

    @Test
    public void testInvalidAndUnadvertisedLevelsDoNotMutate() throws Exception {
        try (Peer peer = new Peer(new TransactionCapabilities(true, Set.of(2), 2, "vdb:1"))) {
            for (int level : new int[]{Integer.MIN_VALUE, -1, 0, 3, 16, Integer.MAX_VALUE}) {
                assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(level));
                assertEquals(2, peer.connection.getTransactionIsolation());
            }
            for (int level : new int[]{1, 4, 8}) {
                SQLFeatureNotSupportedException failure = assertThrows(SQLFeatureNotSupportedException.class,
                        () -> peer.connection.setTransactionIsolation(level));
                assertEquals("0A000", failure.getSQLState());
                assertEquals(2, peer.connection.getTransactionIsolation());
                assertTrue(peer.connection.getAutoCommit());
                assertFalse(peer.connection.isInLocalTxn());
            }
            peer.connection.close();
            assertThrows(SQLException.class, () -> peer.connection.setTransactionIsolation(2));
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testReadCommittedOnlyRejectsAutoCommitTxnOffBeforeDispatch() throws Exception {
        for (boolean connectionOption : new boolean[]{false, true}) {
            Properties properties = new Properties();
            if (connectionOption) {
                properties.setProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, RequestMessage.TXN_WRAP_OFF);
            }
            try (Peer peer = new Peer(new TransactionCapabilities(true, Set.of(2), 2, "read-committed"), properties)) {
                try (StatementImpl statement = peer.connection.createStatement()) {
                    if (!connectionOption) {
                        statement.setExecutionProperty(
                                ExecutionProperties.PROP_TXN_AUTO_WRAP, RequestMessage.TXN_WRAP_OFF);
                    }
                    SQLFeatureNotSupportedException failure = assertThrows(SQLFeatureNotSupportedException.class,
                            () -> statement.execute("select 1"));
                    assertEquals("0A000", failure.getSQLState());
                    assertEquals(2, peer.connection.getTransactionIsolation());
                    assertTrue(peer.connection.getAutoCommit());
                    assertFalse(peer.connection.isInLocalTxn());
                }
                verifyNoInteractions(peer.dqp);
            }
        }
    }

    @Test
    public void testLegacyAutoCommitTxnOffStillDispatches() throws Exception {
        Properties properties = new Properties();
        properties.setProperty(ExecutionProperties.PROP_TXN_AUTO_WRAP, RequestMessage.TXN_WRAP_OFF);
        try (Peer peer = new Peer(null, properties); StatementImpl statement = peer.connection.createStatement()) {
            assertTrue(statement.execute("select 1"));
            ArgumentCaptor<RequestMessage> request = ArgumentCaptor.forClass(RequestMessage.class);
            verify(peer.dqp).executeRequest(anyLong(), request.capture());
            assertEquals(RequestMessage.TXN_WRAP_OFF, request.getValue().getTxnAutoWrapMode());
            assertEquals(2, peer.connection.getTransactionIsolation());
            assertTrue(peer.connection.getAutoCommit());
            assertFalse(peer.connection.isInLocalTxn());
            verify(peer.dqp, never()).begin();
        }
    }

    @Test
    public void testNoTransactionsRejectsAllSelectionsAndBegins() throws Exception {
        try (Peer peer = new Peer(new TransactionCapabilities(false, Set.of(), 0, "none"))) {
            for (int level : new int[]{1, 2, 4, 8}) {
                assertThrows(SQLFeatureNotSupportedException.class,
                        () -> peer.connection.setTransactionIsolation(level));
            }
            assertThrows(SQLFeatureNotSupportedException.class, () -> peer.connection.setAutoCommit(false));
            try (StatementImpl statement = peer.connection.createStatement()) {
                assertThrows(SQLFeatureNotSupportedException.class, () -> statement.execute("start transaction"));
            }
            peer.connection.commit();
            peer.connection.rollback();
            assertEquals(0, peer.connection.getTransactionIsolation());
            assertTrue(peer.connection.getAutoCommit());
            verifyNoInteractions(peer.dqp);
        }
    }

    @Test
    public void testSQLSelectionAndRequestAgree() throws Exception {
        try (Peer peer = new Peer(supported()); StatementImpl statement = peer.connection.createStatement()) {
            statement.execute("set session characteristics as transaction isolation level serializable");
            assertEquals(8, peer.connection.getTransactionIsolation());
            assertShow(peer.connection, "SERIALIZABLE");
            statement.execute("select 1");
            ArgumentCaptor<RequestMessage> request = ArgumentCaptor.forClass(RequestMessage.class);
            verify(peer.dqp).executeRequest(anyLong(), request.capture());
            assertEquals(8, request.getValue().getTransactionIsolation());
        }
    }

    @Test
    public void testUserClaimsAndMutableLogonAreNotAuthority() throws Exception {
        Properties claims = new Properties();
        claims.setProperty(TransactionCapabilities.VERSION, "1");
        claims.setProperty(TransactionCapabilities.SUPPORTED, "true");
        claims.setProperty(TransactionCapabilities.ISOLATION_LEVELS, "8");
        try (Peer peer = new Peer(null, claims)) {
            supported().writeTo(peer.logon);
            assertFalse(peer.connection.getMetaData().supportsTransactionIsolationLevel(8));
            assertEquals(2, peer.connection.getTransactionIsolation());
            verify(peer.server).getTransactionCapabilities();
        }
    }

    @Test
    public void testReauthenticationPreservesSelectionAndRejectsDowngrade() throws Exception {
        try (Peer peer = new Peer(supported())) {
            peer.connection.setTransactionIsolation(8);
            peer.connection.changeUser("other", "password");
            assertEquals(8, peer.connection.getTransactionIsolation());
            peer.capabilities.set(Optional.empty());
            assertThrows(SQLException.class, () -> peer.connection.changeUser("third", "password"));
            assertTrue(peer.connection.isClosed());
            verify(peer.server).abort();
        }
    }

    @Test
    public void testLegacyUpgradeKeepsSelectionOrRejectsNewSession() throws Exception {
        try (Peer peer = new Peer(null)) {
            peer.connection.setTransactionIsolation(8);
            peer.capabilities.set(Optional.of(new TransactionCapabilities(true, Set.of(2, 8), 2, "r")));
            peer.connection.changeUser("other", "password");
            assertEquals(8, peer.connection.getTransactionIsolation());
            assertTrue(peer.connection.getMetaData().supportsTransactionIsolationLevel(8));
        }
        try (Peer peer = new Peer(null)) {
            peer.capabilities.set(Optional.of(new TransactionCapabilities(true, Set.of(8), 8, "r")));
            assertThrows(SQLException.class, () -> peer.connection.changeUser("other", "password"));
            assertTrue(peer.connection.isClosed());
            assertEquals(2, peer.connection.getTransactionIsolation());
        }
    }

    @Test
    public void testAuthenticationRejectionStillReports28000() throws Exception {
        try (Peer peer = new Peer(supported())) {
            doThrow(new ConnectionException(new LogonException("rejected"))).when(peer.server).authenticate();
            SQLException failure = assertThrows(SQLException.class,
                    () -> peer.connection.changeUser("other", "password"));
            assertEquals("28000", failure.getSQLState());
            assertFalse(peer.connection.isClosed());
            assertEquals(2, peer.connection.getTransactionIsolation());
            verify(peer.server, never()).abort();
        }
    }

    @Test
    public void testInvalidLocalDescriptorAfterAuthenticationIsProtocolFailure() throws Exception {
        try (Peer peer = new Peer(supported())) {
            when(peer.server.getTransactionCapabilities()).thenThrow(new IllegalArgumentException("malformed v1"));
            SQLException failure = assertThrows(SQLException.class,
                    () -> peer.connection.changeUser("other", "password"));
            assertEquals("08S01", failure.getSQLState());
            assertTrue(peer.connection.isClosed());
            assertEquals(2, peer.connection.getTransactionIsolation());
            verify(peer.server).abort();
        }
    }

    @Test
    public void testEmbeddedAuthenticationFailureCannotClaimPreviousSessionSurvived() throws Exception {
        try (Peer peer = new Peer(supported())) {
            when(peer.server.isLocal()).thenReturn(true);
            doThrow(new ConnectionException(new LogonException("rejected"))).when(peer.server).authenticate();
            SQLException failure = assertThrows(SQLException.class,
                    () -> peer.connection.changeUser("other", "password"));
            assertEquals("28000", failure.getSQLState());
            assertTrue(peer.connection.isClosed());
            verify(peer.server).abort();
        }
    }

    @Test
    public void testApprovedCheckedSignatureAndUnchangedOtherDeclarations() throws Exception {
        assertArrayEquals(new Class<?>[]{SQLException.class}, ConnectionImpl.class
                .getMethod("setTransactionIsolation", int.class).getExceptionTypes());
        assertEquals(0, ConnectionImpl.class.getConstructor(ServerConnection.class, Properties.class, String.class)
                .getExceptionTypes().length);
        assertEquals(0, ConnectionImpl.class.getMethod("getTransactionIsolation").getExceptionTypes().length);
        for (String method : new String[]{"supportsTransactions", "getDefaultTransactionIsolation"}) {
            assertEquals(0, DatabaseMetaDataImpl.class.getMethod(method).getExceptionTypes().length);
        }
        assertEquals(0, DatabaseMetaDataImpl.class.getMethod("supportsTransactionIsolationLevel", int.class)
                .getExceptionTypes().length);
    }

    @Test
    public void testSourceAndBinaryCompatibility() throws Exception {
        Path old = temporary.resolve("old");
        Files.createDirectories(old);
        Path stub = temporary.resolve("ConnectionImpl.java");
        Files.writeString(stub, "package com.kubling.jdbc; public class ConnectionImpl {"
                + " public void setTransactionIsolation(int level) {} }");
        Path caller = temporary.resolve("OldIsolationCaller.java");
        String oldSource = "public class OldIsolationCaller {"
                + "public static void apply(com.kubling.jdbc.ConnectionImpl c) {c.setTransactionIsolation(8);}}";
        Files.writeString(caller, oldSource);
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        assertEquals(0, compiler.run(null, null, null, "-proc:none", "-d", old.toString(),
                stub.toString(), caller.toString()));
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[]{old.toUri().toURL()},
                getClass().getClassLoader()); Peer peer = new Peer(null)) {
            loader.loadClass("OldIsolationCaller").getMethod("apply", ConnectionImpl.class)
                    .invoke(null, peer.connection);
            assertEquals(8, peer.connection.getTransactionIsolation());
        }
        Path updated = temporary.resolve("updated");
        Files.createDirectories(updated);
        try (var manager = compiler.getStandardFileManager(null, null, null)) {
            StringWriter diagnostics = new StringWriter();
            var options = List.of("-proc:none", "-classpath", System.getProperty("java.class.path"),
                    "-d", updated.toString());
            assertFalse(compiler.getTask(diagnostics, manager, null, options, null,
                    manager.getJavaFileObjects(caller)).call());
            Files.writeString(caller, oldSource.replace("apply(com.kubling.jdbc.ConnectionImpl c) {",
                    "apply(com.kubling.jdbc.ConnectionImpl c) throws java.sql.SQLException {"));
            assertTrue(compiler.getTask(diagnostics, manager, null, options, null,
                    manager.getJavaFileObjects(caller)).call());
            Files.writeString(caller, oldSource.replace("com.kubling.jdbc.ConnectionImpl c) {",
                    "java.sql.Connection c) throws java.sql.SQLException {"));
            assertTrue(compiler.getTask(diagnostics, manager, null, options, null,
                    manager.getJavaFileObjects(caller)).call());
        }
    }

    static TransactionCapabilities supported() {
        return new TransactionCapabilities(true, Set.of(1, 2, 4, 8), 2, "vdb:1");
    }

    static void assertShow(ConnectionImpl connection, String expected) throws Exception {
        try (StatementImpl statement = connection.createStatement();
             var rows = statement.executeQuery("show transaction isolation level")) {
            assertTrue(rows.next());
            assertEquals(expected, rows.getString(1));
            assertFalse(rows.next());
        }
    }

    static <T> ResultsFuture<T> completed(T value) {
        ResultsFuture<T> future = new ResultsFuture<>();
        future.getResultsReceiver().receiveResults(value);
        return future;
    }

    static final class Peer implements AutoCloseable {
        final ServerConnection server = mock(ServerConnection.class);
        final DQP dqp = mock(DQP.class);
        final LogonResult logon = new LogonResult(new SessionToken(1, "test-user"), "test-vdb", "test-cluster");
        final AtomicReference<Optional<TransactionCapabilities>> capabilities;
        final ConnectionImpl connection;

        Peer(TransactionCapabilities descriptor) throws Exception {
            this(descriptor, new Properties());
        }

        Peer(TransactionCapabilities descriptor, Properties properties) throws Exception {
            capabilities = new AtomicReference<>(Optional.ofNullable(descriptor));
            when(server.getTransactionCapabilities()).thenAnswer(invocation -> capabilities.get());
            when(server.getLogonResult()).thenReturn(logon);
            when(server.getService(DQP.class)).thenReturn(dqp);
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).begin();
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).commit();
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).rollback();
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).start(any(), anyInt(), anyInt());
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).end(any(), anyInt());
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).commit(any(), anyBoolean());
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).rollback(any());
            doReturn(ResultsFuture.NULL_FUTURE).when(dqp).forget(any());
            when(dqp.prepare(any())).thenAnswer(invocation -> completed(javax.transaction.xa.XAResource.XA_OK));
            when(dqp.executeRequest(anyLong(), any())).thenAnswer(invocation -> {
                ResultsMessage response = new ResultsMessage();
                response.setResults(new List<?>[]{List.of(1)});
                response.setColumnNames(new String[]{"v"});
                response.setDataTypes(new String[]{"integer"});
                response.setFirstRow(1);
                response.setLastRow(1);
                response.setFinalRow(1);
                return completed(response);
            });
            connection = new ConnectionImpl(server, properties, "jdbc:kubling:test");
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }
}
