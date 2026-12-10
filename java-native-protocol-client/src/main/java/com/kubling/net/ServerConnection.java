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

package com.kubling.net;

import com.kubling.client.TransactionCapabilities;
import com.kubling.client.TransactionScopeCapabilities;
import com.kubling.client.ReadOnlySnapshotCapabilities;
import com.kubling.client.security.LogonResult;

import java.util.Optional;

public interface ServerConnection {

    int PING_INTERVAL = 120000;

    <T> T getService(Class<T> iface);

    void close();

    /**
     * Aborts the transport without attempting a protocol logoff. This is used
     * when a request times out while its bytes are still being written.
     */
    default void abort() {
        close();
    }

    boolean isOpen(long msToTest);

    LogonResult getLogonResult();

    /**
     * Returns the session/VDB guarantees, or empty when no common contract was
     * negotiated. Existing implementations can expose the descriptor through
     * their logon result without implementing a new abstract SPI method.
     *
     * @throws IllegalArgumentException if a local implementation publishes a malformed descriptor
     */
    default Optional<TransactionCapabilities> getTransactionCapabilities() {
        return TransactionCapabilities.parse(getLogonResult());
    }

    /** Accepted scope only; the global v1 descriptor remains available independently. */
    default Optional<TransactionScopeCapabilities> getTransactionScopeCapabilities() {
        return TransactionScopeCapabilities.parse(getLogonResult());
    }

    /** Optional snapshot descriptor; this does not establish a physical snapshot or imply a JDBC isolation level. */
    default Optional<ReadOnlySnapshotCapabilities> getReadOnlySnapshotCapabilities() {
        return ReadOnlySnapshotCapabilities.parse(getLogonResult());
    }

    boolean isSameInstance(ServerConnection conn) throws CommunicationException;

    void authenticate() throws ConnectionException, CommunicationException;

    boolean supportsContinuous();

    boolean isLocal();

    String getServerVersion();

}
