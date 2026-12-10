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
package com.kubling.client;

import com.kubling.client.security.LogonResult;
import com.kubling.core.util.PropertiesUtils;

import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

/**
 * Optional v1 contract for a local, server-enforced read-only transaction snapshot.
 * This descriptor is not serialized. Logon uses String properties and {@link DQP#begin()}
 * acknowledges each snapshot with a {@code HashMap<String, String>}; existing framing is unchanged.
 * The independent {@link TransactionCapabilities} contract and JDBC isolation metadata are unchanged.
 *
 * <h2>Negotiation</h2>
 * The connection property {@code readOnlySnapshot} is {@code off} by default, or {@code required}.
 * The client sends {@link #CLIENT_VERSION}=1 and {@link #REQUESTED_MODE}=none or local-read-only.
 * A v1 server supplies {@link #VERSION}=1, {@link #SUPPORTED}=true or false, a nonblank opaque
 * {@link #REVISION}, and {@link #ACCEPTED_MODE}=none or local-read-only. Advertising support alone
 * does not accept a request. Missing or unknown contracts cannot satisfy a required request (0A000).
 * Malformed responses, unsolicited activation, or changes to an accepted contract are protocol errors (08S01).
 * Authentication and authorization errors retain their existing classifications.
 *
 * <h2>Server obligations</h2>
 * Only advertise support after certifying a single physical resource. Accepting the mode binds the session
 * to local read-only snapshots, independently of JDBC readOnly hints and isolation levels. Before returning
 * successfully from begin, establish one snapshot point shared by ALL admitted reads, including tables first
 * read after a concurrent commit. Enforce read-only execution and reject work outside the certified resource;
 * this contract promises neither federated snapshots nor XA. Bypass caches unless their contents are proven
 * to belong to that same snapshot. A successful begin returns {@link #beginResponse(String)} after enforcement
 * is established. A server must fail begin rather than fall back to an ordinary transaction.
 *
 * <h2>Client lifecycle</h2>
 * A required connection starts with normal JDBC autocommit enabled, but application queries require
 * {@code setAutoCommit(false)} (25000 otherwise). The first query or explicit begin waits for the begin
 * acknowledgement before dispatch. Commit/rollback end the active snapshot; the next manual transaction
 * needs another acknowledgement. Enabling autocommit commits an active transaction but never disables
 * the required mode. {@code setReadOnly(false)} is rejected (25006), and XA is unsupported (0A000).
 * Closing a logical pooled connection rolls back an unfinished local snapshot. Reuse retains the required
 * mode and revision. Physical/session close must release server snapshot resources without committing work.
 *
 * <p>Session loss cannot resume an active snapshot. Transport replacement requires a new connection;
 * explicit reauthentication is permitted only while idle and with the same accepted mode/revision.
 * Timeout/cancellation of active work invalidates the connection; no automatic retry or downgrade is allowed.
 * These client checks validate the protocol, not the physical snapshot guarantee, which requires server
 * certification. {@code setReadOnly(true)} and recognizing a JDBC isolation constant are not such evidence.
 */
public final class ReadOnlySnapshotCapabilities {
    public static final String PROPERTY = "readOnlySnapshot";
    public static final String OFF = "off";
    public static final String REQUIRED = "required";
    public static final String VERSION_1 = "1";
    public static final String NONE = "none";
    public static final String LOCAL_READ_ONLY = "local-read-only";
    public static final String CLIENT_VERSION = "kubling.jdbc.snapshot.clientVersion";
    public static final String REQUESTED_MODE = "kubling.jdbc.snapshot.requestedMode";
    public static final String VERSION = "kubling.jdbc.snapshot.version";
    public static final String SUPPORTED = "kubling.jdbc.snapshot.supported";
    public static final String REVISION = "kubling.jdbc.snapshot.revision";
    public static final String ACCEPTED_MODE = "kubling.jdbc.snapshot.acceptedMode";
    public static final String SNAPSHOT_ID = "kubling.jdbc.snapshot.snapshotId";

    private static final List<String> RESPONSE_PROPERTIES = List.of(VERSION, SUPPORTED, REVISION, ACCEPTED_MODE);
    private final boolean supported;
    private final String acceptedMode;
    private final String revision;

    public ReadOnlySnapshotCapabilities(boolean supported, String acceptedMode, String revision) {
        if (!NONE.equals(acceptedMode) && !LOCAL_READ_ONLY.equals(acceptedMode)) {
            throw invalid(ACCEPTED_MODE);
        }
        if ((!supported && LOCAL_READ_ONLY.equals(acceptedMode)) || revision == null || revision.isBlank()) {
            throw invalid(REVISION + "/" + SUPPORTED);
        }
        this.supported = supported;
        this.acceptedMode = acceptedMode;
        this.revision = revision;
    }

    public static boolean isRequired(Properties properties) {
        Objects.requireNonNull(properties, "properties");
        Object raw = properties.get(PROPERTY);
        if (raw != null && !(raw instanceof String)) {
            throw invalid(PROPERTY);
        }
        return switch (properties.getProperty(PROPERTY, OFF)) {
            case OFF -> false;
            case REQUIRED -> true;
            default -> throw invalid(PROPERTY);
        };
    }

    /** Copies properties, consuming the local option and stripping response fields, including inherited defaults. */
    public static Properties offer(Properties properties) {
        boolean required = isRequired(properties);
        Properties result = PropertiesUtils.clone(properties);
        result.remove(PROPERTY);
        RESPONSE_PROPERTIES.forEach(result::remove);
        result.remove(SNAPSHOT_ID);
        result.setProperty(CLIENT_VERSION, VERSION_1);
        result.setProperty(REQUESTED_MODE, required ? LOCAL_READ_ONLY : NONE);
        return result;
    }

    public static boolean isOfferedBy(Properties properties) {
        return properties != null && VERSION_1.equals(properties.getProperty(CLIENT_VERSION));
    }

    public static boolean isRequestedBy(Properties properties) {
        return isOfferedBy(properties) && LOCAL_READ_ONLY.equals(properties.getProperty(REQUESTED_MODE));
    }

    public static Optional<ReadOnlySnapshotCapabilities> parse(LogonResult result) {
        if (result == null) {
            return Optional.empty();
        }
        Object version = result.getProperty(VERSION);
        if (version == null) {
            if (RESPONSE_PROPERTIES.stream().anyMatch(key -> result.getProperty(key) != null)) {
                throw invalid(VERSION);
            }
            return Optional.empty();
        }
        if (!(version instanceof String value) || !value.matches("[1-9][0-9]*")) {
            throw invalid(VERSION);
        }
        if (!VERSION_1.equals(value)) {
            return Optional.empty();
        }
        Object supported = result.getProperty(SUPPORTED);
        if (!"true".equals(supported) && !"false".equals(supported)) {
            throw invalid(SUPPORTED);
        }
        return Optional.of(new ReadOnlySnapshotCapabilities("true".equals(supported),
                string(result.getProperty(ACCEPTED_MODE), ACCEPTED_MODE),
                string(result.getProperty(REVISION), REVISION)));
    }

    public static void requireAcceptance(boolean required, Optional<ReadOnlySnapshotCapabilities> response)
            throws SQLException {
        boolean accepted = response.filter(ReadOnlySnapshotCapabilities::isAccepted).isPresent();
        if (required && !accepted) {
            throw new SQLFeatureNotSupportedException("The server did not accept the required read-only snapshot.",
                    "0A000");
        }
        if (!required && accepted) {
            throw protocolError("Unrequested read-only snapshot activation.");
        }
    }

    /** Server helper: advertise only certified capabilities, with explicit acceptance of a client request. */
    public void writeTo(LogonResult result) {
        result.addProperty(VERSION, VERSION_1);
        result.addProperty(SUPPORTED, Boolean.toString(supported));
        result.addProperty(REVISION, revision);
        result.addProperty(ACCEPTED_MODE, acceptedMode);
    }

    /**
     * Server helper for begin after the physical snapshot has been established.
     * The opaque identifier describes the server snapshot and must never be treated as a resume token.
     */
    public Map<String, String> beginResponse(String snapshotId) {
        if (!isAccepted()) {
            throw new IllegalStateException("The read-only snapshot mode was not accepted.");
        }
        string(snapshotId, SNAPSHOT_ID);
        Map<String, String> result = new HashMap<>();
        result.put(VERSION, VERSION_1);
        result.put(ACCEPTED_MODE, acceptedMode);
        result.put(REVISION, revision);
        result.put(SNAPSHOT_ID, snapshotId);
        return result;
    }

    public String confirmBegin(Object response) throws SQLException {
        if (!(response instanceof Map<?, ?> map) || !isAccepted()
                || !VERSION_1.equals(map.get(VERSION)) || !acceptedMode.equals(map.get(ACCEPTED_MODE))
                || !revision.equals(map.get(REVISION))
                || !(map.get(SNAPSHOT_ID) instanceof String id) || id.isBlank()) {
            throw protocolError("Invalid read-only snapshot begin acknowledgement.");
        }
        return id;
    }

    public boolean isSupported() {
        return supported;
    }

    public boolean isAccepted() {
        return LOCAL_READ_ONLY.equals(acceptedMode);
    }

    public String getAcceptedMode() {
        return acceptedMode;
    }

    public String getRevision() {
        return revision;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ReadOnlySnapshotCapabilities capabilities && supported == capabilities.supported
                && acceptedMode.equals(capabilities.acceptedMode) && revision.equals(capabilities.revision);
    }

    @Override
    public int hashCode() {
        return Objects.hash(supported, acceptedMode, revision);
    }

    private static String string(Object value, String key) {
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        throw invalid(key);
    }

    private static IllegalArgumentException invalid(String key) {
        return new IllegalArgumentException("Invalid read-only snapshot property: " + key);
    }

    private static SQLException protocolError(String message) {
        return new SQLNonTransientConnectionException(message, "08S01");
    }
}
