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

import com.kubling.client.security.ILogon;
import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.core.util.AccessibleBufferedInputStream;
import com.kubling.core.util.ObjectInputStreamWithClassloader;
import com.kubling.core.util.UnitTestUtil;
import com.kubling.net.ServerConnection;
import com.kubling.net.socket.Message;
import com.kubling.net.socket.ServiceInvocationStruct;
import com.kubling.netty.handler.codec.serialization.CompactObjectInputStream;
import com.kubling.netty.handler.codec.serialization.ObjectDecoderInputStream;
import com.kubling.netty.handler.codec.serialization.ObjectEncoderOutputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class TestTransactionCapabilities {

    @Test
    public void testAllSupportedLevelSetsAndDefaults() {
        int[] levels = {1, 2, 4, 8};
        for (int mask = 1; mask < 16; mask++) {
            Set<Integer> selected = new HashSet<>();
            for (int level : levels) {
                if ((mask & level) != 0) {
                    selected.add(level);
                }
            }
            for (int defaultLevel : selected) {
                TransactionCapabilities original = new TransactionCapabilities(true, selected, defaultLevel, "vdb:1");
                LogonResult response = result(original);
                TransactionCapabilities copy = TransactionCapabilities.parse(response).orElseThrow();
                assertEquals(original, copy);
                assertEquals(original.hashCode(), copy.hashCode());
                assertEquals(defaultLevel, copy.getDefaultIsolation());
                assertEquals(selected, copy.getIsolationLevels());
                for (int level : levels) {
                    assertEquals(selected.contains(level), copy.supportsIsolationLevel(level));
                }
                assertFalse(copy.supportsIsolationLevel(Connection.TRANSACTION_NONE));
                assertFalse(copy.supportsIsolationLevel(3));
            }
        }
    }

    @Test
    public void testNoTransactionsIsDifferentFromUnknown() {
        assertTrue(TransactionCapabilities.parse(new LogonResult()).isEmpty());
        assertTrue(TransactionCapabilities.parse(null).isEmpty());
        TransactionCapabilities none = new TransactionCapabilities(false, Set.of(), Connection.TRANSACTION_NONE, "r1");
        TransactionCapabilities copy = TransactionCapabilities.parse(result(none)).orElseThrow();
        assertEquals(none, copy);
        assertFalse(copy.supportsTransactions());
        assertTrue(copy.getIsolationLevels().isEmpty());
        assertEquals(Connection.TRANSACTION_NONE, copy.getDefaultIsolation());
    }

    @Test
    public void testDescriptorCopiesItsLevelSet() {
        Set<Integer> levels = new HashSet<>(Set.of(1, 2));
        TransactionCapabilities capabilities = new TransactionCapabilities(true, levels, 2, "opaque revision");
        levels.clear();
        assertEquals(Set.of(1, 2), capabilities.getIsolationLevels());
        assertThrows(UnsupportedOperationException.class, () -> capabilities.getIsolationLevels().clear());
        assertEquals("opaque revision", capabilities.getRevision());
    }

    @Test
    public void testConstructorRejectsInconsistentDescriptors() {
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(true, Set.of(), 2, "r"));
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(true, Set.of(2), 8, "r"));
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(false, Set.of(2), 0, "r"));
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(false, Set.of(), 2, "r"));
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(true, Set.of(0, 2), 2, "r"));
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(true, Set.of(2, 3), 2, "r"));
        assertThrows(IllegalArgumentException.class, () -> new TransactionCapabilities(true, Set.of(2), 2, " \t"));
        assertThrows(NullPointerException.class, () -> new TransactionCapabilities(true, null, 2, "r"));
        assertThrows(NullPointerException.class, () -> new TransactionCapabilities(true, Set.of(2), 2, null));
    }

    @Test
    public void testUnknownVersionsAndUnrelatedPropertiesDoNotAdvertiseCapabilities() {
        LogonResult unrelated = new LogonResult();
        unrelated.addProperty("other.server.feature", "true");
        assertTrue(TransactionCapabilities.parse(unrelated).isEmpty());
        for (String version : List.of("2", "100", "9999999999999999999999999999")) {
            LogonResult future = new LogonResult();
            future.addProperty(TransactionCapabilities.VERSION, version);
            future.addProperty(TransactionCapabilities.SUPPORTED, "unknown future semantics");
            assertTrue(TransactionCapabilities.parse(future).isEmpty());
        }
    }

    @Test
    public void testPartialAndInvalidVersionHeadersAreRejected() {
        LogonResult partial = new LogonResult();
        partial.addProperty(TransactionCapabilities.SUPPORTED, "true");
        assertInvalid(partial, TransactionCapabilities.VERSION);
        for (Object value : List.of(1, true, "", "0", "01", " 1", "1 ", "v1")) {
            LogonResult response = valid();
            response.addProperty(TransactionCapabilities.VERSION, value);
            assertInvalid(response, TransactionCapabilities.VERSION);
        }
    }

    @Test
    public void testV1RequiresEveryFieldToBeAString() {
        for (String key : List.of(TransactionCapabilities.SUPPORTED, TransactionCapabilities.ISOLATION_LEVELS,
                TransactionCapabilities.DEFAULT_ISOLATION, TransactionCapabilities.REVISION)) {
            for (Object value : new Object[]{null, 2, true, Set.of(2)}) {
                LogonResult response = valid();
                response.addProperty(key, value);
                assertInvalid(response, key);
            }
        }
    }

    @Test
    public void testLevelListMustBeCanonicalAndConsistent() {
        for (String value : List.of("", "0", "3", "-1", "02", "+2", "2,", ",2", "2,2", "8,2",
                "2, 8", "2 8", "2,2147483648", "1,2,4,8,2")) {
            LogonResult response = valid();
            response.addProperty(TransactionCapabilities.ISOLATION_LEVELS, value);
            assertThrows(IllegalArgumentException.class, () -> TransactionCapabilities.parse(response), value);
        }
        for (String value : List.of("TRUE", "False", " true", "1", "")) {
            LogonResult response = valid();
            response.addProperty(TransactionCapabilities.SUPPORTED, value);
            assertInvalid(response, TransactionCapabilities.SUPPORTED);
        }
        for (String value : List.of("0", "1", "3", "02", "+2", " 2", "2147483648")) {
            LogonResult response = valid();
            response.addProperty(TransactionCapabilities.DEFAULT_ISOLATION, value);
            assertInvalid(response, TransactionCapabilities.DEFAULT_ISOLATION);
        }
        LogonResult unsupported = valid();
        unsupported.addProperty(TransactionCapabilities.SUPPORTED, "false");
        assertInvalid(unsupported, TransactionCapabilities.SUPPORTED);
        LogonResult blankRevision = valid();
        blankRevision.addProperty(TransactionCapabilities.REVISION, "\t ");
        assertInvalid(blankRevision, TransactionCapabilities.REVISION);
    }

    @Test
    public void testOfferIsACopyAndDoesNotTrustCallerCapabilities() {
        Properties defaults = new Properties();
        defaults.setProperty("user", "inherited-user");
        defaults.setProperty(TransactionCapabilities.REVISION, "untrusted");
        Properties supplied = new Properties(defaults);
        supplied.setProperty(TransactionCapabilities.CLIENT_VERSION, "999");
        supplied.setProperty(TransactionCapabilities.VERSION, "1");
        supplied.setProperty(TransactionCapabilities.SUPPORTED, "true");
        supplied.setProperty(TransactionCapabilities.ISOLATION_LEVELS, "8");
        supplied.setProperty(TransactionCapabilities.DEFAULT_ISOLATION, "8");
        Object payload = new Object();
        supplied.put("trustedPayload", payload);

        Properties offered = TransactionCapabilities.offer(supplied);

        assertTrue(TransactionCapabilities.isOfferedBy(offered));
        assertEquals("inherited-user", offered.getProperty("user"));
        assertSame(payload, offered.get("trustedPayload"));
        for (String key : List.of(TransactionCapabilities.VERSION, TransactionCapabilities.SUPPORTED,
                TransactionCapabilities.ISOLATION_LEVELS, TransactionCapabilities.DEFAULT_ISOLATION,
                TransactionCapabilities.REVISION)) {
            assertNull(offered.getProperty(key));
        }
        assertEquals("999", supplied.getProperty(TransactionCapabilities.CLIENT_VERSION));
        assertEquals("untrusted", supplied.getProperty(TransactionCapabilities.REVISION));
        assertEquals("true", supplied.getProperty(TransactionCapabilities.SUPPORTED));
        assertFalse(TransactionCapabilities.isOfferedBy(supplied));
        assertFalse(TransactionCapabilities.isOfferedBy(null));
    }

    @Test
    public void testOfferAndResponseUseTheExistingCompactProtocol() throws Exception {
        Properties credentials = new Properties();
        credentials.setProperty("user", "test-user");
        Message request = new Message();
        request.setContents(new ServiceInvocationStruct(
                new Object[]{TransactionCapabilities.offer(credentials)}, "logon", ILogon.class));
        Message decodedRequest = roundTrip(request);
        ServiceInvocationStruct invocation = (ServiceInvocationStruct) decodedRequest.getContents();
        Properties received = (Properties) invocation.args[0];
        assertTrue(TransactionCapabilities.isOfferedBy(received));
        assertEquals("test-user", received.getProperty("user"));

        Message response = new Message();
        response.setContents(valid());
        Message decodedResponse = roundTrip(response);
        LogonResult logon = assertInstanceOf(LogonResult.class, decodedResponse.getContents());
        assertEquals(TransactionCapabilities.parse(valid()), TransactionCapabilities.parse(logon));
        assertEquals("266", logon.getSessionID());
    }

    /*
     * Regenerate logonresult-26.6.compact with the released 26.6 client/common-core JARs,
     * Java 21 and -Duser.timezone=UTC to retain the old writer's format:
     *
     * LogonResult result = new LogonResult(new SessionToken(266, "legacy-user"), "legacy-vdb", "legacy-cluster");
     * result.addProperty("legacy.marker", "legacy");
     * try (var out = new com.kubling.netty.handler.codec.serialization.CompactObjectOutputStream(
     *         new java.io.FileOutputStream("logonresult-26.6.compact"))) {
     *     out.writeObject(result);
     * }
     *
     * This SessionToken constructor uses a zeroed test secret. The fixture has no transaction descriptor.
     * SHA-256:
     * kubling-client-26.6.jar: 17c1b11dc60ecb977aaa7e16c73e7d5d0333ab89d933a09889c71ae2857267dd
     * kubling-common-core-26.6.jar: 5df90dd825570c51c21fcbabbd6a10e5b8bca624de1fefaf9d1284e9c847b248
     * logonresult-26.6.compact: 4208e81d76f8467cb67e5b74f8e4e8f764cef792cb22075fa42b2d5827e6f753
     */
    @Test
    public void testLegacy26_6LogonFixtureIsUnknown() throws Exception {
        try (CompactObjectInputStream in = new CompactObjectInputStream(new FileInputStream(
                UnitTestUtil.getTestDataFile("logonresult-26.6.compact")), getClass().getClassLoader())) {
            LogonResult result = assertInstanceOf(LogonResult.class, in.readObject());
            assertEquals("legacy-vdb", result.getVdbName());
            assertEquals("266", result.getSessionID());
            assertEquals("legacy-user", result.getUserName());
            assertEquals("legacy", result.getProperty("legacy.marker"));
            assertTrue(TransactionCapabilities.parse(result).isEmpty());
        }
        assertEquals(4481443514871448269L, ObjectStreamClass.lookup(LogonResult.class).getSerialVersionUID());
    }

    @Test
    public void testDescriptorIsNotAWireType() {
        assertFalse(Serializable.class.isAssignableFrom(TransactionCapabilities.class));
        assertThrows(ClassNotFoundException.class,
                () -> ObjectInputStreamWithClassloader.checkClass(TransactionCapabilities.class.getName()));
    }

    @Test
    public void testServerConnectionAddsOnlyADefaultMethod() {
        ServerConnection connection = mock(ServerConnection.class, CALLS_REAL_METHODS);
        when(connection.getLogonResult()).thenReturn(new LogonResult());
        assertTrue(connection.getTransactionCapabilities().isEmpty());
        LogonResult logon = valid();
        when(connection.getLogonResult()).thenReturn(logon);
        assertEquals(TransactionCapabilities.parse(logon), connection.getTransactionCapabilities());
    }

    private static void assertInvalid(LogonResult result, String key) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TransactionCapabilities.parse(result));
        assertTrue(failure.getMessage().contains(key), failure.getMessage());
    }

    private static LogonResult valid() {
        return result(new TransactionCapabilities(true, Set.of(2, 8), 2, "vdb:1"));
    }

    private static LogonResult result(TransactionCapabilities capabilities) {
        LogonResult result = new LogonResult(new SessionToken(266, "test-user"), "test-vdb", "test-cluster");
        capabilities.writeTo(result);
        return result;
    }

    private Message roundTrip(Message message) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectEncoderOutputStream out = new ObjectEncoderOutputStream(new DataOutputStream(bytes), 512)) {
            out.writeObject(message);
        }
        assertFalse(new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1)
                .contains(TransactionCapabilities.class.getName()));
        try (ObjectDecoderInputStream in = new ObjectDecoderInputStream(
                new AccessibleBufferedInputStream(new ByteArrayInputStream(bytes.toByteArray()), 8192),
                getClass().getClassLoader(), 1024 * 1024)) {
            return (Message) in.readObject();
        }
    }
}
