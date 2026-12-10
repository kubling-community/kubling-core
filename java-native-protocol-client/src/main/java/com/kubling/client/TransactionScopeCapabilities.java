/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.client;

import com.kubling.client.security.LogonResult;
import com.kubling.core.util.PropertiesUtils;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

/**
 * Optional v1 contract binding a connection to a server-defined transaction scope.
 * This immutable descriptor is not serialized: only String properties in the existing logon exchange are used.
 * {@link TransactionCapabilities} v1 retains its session/VDB meaning; a scope's effective guarantees do not
 * change that global descriptor. Neither this contract nor READ_COMMITTED implies a coherent snapshot or
 * SERIALIZABLE. The independent readOnlySnapshot contract must be accepted separately when requested.
 *
 * <h2>Negotiation and errors</h2>
 * The connection-only property {@code transactionScope} requests an opaque, case-sensitive nonblank ID.
 * Absence preserves ordinary v1/legacy behavior. The request creates no capability or permission.
 * The client sends {@link #CLIENT_VERSION}=1 and, only when requested, {@link #REQUESTED_ID}=the ID.
 * Client response claims (including defaults) are stripped; the local option is not sent as an execution option.
 *
 * <p>Acceptance requires {@link #VERSION}=1, {@link #ACCEPTED}=true, {@link #ID}=the exact requested ID,
 * and {@link #REVISION}, {@link #SUPPORTED}, {@link #ISOLATION_LEVELS}, {@link #DEFAULT_ISOLATION}.
 * Those four fields use the same grammar/consistency rules as TransactionCapabilities v1: nonblank revision,
 * true with nonempty distinct ascending levels from 1,2,4,8 and a default in that set, or false with empty
 * levels and default 0. A required transactional scope needs true; false fails with 0A000.
 * Explicit rejection supplies only version=1 and accepted=false. Missing, rejected, or unknown-version
 * contracts cannot satisfy a required scope (0A000). Malformed/partial v1 responses, unsolicited acceptance,
 * an incorrect accepted ID, or changes after acceptance fail with 08S01. Invalid local options fail with HY024.
 * Authentication/authorization retain their existing typed errors (28000/42501); scope never bypasses RBAC.
 *
 * <h2>Lifetime</h2>
 * The accepted ID, revision and complete effective guarantees are fixed for the physical connection.
 * JDBC metadata and transaction selection use those effective guarantees only for that connection.
 * Unsupported isolation selections fail rather than substituting a weaker level. Changing Properties,
 * execution options, or DataSource settings cannot retarget an existing physical connection.
 * Logical pool close/reborrow retains the scope; pools must partition physical connections by scope configuration.
 * Wrappers/derived handles cannot claim a different scope on the same server session.
 *
 * <p>No session/transport replacement or operation retry may resume a selected connection transparently.
 * Explicit reauthentication is permitted only while idle, without pending XA branches, after accepting exactly
 * the same scope/guarantees and preserving the selected isolation. A new session ID is recorded only after
 * validation; unexpected session, revision or guarantee changes invalidate the connection.
 * Ordinary commit/rollback, timeout/cancel and cleanup rules remain in force; selecting a scope does not
 * activate readOnlySnapshot lifecycle rules or create a new XA guarantee.
 *
 * <h2>Server obligations</h2>
 * Before accepting, authenticate/authorize the session, resolve the admitted resources and certify their
 * effective guarantees. Bind the scope to the authenticated session for its lifetime and enforce it on all
 * execution paths, including procedures, scripts, metadata, cached plans/results and XA. Never trust later
 * client Properties or execution options as scope/capability claims. Do not silently access excluded resources,
 * weaken isolation, or replace a lost transaction. Invalidate the session when certified guarantees change.
 * The revision must identify the admitted resources and certified policy. Global v1 fields must remain honest
 * for unscoped connections; a certified subset does not certify the full VDB.
 *
 * <p>Existing begin/commit/rollback and XA RPCs/layouts are unchanged. Retain the branch's original scope
 * context durably at XA start and preserve authorized recovery/resolution through another connection after
 * logical/physical close. Do not require the original session to remain alive, nor rewrite prepared ownership
 * when policy revisions change. New client tests validate this contract, not physical isolation; the engine
 * and resource implementation must independently certify the advertised guarantees.
 */
public final class TransactionScopeCapabilities {
    public static final String PROPERTY = "transactionScope";
    public static final String VERSION_1 = "1";
    public static final String CLIENT_VERSION = "kubling.jdbc.tx.scope.clientVersion";
    public static final String REQUESTED_ID = "kubling.jdbc.tx.scope.requestedId";
    public static final String VERSION = "kubling.jdbc.tx.scope.version";
    public static final String ACCEPTED = "kubling.jdbc.tx.scope.accepted";
    public static final String ID = "kubling.jdbc.tx.scope.id";
    public static final String REVISION = "kubling.jdbc.tx.scope.revision";
    public static final String SUPPORTED = "kubling.jdbc.tx.scope.supported";
    public static final String ISOLATION_LEVELS = "kubling.jdbc.tx.scope.isolationLevels";
    public static final String DEFAULT_ISOLATION = "kubling.jdbc.tx.scope.defaultIsolation";

    private static final List<String> GUARANTEES = List.of(SUPPORTED, ISOLATION_LEVELS, DEFAULT_ISOLATION, REVISION);
    private static final List<String> V1_GUARANTEES = List.of(TransactionCapabilities.SUPPORTED,
            TransactionCapabilities.ISOLATION_LEVELS, TransactionCapabilities.DEFAULT_ISOLATION,
            TransactionCapabilities.REVISION);
    private static final List<String> RESPONSE_FIELDS = List.of(VERSION, ACCEPTED, ID,
            SUPPORTED, ISOLATION_LEVELS, DEFAULT_ISOLATION, REVISION);
    private final String id;
    private final TransactionCapabilities capabilities;

    public TransactionScopeCapabilities(String id, TransactionCapabilities capabilities) {
        this.id = nonblank(id);
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
    }

    public static String requestedId(Properties properties) {
        Objects.requireNonNull(properties, "properties");
        Object raw = properties.get(PROPERTY);
        if (raw != null && !(raw instanceof String)) {
            throw invalid();
        }
        String id = properties.getProperty(PROPERTY);
        return id == null ? null : nonblank(id);
    }

    public static Properties offer(Properties properties) {
        return offer(properties, requestedId(properties));
    }

    /** Uses the connection's captured request rather than mutable caller properties during reauthentication. */
    public static Properties offer(Properties properties, String requestedId) {
        Properties result = PropertiesUtils.clone(Objects.requireNonNull(properties, "properties"));
        RESPONSE_FIELDS.forEach(result::remove);
        result.remove(PROPERTY);
        result.remove(REQUESTED_ID);
        result.setProperty(CLIENT_VERSION, VERSION_1);
        if (requestedId != null) {
            result.setProperty(REQUESTED_ID, nonblank(requestedId));
        }
        return result;
    }

    public static boolean isOfferedBy(Properties properties) {
        return properties != null && VERSION_1.equals(properties.getProperty(CLIENT_VERSION));
    }

    public static Optional<TransactionScopeCapabilities> parse(LogonResult result) {
        if (result == null) {
            return Optional.empty();
        }
        Object version = result.getProperty(VERSION);
        if (version == null) {
            if (RESPONSE_FIELDS.stream().anyMatch(key -> result.getProperty(key) != null)) {
                throw invalid();
            }
            return Optional.empty();
        }
        if (!(version instanceof String value) || !value.matches("[1-9][0-9]*")) {
            throw invalid();
        }
        if (!VERSION_1.equals(value)) {
            return Optional.empty();
        }
        Object accepted = result.getProperty(ACCEPTED);
        if ("false".equals(accepted)) {
            if (result.getProperty(ID) != null || GUARANTEES.stream().anyMatch(k -> result.getProperty(k) != null)) {
                throw invalid();
            }
            return Optional.empty();
        }
        if (!"true".equals(accepted) || !(result.getProperty(ID) instanceof String id)) {
            throw invalid();
        }
        LogonResult effective = new LogonResult();
        effective.addProperty(TransactionCapabilities.VERSION, VERSION_1);
        for (int i = 0; i < GUARANTEES.size(); i++) {
            effective.addProperty(V1_GUARANTEES.get(i), result.getProperty(GUARANTEES.get(i)));
        }
        return Optional.of(new TransactionScopeCapabilities(id, TransactionCapabilities.parse(effective).orElseThrow()));
    }

    public static void requireAcceptance(String request, Optional<TransactionScopeCapabilities> response)
            throws SQLException {
        if (request == null) {
            if (response.isPresent()) {
                throw new SQLNonTransientConnectionException("Unrequested transaction scope acceptance.", "08S01");
            }
            return;
        }
        if (response.isEmpty()) {
            throw new SQLFeatureNotSupportedException("The server did not accept the required transaction scope.",
                    "0A000");
        }
        if (!request.equals(response.get().id)) {
            throw new SQLNonTransientConnectionException("The accepted transaction scope differs from the request.",
                    "08S01");
        }
        if (!response.get().capabilities.supportsTransactions()) {
            throw new SQLFeatureNotSupportedException("The required scope does not support transactions.", "0A000");
        }
    }

    /** Server helper, after certification/authorization and only for a matching explicit request. */
    public void writeTo(LogonResult result) {
        result.addProperty(VERSION, VERSION_1);
        result.addProperty(ACCEPTED, "true");
        result.addProperty(ID, id);
        LogonResult effective = new LogonResult();
        capabilities.writeTo(effective);
        for (int i = 0; i < GUARANTEES.size(); i++) {
            result.addProperty(GUARANTEES.get(i), effective.getProperty(V1_GUARANTEES.get(i)));
        }
    }

    /** Writes a rejection to a fresh logon result, without any accepted-scope fields. */
    public static void writeRejectionTo(LogonResult result) {
        result.addProperty(VERSION, VERSION_1);
        result.addProperty(ACCEPTED, "false");
    }

    public String getId() {
        return id;
    }

    public String getRevision() {
        return capabilities.getRevision();
    }

    public TransactionCapabilities getCapabilities() {
        return capabilities;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TransactionScopeCapabilities scope && id.equals(scope.id)
                && capabilities.equals(scope.capabilities);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, capabilities);
    }

    private static String nonblank(String value) {
        if (value == null || value.isBlank()) {
            throw invalid();
        }
        return value;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid transaction scope contract or option.");
    }
}
