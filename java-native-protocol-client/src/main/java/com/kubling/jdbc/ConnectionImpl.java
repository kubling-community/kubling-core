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
import com.kubling.client.TransactionCapabilities;
import com.kubling.client.TransactionScopeCapabilities;
import com.kubling.client.ReadOnlySnapshotCapabilities;
import com.kubling.client.plan.Annotation;
import com.kubling.client.plan.PlanNode;
import com.kubling.client.util.ExceptionUtil;
import com.kubling.client.util.ResultsFuture;
import com.kubling.client.xa.XATransactionException;
import com.kubling.client.xa.XidImpl;
import com.kubling.core.KublingComponentException;
import com.kubling.core.KublingProcessingException;
import com.kubling.core.types.ArrayImpl;
import com.kubling.core.util.PropertiesUtils;
import com.kubling.core.util.SqlUtil;
import com.kubling.net.CommunicationException;
import com.kubling.net.ConnectionException;
import com.kubling.net.KublingURL;
import com.kubling.net.ServerConnection;
import com.kubling.net.socket.SocketServerConnection;

import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Kubling's Connection implementation.
 */
public class ConnectionImpl extends WrapperImpl implements KublingConnection {
    private static final int MAX_OPEN_STATEMENTS =
            PropertiesUtils.getHierarchicalProperty("com.kubling.maxOpenStatements", 1000, Integer.class);

    private static final Logger logger = Logger.getLogger("com.kubling.jdbc");

    public static final int DEFAULT_ISOLATION = Connection.TRANSACTION_READ_COMMITTED;

    // constant value giving product name
    private final static String SERVER_NAME = "Kubling DBVirt Server";
    private final static String EMBEDDED_NAME = "Kubling DBVirt Embedded";

    // Unique request ID generator
    private long requestIDGenerator;

    // url used to create the connection
    private final String url;

    // properties object containing the connection properties.
    protected Properties propInfo;

    // status of connection object
    private volatile boolean closed = false;
    // determines if a statement executed should be immediately committed.
    private boolean autoCommitFlag = true;
    private boolean inLocalTxn;

    // collection of all open statements on this connection
    private final Collection<StatementImpl> statements = Collections.newSetFromMap(new ConcurrentHashMap<>());
    // cached DatabaseMetadata
    private DatabaseMetaDataImpl dbmm;

    //Xid for participating in TXN
    private XidImpl transactionXid;

    //  Flag to represent if the connection state needs to be readOnly, default value false.
    private boolean readOnly = false;

    private final DQP dqp;
    protected ServerConnection serverConn;
    private int transactionIsolation = DEFAULT_ISOLATION;
    private final Object transactionLock = new Object();
    private Optional<TransactionCapabilities> transactionCapabilities;
    private final String requestedScope;
    private volatile Optional<TransactionScopeCapabilities> scopeCapabilities = Optional.empty();
    private KublingSQLException scopeConfigurationFailure;
    private String scopeSessionId;
    private TransactionOperation<?> pendingTransaction;
    private volatile KublingSQLException transactionFailure;
    private boolean authenticating;
    private final Map<XidImpl, XaBranch> xaBranches = new HashMap<>();
    private final boolean readOnlySnapshotRequired;
    private Optional<ReadOnlySnapshotCapabilities> snapshotCapabilities = Optional.empty();
    private KublingSQLException snapshotConfigurationFailure;
    private String snapshotSessionId;
    private String readOnlySnapshotId;

    //  the last query plan description
    private PlanNode currentPlanDescription;
    // the last query debug log
    private String debugLog;
    // the last query annotations
    private Collection<Annotation> annotations;
    private final Properties connectionProps;
    private Properties payload;

    //used to mimic transaction level, rather than connection level characteristics
    private Boolean savedReadOnly;
    private int savedIsolationLevel;

    public ConnectionImpl(ServerConnection serverConn, Properties info, String url) {
        this.connectionProps = info;
        this.serverConn = serverConn;
        this.url = url;
        this.transactionCapabilities = serverConn.getTransactionCapabilities();
        this.transactionIsolation = transactionCapabilities.map(TransactionCapabilities::getDefaultIsolation)
                .orElse(DEFAULT_ISOLATION);
        this.dqp = serverConn.getService(DQP.class);

        String scope = null;
        try {
            scope = TransactionScopeCapabilities.requestedId(info);
        } catch (IllegalArgumentException e) {
            scopeConfigurationFailure = new KublingSQLException(e.getMessage(), "HY024");
        }
        this.requestedScope = scope;
        if (scopeConfigurationFailure == null) {
            try {
                scopeCapabilities = serverConn.getTransactionScopeCapabilities();
                TransactionScopeCapabilities.requireAcceptance(requestedScope, scopeCapabilities);
                if (requestedScope != null) {
                    scopeSessionId = currentScopeSession();
                    transactionCapabilities = scopeCapabilities.map(TransactionScopeCapabilities::getCapabilities);
                    transactionIsolation = transactionCapabilities.orElseThrow().getDefaultIsolation();
                }
            } catch (SQLException e) {
                scopeConfigurationFailure = KublingSQLException.create(e);
            } catch (IllegalArgumentException e) {
                scopeConfigurationFailure = KublingSQLException.create(new CommunicationException(e));
            }
        }

        boolean required = false;
        try {
            required = ReadOnlySnapshotCapabilities.isRequired(info);
        } catch (IllegalArgumentException e) {
            snapshotConfigurationFailure = new KublingSQLException(e.getMessage(), "HY024");
        }
        this.readOnlySnapshotRequired = required;
        if (snapshotConfigurationFailure == null) {
            try {
                snapshotCapabilities = serverConn.getReadOnlySnapshotCapabilities();
                ReadOnlySnapshotCapabilities.requireAcceptance(required, snapshotCapabilities);
                if (required) {
                    if (serverConn.getLogonResult() == null) {
                        throw snapshotProtocolFailure();
                    }
                    snapshotSessionId = serverConn.getLogonResult().getSessionID();
                    readOnly = true;
                }
            } catch (SQLException e) {
                snapshotConfigurationFailure = KublingSQLException.create(e);
            } catch (IllegalArgumentException e) {
                snapshotConfigurationFailure = KublingSQLException.create(new CommunicationException(e));
            }
        }

        if (logger.isLoggable(Level.FINE)) {
            logger.fine(JDBCPlugin.Util.getString("MMConnection.Session_success"));
            logConnectionProperties(url, info);
        }

        setExecutionProperties(info);
    }

    boolean isInLocalTxn() {
        synchronized (transactionLock) {
            return inLocalTxn;
        }
    }

    Optional<TransactionCapabilities> getTransactionCapabilities() {
        synchronized (transactionLock) {
            return transactionCapabilities;
        }
    }

    @Override
    public Optional<TransactionScopeCapabilities> getTransactionScopeCapabilities() throws SQLException {
        checkConnection();
        return scopeCapabilities;
    }

    // Keep the public constructor's checked signature unchanged; profiles are validated before Driver.connect returns.
    void validateTransactionScope(String requested) throws KublingSQLException {
        if (scopeConfigurationFailure != null) {
            throw scopeConfigurationFailure;
        }
        if (!Objects.equals(requested, requestedScope)) {
            if (requested != null && scopeCapabilities.isEmpty()) {
                throw new KublingSQLException("The profile did not accept the required transaction scope.", "0A000");
            }
            throw scopeProtocolFailure();
        }
        if (requestedScope != null) {
            checkConnection();
        }
    }

    @Override
    public Optional<ReadOnlySnapshotCapabilities> getReadOnlySnapshotCapabilities() throws SQLException {
        checkConnection();
        checkSnapshotSession();
        synchronized (transactionLock) {
            return snapshotCapabilities;
        }
    }

    @Override
    public Optional<String> getReadOnlySnapshotId() throws SQLException {
        checkConnection();
        checkSnapshotSession();
        synchronized (transactionLock) {
            return Optional.ofNullable(readOnlySnapshotId);
        }
    }

    boolean isReadOnlySnapshotRequired() {
        return readOnlySnapshotRequired;
    }

    private void setExecutionProperties(Properties info) {
        this.propInfo = new Properties();

        String defaultFetchSize = info.getProperty(ExecutionProperties.PROP_FETCH_SIZE);
        propInfo.put(
                ExecutionProperties.PROP_FETCH_SIZE,
                Objects.requireNonNullElseGet(defaultFetchSize, () -> String.valueOf(BaseDataSource.DEFAULT_FETCH_SIZE)));

        String partialResultsMode = info.getProperty(ExecutionProperties.PROP_PARTIAL_RESULTS_MODE);
        propInfo.put(
                ExecutionProperties.PROP_PARTIAL_RESULTS_MODE,
                Objects.requireNonNullElse(partialResultsMode, BaseDataSource.DEFAULT_PARTIAL_RESULTS_MODE));

        String resultSetCacheMode = info.getProperty(ExecutionProperties.RESULT_SET_CACHE_MODE);
        propInfo.put(
                ExecutionProperties.RESULT_SET_CACHE_MODE,
                Objects.requireNonNullElse(resultSetCacheMode, BaseDataSource.DEFAULT_RESULT_SET_CACHE_MODE));

        String ansiQuotes = info.getProperty(ExecutionProperties.ANSI_QUOTED_IDENTIFIERS);
        propInfo.put(
                ExecutionProperties.ANSI_QUOTED_IDENTIFIERS,
                Objects.requireNonNullElseGet(ansiQuotes, Boolean.TRUE::toString));

        for (String key : info.stringPropertyNames()) {
            String actualKey = JDBCURL.EXECUTION_PROPERTIES.get(key);
            if (actualKey != null) {
                propInfo.setProperty(actualKey, info.getProperty(key));
            }
        }
    }

    public Collection<Annotation> getAnnotations() {
        return annotations;
    }

    public void setAnnotations(Collection<Annotation> annotations) {
        this.annotations = annotations;
    }

    public String getDebugLog() {
        return debugLog;
    }

    public void setDebugLog(String debugLog) {
        this.debugLog = debugLog;
    }

    public PlanNode getCurrentPlanDescription() {
        return currentPlanDescription;
    }

    public void setCurrentPlanDescription(PlanNode currentPlanDescription) {
        this.currentPlanDescription = currentPlanDescription;
    }

    protected Properties getExecutionProperties() {
        return this.propInfo;
    }

    public void setExecutionProperty(String key, String value) {
        JDBCURL.addNormalizedProperty(key, value, getExecutionProperties());
    }

    public String getExecutionProperty(String key) {
        return this.getExecutionProperties().getProperty(JDBCURL.getValidKey(key));
    }

    DQP getDQP() {
        return this.dqp;
    }

    /**
     * Remove password & trusted token and log all other properties
     *
     * @param connUrl - URL used to connect to server
     * @param info    - properties object supplied
     */
    private void logConnectionProperties(String connUrl, Properties info) {
        StringBuilder modifiedUrl = new StringBuilder();

        // If we have valid URL
        if (connUrl != null) {
            // We need wipe out the password here, before we write to the log
            int startIndex = connUrl.indexOf("password=");
            if (startIndex != -1) {
                modifiedUrl.append(connUrl, 0, startIndex);
                modifiedUrl.append("password=***");
                int endIndex = connUrl.indexOf(";", startIndex + 9);
                if (endIndex != -1) {
                    modifiedUrl.append(";").append(connUrl.substring(endIndex));
                }
            }
            logger.fine("Connection Url=" + modifiedUrl);
        }

        // Now clone the properties object and remove password and trusted token
        if (info != null) {
            Enumeration<?> enumeration = info.keys();
            while (enumeration.hasMoreElements()) {
                String key = (String) enumeration.nextElement();
                Object anObj = info.get(key);
                // Log each property except for password and token.
                if (!KublingURL.CONNECTION.PASSWORD.equalsIgnoreCase(key)) {
                    logger.fine(key + "=" + anObj);
                }
            }
        }
    }

    String getUrl() {
        return this.url;
    }

    /**
     * Connection identifier of this connection
     *
     * @return identifier
     */
    public String getConnectionId() {
        return this.serverConn.getLogonResult().getSessionID();
    }

    /**
     * Generate the next unique requestID for matching up requests with responses.
     * These IDs should be unique only in the context of a ServerConnection instance.
     *
     * @return Request ID
     */
    protected synchronized long nextRequestID() {
        return requestIDGenerator++;
    }

    /**
     * Cancel the request
     */
    public void cancelRequest(String id) throws KublingProcessingException, KublingComponentException {
        this.dqp.cancelRequest(Long.parseLong(id));
    }

    public void clearWarnings() {
        // do nothing
    }

    public void close() throws SQLException {

        SQLException firstException = null;
        TransactionOperation<?> operation;
        synchronized (transactionLock) {
            if (closed) {
                return;
            }
            closed = true;
            operation = pendingTransaction;
        }
        if (operation != null) {
            operation.complete(null, new SQLException(JDBCPlugin.Util.getString(
                    "MMConnection.Cant_use_closed_connection")));
        }

        try {
            // close any statements that were created on this connection
            try {
                closeStatements();
            } catch (SQLException se) {
                firstException = se;
            } finally {
                this.serverConn.close();
                if (firstException != null) {
                    throw firstException;
                }
            }
        } catch (SQLException se) {
            throw KublingSQLException.create(se,
                    JDBCPlugin.Util.getString("MMConnection.Err_connection_close", se.getMessage()));
        } finally {
            logger.fine(JDBCPlugin.Util.getString("MMConnection.Connection_close_success"));
            // set the status of the connection to closed
            closed = true;
        }
    }

    /**
     * <p>
     * Close all the statements open on this connection
     *
     * @throws SQLException server statement object could not be closed.
     */
    void closeStatements() throws SQLException {
        // Closing the statement will cause the
        // MMConnection.closeStatement() method to be called,
        // which will modify this.statements.  So, we do this iteration
        // in a separate safe copy of the list
        List<StatementImpl> statementsSafe = new ArrayList<>(this.statements);
        SQLException ex = null;
        for (StatementImpl statement : statementsSafe) {
            try {
                statement.close();
            } catch (SQLException e) {
                ex = e;
            }
        }
        if (ex != null) {
            throw KublingSQLException.create(ex, JDBCPlugin.Util.getString("MMConnection.Err_closing_stmts"));
        }
    }

    /**
     * Called by MMStatement to notify the connection that the
     * statement has been closed.
     */
    void closeStatement(Statement statement) {
        this.statements.remove(statement);
    }

    /**
     * <p>This method makes any changes involved in a transaction permanent and releases
     * any locks held by the connection object.  This is only used when auto-commit
     * is set to false.
     *
     * @throws SQLException if the transaction had been rolled back or marked to roll back.
     */
    public void commit() throws SQLException {
        awaitTransaction(finishLocalTransaction(true, false));
    }

    void beginLocalTxnIfNeeded() throws SQLException {
        awaitTransaction(prepareRequest(null));
    }

    private boolean isDisableLocalTxn() {
        String prop = this.propInfo.getProperty(ExecutionProperties.DISABLE_LOCAL_TRANSACTIONS);
        return Boolean.parseBoolean(prop);
    }

    public StatementImpl createStatement() throws SQLException {
        return createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
    }

    @Override
    public StatementImpl createStatement(int resultSetType, int resultSetConcurrency) throws SQLException {
        return createStatement(resultSetType, resultSetConcurrency, ResultSet.HOLD_CURSORS_OVER_COMMIT);
    }

    /**
     * @since 4.3
     */
    private void validateResultSetType(int resultSetType) throws KublingSQLException {
        if (resultSetType == ResultSet.TYPE_SCROLL_SENSITIVE) {
            String msg = JDBCPlugin.Util.getString("MMConnection.Scrollable_type_not_supported",
                    "ResultSet.TYPE_SCROLL_SENSITIVE");
            throw new KublingSQLException(msg);
        }
    }

    /**
     * @since 4.3
     */
    private void validateResultSetConcurrency(int resultSetConcurrency) throws KublingSQLException {
        if (resultSetConcurrency == ResultSet.CONCUR_UPDATABLE) {
            String msg = JDBCPlugin.Util.getString("MMConnection.Concurrency_type_not_supported", "ResultSet.CONCUR_UPDATABLE");
            throw new KublingSQLException(msg);
        }
    }

    private void validateResultSetHoldability(int resultSetHoldability) throws SQLException {
        if (resultSetHoldability == ResultSet.HOLD_CURSORS_OVER_COMMIT) {
            return;
        }
        if (resultSetHoldability == ResultSet.CLOSE_CURSORS_AT_COMMIT) {
            throw new SQLFeatureNotSupportedException(JDBCPlugin.Util.getString(
                    "MMConnection.Holdability_not_supported", "ResultSet.CLOSE_CURSORS_AT_COMMIT"));
        }
        throw new KublingSQLException(JDBCPlugin.Util.getString(
                "MMConnection.Invalid_holdability", resultSetHoldability));
    }

    public boolean getAutoCommit() throws SQLException {
        synchronized (transactionLock) {
            checkConnection();
            return autoCommitFlag;
        }
    }

    public String getCatalog() throws SQLException {
        //Check to see the connection is open
        checkConnection();
        //catalogs are not supported
        return this.serverConn.getLogonResult().getVdbName();
    }

    /**
     * <p>This method gets the ServerConnection object wrapped by this object.
     *
     * @return ServerConnection object
     */
    public ServerConnection getServerConnection() throws SQLException {
        //Check to see the connection is open
        checkConnection();
        return serverConn;
    }

    String getVDBName() throws SQLException {
        //Check to see the connection is open
        checkConnection();
        //get the virtual database name to which we are connected.

        return this.serverConn.getLogonResult().getVdbName();
    }

    @Deprecated
    public int getVDBVersion() throws SQLException {
        checkConnection();
        return this.serverConn.getLogonResult().getVdbVersion();
    }

    /**
     * Get's the name of the user who got this connection.
     *
     * @return Sring object giving the username
     * @throws SQLException if the connection is closed
     */
    String getUserName() throws SQLException {
        checkConnection();

        return this.serverConn.getLogonResult().getUserName();
    }

    public DatabaseMetaDataImpl getMetaData() throws SQLException {
        //Check to see the connection is open
        checkConnection();

        if (dbmm == null) {
            dbmm = new DatabaseMetaDataImpl(this);
        }
        return dbmm;
    }

    /**
     * Get the database name that this connection is representing
     *
     * @return String name of the database
     */
    public String getDatabaseName() {
        if (this.serverConn instanceof SocketServerConnection) {
            return SERVER_NAME;
        }
        return EMBEDDED_NAME;
    }

    @Override
    public int getHoldability() {
        return ResultSet.HOLD_CURSORS_OVER_COMMIT;
    }

    public int getTransactionIsolation() {
        synchronized (transactionLock) {
            return this.transactionIsolation;
        }
    }

    @Override
    public Map<String, Class<?>> getTypeMap() {
        return Collections.emptyMap();
    }

    /**
     * <p>This method will return the first warning reported by calls on this connection,
     * or null if none exist.
     *
     * @return A SQLWarning object if there are any warnings.
     * @throws SQLException should never occur
     */
    public SQLWarning getWarnings() throws SQLException {
        //Check to see the connection is open
        checkConnection();
        return null;  // we don't have any warnings
    }

    /**
     * <p>This method will return whether this connection is closed or not.
     *
     * @return booleanvalue indicating if the connection is closed
     */
    public boolean isClosed() {
        return closed || transactionFailure != null || snapshotConfigurationFailure != null
                || scopeConfigurationFailure != null;
    }

    public boolean isReadOnly() throws SQLException {
        checkConnection();
        return readOnly;
    }

    public String nativeSQL(String sql) {
        // return the string argument without any modifications.
        // escape syntaxes are directly supported in the server
        return sql;
    }

    /**
     * <p>Creates a CallableStatement object that contains sql and that will produce
     * ResultSet objects that are non-scrollable and non-updatable. A SQL stored
     * procedure call statement is handled by creating a CallableStatement for it.
     *
     * @param sql String(escape syntax) for invoking a stored procedure.
     * @return CallableStatement object that can be used to execute the storedProcedure
     * @throws SQLException if there is an error creating the callable statement object
     */
    public CallableStatementImpl prepareCall(String sql) throws SQLException {
        //there is a problem setting the result set type to be non-scrollable
        //See defect 17768
        return prepareCall(sql, ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
    }

    @Override
    public CallableStatementImpl prepareCall(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        return prepareCall(sql, resultSetType, resultSetConcurrency, ResultSet.HOLD_CURSORS_OVER_COMMIT);
    }

    /**
     * @since 4.3
     */
    private void validateSQL(String sql) throws KublingSQLException {
        if (sql == null) {
            String msg = JDBCPlugin.Util.getString("MMConnection.SQL_cannot_be_null");
            throw new KublingSQLException(msg);
        }
    }

    public PreparedStatementImpl prepareStatement(String sql) throws SQLException {
        return prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
    }

    public PreparedStatementImpl prepareStatement(String sql, int resultSetType, int resultSetConcurrency)
            throws SQLException {
        return prepareStatement(sql, resultSetType, resultSetConcurrency, ResultSet.HOLD_CURSORS_OVER_COMMIT);
    }

    public PreparedStatementImpl prepareStatement(String sql, int resultSetType, int resultSetConcurrency,
                                                  int resultSetHoldability, int autoGeneratedKeys) throws SQLException {
        //Check to see the connection is open
        checkConnection();

        validateResultSetType(resultSetType);
        validateResultSetConcurrency(resultSetConcurrency);
        validateResultSetHoldability(resultSetHoldability);
        validateSQL(sql);

        // add the statement object to the map
        PreparedStatementImpl newStatement = new PreparedStatementImpl(this, sql, resultSetType, resultSetConcurrency);
        newStatement.setAutoGeneratedKeys(autoGeneratedKeys == Statement.RETURN_GENERATED_KEYS);
        addStatement(newStatement);
        return newStatement;
    }

    public PreparedStatementImpl prepareStatement(String sql, int resultSetType, int resultSetConcurrency,
                                                  int resultSetHoldability) throws SQLException {
        return prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability, Statement.NO_GENERATED_KEYS);
    }

    public void rollback() throws SQLException {
        rollback(true);
    }

    /**
     * Rollback the current local transaction
     */
    public void rollback(boolean startTxn) throws SQLException {
        awaitTransaction(finishLocalTransaction(false, !startTxn));
    }

    public ResultsFuture<?> submitSetAutoCommitTrue(boolean commit) throws SQLException {
        return finishLocalTransaction(commit, true);
    }

    ResultsFuture<?> submitSetAutoCommitTrue(boolean commit, StatementImpl owner) throws SQLException {
        return finishLocalTransaction(commit, true, owner);
    }

    public void setAutoCommit(boolean autoCommit) throws SQLException {
        if (autoCommit) {
            awaitTransaction(finishLocalTransaction(true, true));
            return;
        }
        synchronized (transactionLock) {
            checkTransactionIdle("setAutoCommit");
            if (!autoCommitFlag) {
                return;
            }
            requireTransactions("setAutoCommit(false)");
            checkLocalTransactionOption();
            autoCommitFlag = false;
        }
    }

    /**
     * <p>Kubling does not allow setting a catalog through a connection. This
     * method silently ignores the request as per the specification.
     */
    public void setCatalog(String catalog) {
        // do nothing, silently ignore the request
    }

    @Override
    public void setReadOnly(boolean readOnly) throws SQLException {
        synchronized (transactionLock) {
            checkTransactionIdle("setReadOnly");
            if (readOnlySnapshotRequired && !readOnly) {
                throw new KublingSQLException("The required snapshot is read-only.", "25006");
            }
            if (inLocalTxn || transactionXid != null) {
                throw transactionInProgress("setReadOnly");
            }
            this.readOnly = readOnly;
        }
    }

    /**
     * <p> This utility method checks if the jdbc connection is closed and
     * throws an exception if it is closed.
     *
     * @throws KublingSQLException if the connection object is closed.
     */
    void checkConnection() throws KublingSQLException {
        if (scopeConfigurationFailure != null) {
            throw scopeConfigurationFailure;
        }
        if (snapshotConfigurationFailure != null) {
            throw snapshotConfigurationFailure;
        }
        if (transactionFailure != null) {
            throw transactionFailure;
        }
        //Check to see the connection is closed and proceed if it is not
        if (closed) {
            throw new KublingSQLException(JDBCPlugin.Util.getString("MMConnection.Cant_use_closed_connection"));
        }
        checkScopeSession();
    }

    protected void commitTransaction(XidImpl arg0, boolean arg1) throws SQLException {
        XidImpl xid = copyXid(arg0);
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkXaControl("XA commit");
            operation = new TransactionOperation<>(value -> releaseXaBranch(xid), xid);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(dqp.commit(xid, arg1)));
        awaitTransaction(operation.result);
    }

    protected void endTransaction(XidImpl arg0, int arg1) throws SQLException {
        XidImpl xid = copyXid(arg0);
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkXaControl("XA end");
            if (!xid.equals(transactionXid)) {
                throw xaError(XAException.XAER_PROTO);
            }
            if (arg1 != XAResource.TMSUCCESS && arg1 != XAResource.TMFAIL && arg1 != XAResource.TMSUSPEND) {
                throw xaError(XAException.XAER_INVAL);
            }
            operation = new TransactionOperation<>(value -> {
                xaBranches.get(xid).state = arg1 == XAResource.TMSUSPEND ? XaState.SUSPENDED : XaState.ENDED;
                transactionXid = null;
                autoCommitFlag = true;
            }, xid);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(dqp.end(xid, arg1)));
        awaitTransaction(operation.result);
    }

    protected void forgetTransaction(XidImpl arg0) throws SQLException {
        XidImpl xid = copyXid(arg0);
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkXaControl("XA forget");
            operation = new TransactionOperation<>(value -> releaseXaBranch(xid), xid);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(dqp.forget(xid)));
        awaitTransaction(operation.result);
    }

    protected int prepareTransaction(XidImpl arg0) throws SQLException {
        XidImpl xid = copyXid(arg0);
        TransactionOperation<Integer> operation;
        synchronized (transactionLock) {
            checkXaControl("XA prepare");
            operation = new TransactionOperation<>(vote -> {
                if (vote == null || (vote != XAResource.XA_RDONLY && vote != XAResource.XA_OK)) {
                    throw new IllegalStateException("Invalid XA prepare vote: " + vote);
                } else if (vote == XAResource.XA_RDONLY) {
                    releaseXaBranch(xid);
                } else if (vote == XAResource.XA_OK && xaBranches.containsKey(xid)) {
                    xaBranches.get(xid).state = XaState.PREPARED;
                }
            }, xid);
            pendingTransaction = operation;
        }
        operation.send(() -> dqp.prepare(xid));
        return awaitTransaction(operation.result);
    }

    protected Xid[] recoverTransaction(int arg0) throws SQLException {
        TransactionOperation<Xid[]> operation;
        synchronized (transactionLock) {
            checkXaControl("XA recover");
            operation = new TransactionOperation<>(value -> { }, null);
            pendingTransaction = operation;
        }
        operation.send(() -> dqp.recover(arg0));
        return awaitTransaction(operation.result);
    }

    protected void rollbackTransaction(XidImpl arg0) throws SQLException {
        XidImpl xid = copyXid(arg0);
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkXaControl("XA rollback");
            operation = new TransactionOperation<>(value -> releaseXaBranch(xid), xid);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(dqp.rollback(xid)));
        awaitTransaction(operation.result);
    }

    protected void startTransaction(XidImpl arg0, int arg1, int timeout) throws SQLException {
        XidImpl xid = copyXid(arg0);
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkXaControl("XA start");
            if (transactionXid != null) {
                throw xaError(XAException.XAER_PROTO);
            }
            if (arg1 != XAResource.TMNOFLAGS && arg1 != XAResource.TMJOIN && arg1 != XAResource.TMRESUME) {
                throw xaError(XAException.XAER_INVAL);
            }
            XaBranch previous = xaBranches.get(xid);
            if (previous != null && previous.isolation != transactionIsolation) {
                throw transactionInProgress("XA resume with a different isolation level");
            }
            if (arg1 == XAResource.TMNOFLAGS && previous != null) {
                throw xaError(XAException.XAER_DUPID);
            }
            if (previous != null && (previous.state == XaState.PREPARED
                    || (arg1 == XAResource.TMRESUME && previous.state != XaState.SUSPENDED))) {
                throw xaError(XAException.XAER_PROTO);
            }
            int level = transactionIsolation;
            operation = new TransactionOperation<>(value -> {
                xaBranches.computeIfAbsent(xid, ignored -> new XaBranch(level)).state = XaState.ACTIVE;
                transactionXid = xid;
                autoCommitFlag = false;
            }, xid);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(dqp.start(xid, arg1, timeout)));
        awaitTransaction(operation.result);
    }

    protected XidImpl getTransactionXid() {
        synchronized (transactionLock) {
            return transactionXid == null ? null : copyXid(transactionXid);
        }
    }

    public boolean isValid(int timeout) throws SQLException {
        return !isClosed() && this.getServerConnection().isOpen(timeout * 1000L);
    }

    public void recycleConnection() {
        this.payload = null;
        try {
            //close all open statements
            this.closeStatements();
        } catch (SQLException e) {
            logger.log(Level.WARNING, JDBCPlugin.Util.getString("MMXAConnection.rolling_back_error"), e);
            invalidateTransaction(e);
        }
        try {
            //rollback if still in a transaction
            if (!this.getAutoCommit()) {
                logger.warning(JDBCPlugin.Util.getString("MMXAConnection.rolling_back"));

                if (this.getTransactionXid() == null) {
                    this.rollback(false);
                } else {
                    this.rollbackTransaction(getTransactionXid());
                }
            }
        } catch (SQLException e) {
            logger.log(Level.WARNING, JDBCPlugin.Util.getString("MMXAConnection.rolling_back_error"), e);
            invalidateTransaction(e);
        }
        boolean unresolved;
        synchronized (transactionLock) {
            // Confirmed XA branches remain owned by the transaction manager, even after logical close.
            // Only an outstanding operation has an unconfirmed outcome.
            unresolved = pendingTransaction != null;
        }
        if (unresolved) {
            invalidateTransaction(new SQLException(JDBCPlugin.Util.getString("MMConnection.Transaction_uncertain")));
        }
    }

    boolean hasPendingXaBranches() {
        synchronized (transactionLock) {
            return !xaBranches.isEmpty();
        }
    }

    public boolean isSameProcess(ConnectionImpl conn) throws CommunicationException {
        try {
            checkScopeSession();
            conn.checkScopeSession();
        } catch (KublingSQLException e) {
            throw new CommunicationException(e);
        }
        if (!scopeCapabilities.equals(conn.scopeCapabilities)) {
            return false;
        }
        return this.serverConn.isSameInstance(conn.serverConn);
    }

    public void setClientInfo(Properties properties) {
    }

    public void setClientInfo(String name, String value) {
    }

    public Properties getClientInfo() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public String getClientInfo(String name) throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public Array createArrayOf(String typeName, Object[] elements) {
        return new ArrayImpl(elements);
    }

    public Blob createBlob() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public Clob createClob() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public NClob createNClob() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public SQLXML createSQLXML() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public StatementImpl createStatement(int resultSetType,
                                         int resultSetConcurrency, int resultSetHoldability)
            throws SQLException {
        //Check to see the connection is open
        checkConnection();

        validateResultSetType(resultSetType);
        validateResultSetConcurrency(resultSetConcurrency);
        validateResultSetHoldability(resultSetHoldability);

        // add the statement object to the map
        StatementImpl newStatement = new StatementImpl(this, resultSetType, resultSetConcurrency);
        addStatement(newStatement);

        return newStatement;
    }

    private void addStatement(StatementImpl newStatement) throws SQLException {
        if (statements.size() >= MAX_OPEN_STATEMENTS) {
            this.close();
            throw new KublingSQLException(JDBCPlugin.Util.gs(JDBCPlugin.Event.KBL20036, MAX_OPEN_STATEMENTS));
        }
        statements.add(newStatement);
    }

    public Struct createStruct(String typeName, Object[] attributes)
            throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public CallableStatementImpl prepareCall(String sql, int resultSetType,
                                             int resultSetConcurrency, int resultSetHoldability)
            throws SQLException {
        //Check to see the connection is open
        checkConnection();

        validateResultSetType(resultSetType);
        validateResultSetConcurrency(resultSetConcurrency);
        validateResultSetHoldability(resultSetHoldability);
        validateSQL(sql);

        // add the statement object to the map
        CallableStatementImpl newStatement = new CallableStatementImpl(this, sql, resultSetType, resultSetConcurrency);
        addStatement(newStatement);
        return newStatement;
    }

    public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys)
            throws SQLException {
        return prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY,
                ResultSet.HOLD_CURSORS_OVER_COMMIT, Statement.RETURN_GENERATED_KEYS);
    }

    public PreparedStatement prepareStatement(String sql, int[] columnIndexes)
            throws SQLException {
        return prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY,
                ResultSet.HOLD_CURSORS_OVER_COMMIT, Statement.RETURN_GENERATED_KEYS);
    }

    public PreparedStatement prepareStatement(String sql, String[] columnNames)
            throws SQLException {
        return prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY,
                ResultSet.HOLD_CURSORS_OVER_COMMIT, Statement.RETURN_GENERATED_KEYS);
    }

    public void releaseSavepoint(Savepoint savepoint) throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public void rollback(Savepoint savepoint) throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public void setHoldability(int holdability) throws SQLException {
        checkConnection();
        validateResultSetHoldability(holdability);
    }

    public Savepoint setSavepoint() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public Savepoint setSavepoint(String name) throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public void setTransactionIsolation(int level) throws SQLException {
        synchronized (transactionLock) {
            checkConnection();
            if (level != TRANSACTION_READ_UNCOMMITTED && level != TRANSACTION_READ_COMMITTED
                    && level != TRANSACTION_REPEATABLE_READ && level != TRANSACTION_SERIALIZABLE) {
                throw new KublingSQLException(JDBCPlugin.Util.getString("MMConnection.Invalid_isolation", level));
            }
            if (transactionCapabilities.isPresent()
                    && !transactionCapabilities.get().supportsIsolationLevel(level)) {
                throw unsupportedTransaction("setTransactionIsolation(" + level + ")");
            }
            if (level == transactionIsolation) {
                return;
            }
            checkTransactionIdle("setTransactionIsolation");
            if (inLocalTxn || transactionXid != null) {
                throw transactionInProgress("setTransactionIsolation");
            }
            transactionIsolation = level;
        }
    }

    public void setTypeMap(Map<String, Class<?>> map) throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    Object setPassword(Object newPassword) {
        if (newPassword != null) {
            return this.connectionProps.put(KublingURL.CONNECTION.PASSWORD, newPassword);
        }
        return this.connectionProps.remove(KublingURL.CONNECTION.PASSWORD);
    }

    String getPassword() {
        Object result = this.connectionProps.get(KublingURL.CONNECTION.PASSWORD);
        if (result == null) {
            return null;
        }
        return result.toString();
    }

    @Override
    public void changeUser(String userName, String newPassword)
            throws SQLException {
        checkSnapshotSession();
        synchronized (transactionLock) {
            checkTransactionIdle("changeUser");
            if (inLocalTxn || transactionXid != null || !xaBranches.isEmpty()) {
                throw transactionInProgress("changeUser");
            }
            authenticating = true;
        }
        Object oldName;
        Object oldPassword;
        if (userName != null) {
            oldName = this.connectionProps.put(KublingURL.CONNECTION.USER_NAME, userName);
        } else {
            oldName = this.connectionProps.remove(KublingURL.CONNECTION.USER_NAME);
        }
        oldPassword = setPassword(newPassword);
        boolean authenticated = false;
        try {
            this.serverConn.authenticate();
            authenticated = true;
            Optional<TransactionScopeCapabilities> nextScope = serverConn.getTransactionScopeCapabilities();
            Optional<TransactionCapabilities> next = requestedScope == null ? serverConn.getTransactionCapabilities()
                    : nextScope.map(TransactionScopeCapabilities::getCapabilities);
            Optional<ReadOnlySnapshotCapabilities> nextSnapshot = serverConn.getReadOnlySnapshotCapabilities();
            synchronized (transactionLock) {
                checkConnection();
                if (!scopeCapabilities.equals(nextScope)) {
                    throw scopeProtocolFailure();
                }
                TransactionScopeCapabilities.requireAcceptance(requestedScope, nextScope);
                if ((transactionCapabilities.isPresent() && !transactionCapabilities.equals(next))
                        || (next.isPresent() && (next.get().supportsTransactions()
                        ? !next.get().supportsIsolationLevel(transactionIsolation)
                        : transactionIsolation != TRANSACTION_NONE))) {
                    throw new CommunicationException(JDBCPlugin.Util.getString(
                            "MMConnection.Transaction_reauthentication"));
                }
                transactionCapabilities = next;
                if (requestedScope != null) {
                    scopeSessionId = currentScopeSession();
                }
                ReadOnlySnapshotCapabilities.requireAcceptance(readOnlySnapshotRequired, nextSnapshot);
                if (readOnlySnapshotRequired && !snapshotCapabilities.equals(nextSnapshot)) {
                    throw snapshotProtocolFailure();
                }
                snapshotCapabilities = nextSnapshot;
                if (readOnlySnapshotRequired) {
                    if (serverConn.getLogonResult() == null) {
                        throw snapshotProtocolFailure();
                    }
                    snapshotSessionId = serverConn.getLogonResult().getSessionID();
                }
            }
        } catch (ConnectionException | CommunicationException | IllegalArgumentException | SQLException e) {
            Throwable failure = e instanceof IllegalArgumentException ? new CommunicationException(e,
                    JDBCPlugin.Util.getString("MMConnection.Transaction_reauthentication")) : e;
            if (authenticated || serverConn.isLocal()
                    || ExceptionUtil.getExceptionOfType(e, com.kubling.client.security.LogonException.class) == null) {
                invalidateTransaction(failure);
            }
            throw KublingSQLException.create(failure);
        } finally {
            if (!authenticated) {
                if (oldName != null) {
                    this.connectionProps.put(KublingURL.CONNECTION.USER_NAME, oldName);
                } else {
                    this.connectionProps.remove(KublingURL.CONNECTION.USER_NAME);
                }
                setPassword(oldPassword);
            }
            synchronized (transactionLock) {
                authenticating = false;
            }
        }
    }

    public void abort(Executor executor) throws SQLException {
        if (closed) {
            return;
        }
        //TODO: ensure that threads are released.  In theory they will be since close effectively cancels current executions
        close();
    }

    public int getNetworkTimeout() throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public String getSchema() {
        return null;
    }

    public void setNetworkTimeout(Executor executor, int milliseconds)
            throws SQLException {
        throw SqlUtil.createFeatureNotSupportedException();
    }

    public void setSchema(String schema) {

    }

    public Properties getPayload() {
        return payload;
    }

    public void setPayload(Properties payload) {
        this.payload = payload;
    }

    public Properties getConnectionProps() {
        return connectionProps;
    }

    void setTransactionXid(XidImpl transactionXid) {
        synchronized (transactionLock) {
            this.transactionXid = transactionXid == null ? null : copyXid(transactionXid);
            if (transactionXid != null) {
                xaBranches.put(this.transactionXid, new XaBranch(transactionIsolation));
            }
        }
    }

    public void setInLocalTxn(boolean inLocalTxn) {
        synchronized (transactionLock) {
            this.inLocalTxn = inLocalTxn;
        }
    }

    void checkCanStartTransaction() throws SQLException {
        synchronized (transactionLock) {
            checkTransactionIdle("START TRANSACTION");
            requireTransactions("START TRANSACTION");
            checkLocalTransactionOption();
            if (transactionXid != null || inLocalTxn) {
                throw transactionInProgress("START TRANSACTION");
            }
        }
    }

    void startLocalTransaction() throws SQLException {
        awaitTransaction(submitStartLocalTransaction());
    }

    ResultsFuture<?> submitStartLocalTransaction() throws SQLException {
        return submitStartLocalTransaction(null);
    }

    ResultsFuture<?> submitStartLocalTransaction(StatementImpl owner) throws SQLException {
        checkCanStartTransaction();
        setAutoCommit(false);
        return prepareRequest(null, owner);
    }

    public void saveTransactionCharacteristics() {
        synchronized (transactionLock) {
            this.savedReadOnly = this.readOnly;
            this.savedIsolationLevel = this.transactionIsolation;
        }
    }

    public void restoreTransactionCharacteristics() {
        synchronized (transactionLock) {
            if (savedReadOnly != null) {
                this.readOnly = savedReadOnly;
                this.transactionIsolation = savedIsolationLevel;
                savedReadOnly = null;
            }
        }
    }

    private KublingSQLException transactionInProgress(String operation) {
        return new KublingSQLException(JDBCPlugin.Util.getString(
                "MMStatement.Invalid_During_Transaction", operation),
                readOnlySnapshotRequired ? "25000" : SQLStates.DEFAULT);
    }

    private SQLFeatureNotSupportedException unsupportedTransaction(String operation) {
        return new SQLFeatureNotSupportedException(JDBCPlugin.Util.getString(
                "MMConnection.Transaction_not_supported", operation),
                transactionCapabilities.isPresent() || readOnlySnapshotRequired ? "0A000" : null);
    }

    private void checkTransactionIdle(String operation) throws KublingSQLException {
        checkConnection();
        if (pendingTransaction != null || authenticating) {
            throw transactionInProgress(operation);
        }
    }

    private void requireTransactions(String operation) throws SQLException {
        if (transactionCapabilities.isPresent() && !transactionCapabilities.get().supportsTransactions()) {
            throw unsupportedTransaction(operation);
        }
        checkStableLocalSession();
    }

    private void checkStableLocalSession() throws SQLException {
        if ((transactionCapabilities.isPresent() || readOnlySnapshotRequired) && serverConn.isLocal()
                && (Boolean.parseBoolean(connectionProps.getProperty(KublingURL.CONNECTION.AUTO_FAILOVER))
                || Boolean.parseBoolean(connectionProps.getProperty(KublingURL.CONNECTION.PASSTHROUGH_AUTHENTICATION))
                || connectionProps.containsKey(LocalProfile.DQP_WORK_CONTEXT))) {
            throw unsupportedTransaction("implicit embedded reauthentication");
        }
    }

    private void checkLocalTransactionOption() throws SQLException {
        if ((transactionCapabilities.isPresent() || readOnlySnapshotRequired) && isDisableLocalTxn()) {
            throw unsupportedTransaction(ExecutionProperties.DISABLE_LOCAL_TRANSACTIONS);
        }
    }

    /** Capture the selection before beginning a transaction; later setters cannot change this request. */
    ResultsFuture<?> prepareRequest(RequestMessage request) throws SQLException {
        return prepareRequest(request, null);
    }

    ResultsFuture<?> prepareRequest(RequestMessage request, StatementImpl owner) throws SQLException {
        checkSnapshotSession();
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkTransactionIdle("execute");
            checkStatementOwner(owner);
            checkStableLocalSession();
            if (request != null) {
                request.setTransactionIsolation(transactionIsolation);
            }
            boolean local = transactionXid == null && !autoCommitFlag;
            if (readOnlySnapshotRequired && !local) {
                throw new KublingSQLException("A required snapshot needs a local transaction with autocommit disabled.",
                        "25000");
            }
            if (local) {
                requireTransactions("begin");
                checkLocalTransactionOption();
            }
            if (transactionCapabilities.isPresent() && request != null) {
                boolean supported = transactionCapabilities.get().supportsTransactions();
                if ((!supported && RequestMessage.TXN_WRAP_ON.equals(request.getTxnAutoWrapMode()))
                        || (supported && !local && transactionXid == null
                        && RequestMessage.TXN_WRAP_OFF.equals(request.getTxnAutoWrapMode()))) {
                    throw unsupportedTransaction(ExecutionProperties.PROP_TXN_AUTO_WRAP + "="
                            + request.getTxnAutoWrapMode());
                }
            }
            if (!local || inLocalTxn || isDisableLocalTxn()) {
                return ResultsFuture.NULL_FUTURE;
            }
            operation = new TransactionOperation<>(value -> {
                if (readOnlySnapshotRequired) {
                    readOnlySnapshotId = snapshotCapabilities.orElseThrow().confirmBegin(value);
                }
                inLocalTxn = true;
            }, null, owner);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(dqp.begin()));
        return operation.result;
    }

    private ResultsFuture<?> finishLocalTransaction(boolean commit, boolean enableAutoCommit) throws SQLException {
        return finishLocalTransaction(commit, enableAutoCommit, null);
    }

    private ResultsFuture<?> finishLocalTransaction(boolean commit, boolean enableAutoCommit, StatementImpl owner)
            throws SQLException {
        checkSnapshotSession();
        TransactionOperation<Object> operation;
        synchronized (transactionLock) {
            checkTransactionIdle(commit ? "commit" : "rollback");
            checkStatementOwner(owner);
            if (transactionXid != null) {
                throw transactionInProgress(commit ? "commit" : "rollback");
            }
            if (!inLocalTxn) {
                if (enableAutoCommit) {
                    autoCommitFlag = true;
                }
                restoreTransactionCharacteristics();
                return ResultsFuture.NULL_FUTURE;
            }
            operation = new TransactionOperation<>(value -> {
                inLocalTxn = false;
                readOnlySnapshotId = null;
                if (enableAutoCommit) {
                    autoCommitFlag = true;
                }
                restoreTransactionCharacteristics();
            }, null, owner);
            pendingTransaction = operation;
        }
        operation.send(() -> objectFuture(commit ? dqp.commit() : dqp.rollback()));
        return operation.result;
    }

    <T> T awaitTransaction(ResultsFuture<T> future) throws SQLException {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            TransactionOperation<?> operation;
            synchronized (transactionLock) {
                operation = pendingTransaction;
            }
            if (operation != null && operation.result == future) {
                operation.complete(null, e);
            }
            throw KublingSQLException.create(e);
        } catch (ExecutionException e) {
            throw KublingSQLException.create(e.getCause());
        }
    }

    @SuppressWarnings("unchecked")
    private static ResultsFuture<Object> objectFuture(ResultsFuture<?> future) {
        return (ResultsFuture<Object>) future;
    }

    @FunctionalInterface
    interface FutureSupplier<T> {
        ResultsFuture<T> get() throws Exception;
    }

    private enum XaState { ACTIVE, ENDED, SUSPENDED, PREPARED }

    @FunctionalInterface
    private interface TransactionCompletion<T> {
        void accept(T value) throws SQLException;
    }

    private static final class XaBranch {
        private final int isolation;
        private XaState state = XaState.ACTIVE;

        private XaBranch(int isolation) {
            this.isolation = isolation;
        }
    }

    private final class TransactionOperation<T> {
        private final TransactionCompletion<T> success;
        private final XidImpl terminalXid;
        private final StatementImpl owner;
        private final DrivingFuture<T> result = new DrivingFuture<>() {
            @Override
            void driveFailed(Throwable failure) {
                complete(null, failure);
            }
        };

        private TransactionOperation(TransactionCompletion<T> success, XidImpl terminalXid) {
            this(success, terminalXid, null);
        }

        private TransactionOperation(TransactionCompletion<T> success, XidImpl terminalXid, StatementImpl owner) {
            this.success = success;
            this.terminalXid = terminalXid;
            this.owner = owner;
        }

        private void send(FutureSupplier<T> action) {
            try {
                synchronized (transactionLock) {
                    if (pendingTransaction != this) {
                        return;
                    }
                }
                ResultsFuture<T> source = Objects.requireNonNull(action.get(), "transaction future");
                result.drive(source);
                source.addCompletionListener(future -> {
                    try {
                        complete(future.get(), null);
                    } catch (Exception e) {
                        complete(null, e instanceof ExecutionException ? e.getCause() : e);
                    }
                });
            } catch (Exception e) {
                complete(null, e);
            }
        }

        private void complete(T value, Throwable failure) {
            boolean abort = false;
            synchronized (transactionLock) {
                if (pendingTransaction != this) {
                    if (failure == null) {
                        failure = transactionFailure != null ? transactionFailure
                                : new SQLException(JDBCPlugin.Util.getString("MMConnection.Cant_use_closed_connection"));
                    }
                } else {
                    pendingTransaction = null;
                    if (failure == null && closed) {
                        failure = new SQLException(JDBCPlugin.Util.getString("MMConnection.Cant_use_closed_connection"));
                    }
                    if (failure == null) {
                        try {
                            success.accept(value);
                        } catch (SQLException | RuntimeException e) {
                            failure = e;
                        }
                    }
                    if (failure != null && terminalXid != null && isConfirmedXaRollback(failure)) {
                        releaseXaBranch(terminalXid);
                    } else if (failure != null) {
                        abort = recordTransactionFailure(failure);
                    }
                }
            }
            if (abort) {
                serverConn.abort();
            }
            if (failure == null) {
                result.succeed(value);
            } else {
                result.fail(failure);
            }
        }
    }

    /** A Future must keep driving the original OIO read, including when a second RPC follows the first. */
    static class DrivingFuture<T> extends ResultsFuture<T> {
        private final AtomicBoolean completed = new AtomicBoolean();
        private volatile ResultsFuture<?> delegate;

        void drive(ResultsFuture<?> source) {
            synchronized (this) {
                delegate = source;
                notifyAll();
            }
        }

        void succeed(T value) {
            if (completed.compareAndSet(false, true)) {
                getResultsReceiver().receiveResults(value);
            }
        }

        void fail(Throwable failure) {
            if (completed.compareAndSet(false, true)) {
                getResultsReceiver().exceptionOccurred(failure);
            }
        }

        void driveFailed(Throwable failure) {
            fail(failure);
        }

        @Override
        public T get() throws InterruptedException, ExecutionException {
            try {
                return driveUntilDone(0, false);
            } catch (TimeoutException e) {
                throw new ExecutionException(e);
            }
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            return driveUntilDone(System.nanoTime() + unit.toNanos(timeout), true);
        }

        private T driveUntilDone(long deadline, boolean timed)
                throws InterruptedException, ExecutionException, TimeoutException {
            while (!isDone()) {
                long remaining = timed ? deadline - System.nanoTime() : 0;
                if (timed && remaining <= 0) {
                    throw new TimeoutException();
                }
                ResultsFuture<?> current = delegate;
                if (current != null && !current.isDone()) {
                    try {
                        if (timed) {
                            current.get(remaining, TimeUnit.NANOSECONDS);
                        } else {
                            current.get();
                        }
                    } catch (ExecutionException e) {
                        driveFailed(e.getCause());
                    }
                } else {
                    synchronized (this) {
                        if (!isDone() && current == delegate) {
                            if (timed) {
                                remaining = deadline - System.nanoTime();
                                if (remaining <= 0) {
                                    throw new TimeoutException();
                                }
                                TimeUnit.NANOSECONDS.timedWait(this, remaining);
                            } else {
                                wait();
                            }
                        }
                    }
                }
            }
            return super.get();
        }
    }

    static <T> ResultsFuture<T> after(ResultsFuture<?> first, FutureSupplier<T> next) {
        DrivingFuture<T> result = new DrivingFuture<>();
        result.drive(first);
        first.addCompletionListener(completed -> {
            try {
                completed.get();
                ResultsFuture<T> second = next.get();
                result.drive(second);
                second.addCompletionListener(future -> {
                    try {
                        result.succeed(future.get());
                    } catch (Exception e) {
                        result.fail(e instanceof ExecutionException ? e.getCause() : e);
                    }
                });
            } catch (Exception e) {
                result.fail(e instanceof ExecutionException ? e.getCause() : e);
            }
        });
        return result;
    }

    private static boolean isConfirmedXaRollback(Throwable failure) {
        XATransactionException transactionException =
                ExceptionUtil.getExceptionOfType(failure, XATransactionException.class);
        XAException xa = transactionException == null ? ExceptionUtil.getExceptionOfType(failure, XAException.class)
                : transactionException.getXAException();
        return xa != null && xa.errorCode >= XAException.XA_RBBASE && xa.errorCode <= XAException.XA_RBEND;
    }

    private void releaseXaBranch(XidImpl xid) {
        xaBranches.remove(xid);
        if (xid.equals(transactionXid)) {
            transactionXid = null;
            autoCommitFlag = true;
        }
    }

    private static XidImpl copyXid(XidImpl xid) {
        byte[] global = xid.getGlobalTransactionId();
        byte[] branch = xid.getBranchQualifier();
        return new XidImpl(xid.getFormatId(), global == null ? null : global.clone(),
                branch == null ? null : branch.clone());
    }

    private static KublingSQLException xaError(int code) {
        return KublingSQLException.create(new XATransactionException(new XAException(code)));
    }

    private void checkXaControl(String operation) throws SQLException {
        checkTransactionIdle(operation);
        if (readOnlySnapshotRequired) {
            throw new SQLFeatureNotSupportedException("Read-only snapshots do not support XA.", "0A000");
        }
        requireTransactions(operation);
        if (inLocalTxn) {
            throw transactionInProgress(operation);
        }
    }

    KublingSQLException getTransactionFailure() {
        return transactionFailure;
    }

    private void invalidateTransaction(Throwable cause) {
        TransactionOperation<?> operation;
        boolean abort;
        synchronized (transactionLock) {
            abort = recordTransactionFailure(cause);
            operation = pendingTransaction;
        }
        if (operation != null) {
            operation.complete(null, cause);
        }
        if (abort) {
            serverConn.abort();
        }
    }

    private boolean recordTransactionFailure(Throwable cause) {
        if (transactionFailure != null) {
            return false;
        }
        transactionFailure = KublingSQLException.create(new CommunicationException(cause,
                JDBCPlugin.Util.getString("MMConnection.Transaction_uncertain")));
        readOnlySnapshotId = null;
        return true;
    }

    private KublingSQLException snapshotProtocolFailure() {
        return new KublingSQLException("The accepted snapshot session or revision changed.", "08S01");
    }

    private KublingSQLException scopeProtocolFailure() {
        return new KublingSQLException("The accepted transaction scope, session or guarantees changed.", "08S01");
    }

    private String currentScopeSession() throws KublingSQLException {
        var result = serverConn.getLogonResult();
        if (result == null || result.getSessionToken() == null || result.getSessionID() == null
                || result.getSessionID().isBlank()) {
            throw scopeProtocolFailure();
        }
        return result.getSessionID();
    }

    private void checkScopeSession() throws KublingSQLException {
        boolean valid;
        synchronized (transactionLock) {
            if (requestedScope == null || scopeConfigurationFailure != null || closed || authenticating
                    || transactionFailure != null) {
                return;
            }
            try {
                valid = Objects.equals(scopeSessionId, currentScopeSession())
                        && scopeCapabilities.equals(serverConn.getTransactionScopeCapabilities());
            } catch (SQLException | IllegalArgumentException e) {
                valid = false;
            }
        }
        if (!valid) {
            invalidateTransaction(scopeProtocolFailure());
            throw transactionFailure;
        }
    }

    private void checkSnapshotSession() throws KublingSQLException {
        if (!readOnlySnapshotRequired || snapshotConfigurationFailure != null || closed || transactionFailure != null) {
            return;
        }
        boolean valid;
        try {
            synchronized (transactionLock) {
                valid = inLocalTxn == (readOnlySnapshotId != null);
            }
            valid = valid && serverConn.getLogonResult() != null
                    && Objects.equals(snapshotSessionId, serverConn.getLogonResult().getSessionID())
                    && snapshotCapabilities.equals(serverConn.getReadOnlySnapshotCapabilities());
        } catch (IllegalArgumentException e) {
            valid = false;
        }
        if (!valid) {
            invalidateTransaction(snapshotProtocolFailure());
            throw transactionFailure;
        }
    }

    boolean cancelReadOnlySnapshot() {
        synchronized (transactionLock) {
            if (!readOnlySnapshotRequired || !inLocalTxn) {
                return false;
            }
        }
        invalidateTransaction(new CommunicationException("The active snapshot was cancelled; open a new connection."));
        return true;
    }

    void readOnlySnapshotRequestFailed(Throwable cause) {
        SQLException sql = ExceptionUtil.getExceptionOfType(cause, SQLException.class);
        KublingProcessingException processing = ExceptionUtil.getExceptionOfType(cause, KublingProcessingException.class);
        if (readOnlySnapshotRequired && (ExceptionUtil.getExceptionOfType(cause, CommunicationException.class) != null
                || ExceptionUtil.getExceptionOfType(cause, com.kubling.client.security.InvalidSessionException.class)
                != null || (processing != null && SQLStates.QUERY_CANCELED.equals(processing.getCode()))
                || (sql != null && sql.getSQLState() != null && (sql.getSQLState().startsWith("08")
                || SQLStates.QUERY_CANCELED.equals(sql.getSQLState()) || "HYT00".equals(sql.getSQLState()))))) {
            invalidateTransaction(cause);
        }
    }

    private static void checkStatementOwner(StatementImpl owner) throws SQLException {
        if (owner != null && owner.isExecutionCancelled()) {
            throw new KublingSQLException(JDBCPlugin.Util.getString("MMConnection.Transaction_cancelled"));
        }
    }

    boolean cancelPendingTransaction(StatementImpl owner) {
        TransactionOperation<?> operation;
        synchronized (transactionLock) {
            operation = pendingTransaction;
            if (owner == null || operation == null || operation.owner != owner) {
                return false;
            }
        }
        operation.complete(null, new SQLException(JDBCPlugin.Util.getString("MMConnection.Transaction_uncertain")));
        return true;
    }

}
