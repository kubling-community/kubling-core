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

import java.sql.Connection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Immutable transaction guarantees advertised by the engine for a session/VDB.
 * This object is not serialized: only its String properties are carried in
 * {@link LogonResult}. An absent descriptor means unknown capabilities, not
 * an engine without transaction support. The engine is responsible for
 * establishing and enforcing every advertised guarantee.
 */
public final class TransactionCapabilities {

    public static final String VERSION_1 = "1";
    public static final String CLIENT_VERSION = "kubling.jdbc.tx.clientVersion";
    public static final String VERSION = "kubling.jdbc.tx.version";
    public static final String SUPPORTED = "kubling.jdbc.tx.supported";
    public static final String ISOLATION_LEVELS = "kubling.jdbc.tx.isolationLevels";
    public static final String DEFAULT_ISOLATION = "kubling.jdbc.tx.defaultIsolation";
    public static final String REVISION = "kubling.jdbc.tx.revision";

    private static final List<String> RESPONSE_PROPERTIES =
            List.of(VERSION, SUPPORTED, ISOLATION_LEVELS, DEFAULT_ISOLATION, REVISION);
    private static final Set<Integer> SELECTABLE_LEVELS = Set.of(
            Connection.TRANSACTION_READ_UNCOMMITTED, Connection.TRANSACTION_READ_COMMITTED,
            Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE);

    private final boolean transactionsSupported;
    private final Set<Integer> isolationLevels;
    private final int defaultIsolation;
    private final String revision;

    /**
     * Creates a descriptor after the engine has established its guarantees.
     * The default must be an advertised level, or TRANSACTION_NONE when
     * transactions are not supported and the level set is empty.
     *
     * @throws IllegalArgumentException if the descriptor is inconsistent
     * @throws NullPointerException if levels or revision is null
     */
    public TransactionCapabilities(
            boolean transactionsSupported,
            Set<Integer> isolationLevels,
            int defaultIsolation,
            String revision) {
        Objects.requireNonNull(isolationLevels, "isolationLevels");
        Objects.requireNonNull(revision, "revision");
        if (revision.isBlank()) {
            throw invalid(REVISION, "must be non-blank");
        }
        for (Integer level : isolationLevels) {
            if (level == null || !SELECTABLE_LEVELS.contains(level)) {
                throw invalid(ISOLATION_LEVELS, "must contain only 1, 2, 4 or 8");
            }
        }
        if (transactionsSupported) {
            if (isolationLevels.isEmpty() || !isolationLevels.contains(defaultIsolation)) {
                throw invalid(DEFAULT_ISOLATION, "must belong to the non-empty advertised level set");
            }
        } else if (!isolationLevels.isEmpty() || defaultIsolation != Connection.TRANSACTION_NONE) {
            throw invalid(SUPPORTED, "false requires an empty level set and default isolation 0");
        }
        this.transactionsSupported = transactionsSupported;
        this.isolationLevels = Set.copyOf(isolationLevels);
        this.defaultIsolation = defaultIsolation;
        this.revision = revision;
    }

    /**
     * Copies logon properties, offers v1 and removes client-supplied response
     * fields. This does not enable any capability. The original properties,
     * including their defaults and non-String values, are left intact.
     */
    public static Properties offer(Properties properties) {
        Properties result = PropertiesUtils.clone(Objects.requireNonNull(properties, "properties"));
        RESPONSE_PROPERTIES.forEach(result::remove);
        result.setProperty(CLIENT_VERSION, VERSION_1);
        return result;
    }

    /** Whether the client offers v1; the engine must also establish its guarantees. */
    public static boolean isOfferedBy(Properties properties) {
        return properties != null && VERSION_1.equals(properties.getProperty(CLIENT_VERSION));
    }

    /**
     * Parses the server response. Missing descriptors and unknown versions
     * return empty. A partial response or malformed v1 is rejected rather
     * than being treated as an old server.
     *
     * @throws IllegalArgumentException if the response is malformed
     */
    public static Optional<TransactionCapabilities> parse(LogonResult result) {
        if (result == null) {
            return Optional.empty();
        }
        Object version = result.getProperty(VERSION);
        if (version == null) {
            if (RESPONSE_PROPERTIES.stream().anyMatch(key -> result.getProperty(key) != null)) {
                throw invalid(VERSION, "is required in a capability response");
            }
            return Optional.empty();
        }
        if (!(version instanceof String value) || !value.matches("[1-9][0-9]*")) {
            throw invalid(VERSION, "must be a positive decimal version String");
        }
        if (!VERSION_1.equals(value)) {
            return Optional.empty();
        }

        String supported = property(result, SUPPORTED);
        if (!"true".equals(supported) && !"false".equals(supported)) {
            throw invalid(SUPPORTED, "must be true or false");
        }
        String levels = property(result, ISOLATION_LEVELS);
        Set<Integer> parsedLevels = new TreeSet<>();
        if (!levels.isEmpty()) {
            int previous = 0;
            for (String token : levels.split(",", -1)) {
                int level = integer(token, ISOLATION_LEVELS);
                if (!SELECTABLE_LEVELS.contains(level) || level <= previous) {
                    throw invalid(ISOLATION_LEVELS, "must contain distinct ascending levels from 1, 2, 4, 8");
                }
                parsedLevels.add(level);
                previous = level;
            }
        }
        return Optional.of(new TransactionCapabilities(Boolean.parseBoolean(supported), parsedLevels,
                integer(property(result, DEFAULT_ISOLATION), DEFAULT_ISOLATION), property(result, REVISION)));
    }

    /**
     * Writes only Strings into the existing property map. Call during logon
     * result construction, after verifying the client offer and engine/VDB
     * guarantees, before publishing the result to other threads.
     */
    public void writeTo(LogonResult result) {
        Objects.requireNonNull(result, "result");
        result.addProperty(VERSION, VERSION_1);
        result.addProperty(SUPPORTED, Boolean.toString(transactionsSupported));
        result.addProperty(ISOLATION_LEVELS, isolationLevels.stream().sorted()
                .map(String::valueOf).collect(Collectors.joining(",")));
        result.addProperty(DEFAULT_ISOLATION, Integer.toString(defaultIsolation));
        result.addProperty(REVISION, revision);
    }

    public boolean supportsTransactions() {
        return transactionsSupported;
    }

    /** Tests a logical JDBC guarantee, not a physical snapshot implementation. */
    public boolean supportsIsolationLevel(int level) {
        return isolationLevels.contains(level);
    }

    public Set<Integer> getIsolationLevels() {
        return isolationLevels;
    }

    public int getDefaultIsolation() {
        return defaultIsolation;
    }

    public String getRevision() {
        return revision;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TransactionCapabilities capabilities
                && transactionsSupported == capabilities.transactionsSupported
                && defaultIsolation == capabilities.defaultIsolation
                && isolationLevels.equals(capabilities.isolationLevels)
                && revision.equals(capabilities.revision);
    }

    @Override
    public int hashCode() {
        return Objects.hash(transactionsSupported, isolationLevels, defaultIsolation, revision);
    }

    private static String property(LogonResult result, String key) {
        if (result.getProperty(key) instanceof String value) {
            return value;
        }
        throw invalid(key, "must be a String");
    }

    private static int integer(String value, String key) {
        try {
            int result = Integer.parseInt(value);
            if (Integer.toString(result).equals(value)) {
                return result;
            }
        } catch (NumberFormatException e) {
            // Report the property, without echoing untrusted values.
        }
        throw invalid(key, "must be a canonical decimal integer");
    }

    private static IllegalArgumentException invalid(String key, String expectation) {
        return new IllegalArgumentException("Invalid transaction capabilities: " + key + " " + expectation);
    }
}
