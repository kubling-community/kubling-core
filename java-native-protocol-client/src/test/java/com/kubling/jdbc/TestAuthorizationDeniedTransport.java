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

import com.kubling.client.ResultsMessage;
import com.kubling.client.security.KublingSecurityException;
import com.kubling.client.security.LogonException;
import com.kubling.client.util.ExceptionHolder;
import com.kubling.client.util.ExceptionUtil;
import com.kubling.core.AuthorizationDeniedException;
import com.kubling.core.KublingComponentException;
import com.kubling.core.KublingException;
import com.kubling.core.KublingProcessingException;
import com.kubling.core.KublingRuntimeException;
import com.kubling.core.util.ExternalizeUtil;
import com.kubling.core.util.ObjectInputStreamWithClassloader;
import com.kubling.net.CommunicationException;
import com.kubling.net.ConnectionException;
import com.kubling.net.socket.Message;
import com.kubling.netty.handler.codec.serialization.CompactObjectInputStream;
import com.kubling.netty.handler.codec.serialization.CompactObjectOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.security.auth.login.LoginException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serial;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class TestAuthorizationDeniedTransport {
    private static final String CODE = "KBL30492";
    private static final String MESSAGE = "outer validation diagnostic";
    private static int blockedInitializations;
    private static int blockedConstructions;

    @Test
    void testDirectAndWrappedClassificationKeepsContainerDiagnostics() {
        AuthorizationDeniedException denied = new AuthorizationDeniedException("leaf diagnostic");
        denied.setCode("KBL777");
        KublingSQLException direct = KublingSQLException.create(denied);
        assertEquals("42501", direct.getSQLState());
        assertEquals(denied.getMessage(), direct.getMessage());
        assertEquals("KBL777", direct.getKublingCode());
        assertEquals(777, direct.getErrorCode());

        KublingProcessingException container = container(denied);
        assertContainer(container, KublingSQLException.create(container));
        assertContainer(container, KublingSQLException.create(new KublingRuntimeException(container)));
        KublingSQLException customMessage = KublingSQLException.create(container, "custom outer message");
        assertEquals("custom outer message", customMessage.getMessage());
        assertEquals("42501", customMessage.getSQLState());
        assertEquals(CODE, customMessage.getKublingCode());
        assertEquals(30492, customMessage.getErrorCode());
    }

    @Test
    void testTypedSignalOverridesSQLStateWithoutChangingContainerVendorCode() {
        SQLException container = new SQLException("SQL container", "50000", 30492,
                new AuthorizationDeniedException("leaf diagnostic"));
        KublingSQLException copy = KublingSQLException.create(container);
        assertEquals("42501", copy.getSQLState());
        assertEquals(container.getMessage(), copy.getMessage());
        assertEquals(30492, copy.getErrorCode());
        assertSame(container, copy.getCause());
        assertEquals("50000", container.getSQLState());

        AuthorizationDeniedException denied = new AuthorizationDeniedException("leaf diagnostic");
        denied.initCause(new SQLException("inner SQL detail", "50000", 17));
        KublingProcessingException outer = container(denied);
        assertContainer(outer, KublingSQLException.create(outer));
    }

    @Test
    void testExistingKublingSQLExceptionIsCopiedOnlyWhenReclassificationIsNeeded() {
        KublingProcessingException container = container(null);
        KublingSQLException original = KublingSQLException.create(container);
        assertEquals("50000", original.getSQLState());
        container.initCause(new AuthorizationDeniedException("leaf diagnostic"));

        KublingSQLException copy = KublingSQLException.create(original);
        assertNotSame(original, copy);
        assertEquals("42501", copy.getSQLState());
        assertEquals(original.getMessage(), copy.getMessage());
        assertEquals(CODE, copy.getKublingCode());
        assertEquals(30492, copy.getErrorCode());
        assertEquals("50000", original.getSQLState());
        assertSame(copy, KublingSQLException.create(copy));
        assertEquals("42501", KublingSQLException.create(original, "custom message").getSQLState());
    }

    @Test
    void testSanitizationRetainsTypeAndCodesWhileRemovingMessages() {
        for (boolean preserveStack : new boolean[]{true, false}) {
            KublingProcessingException original = container(new AuthorizationDeniedException("private leaf detail"));
            KublingProcessingException sanitized = assertInstanceOf(KublingProcessingException.class,
                    ExceptionUtil.sanitize(original, preserveStack));
            assertNotSame(original, sanitized);
            assertEquals(CODE, sanitized.getMessage());
            assertEquals(CODE, sanitized.getCode());
            AuthorizationDeniedException signal = assertInstanceOf(AuthorizationDeniedException.class,
                    sanitized.getCause());
            assertNull(signal.getMessage());
            assertContainer(sanitized, KublingSQLException.create(sanitized));
            if (preserveStack) {
                assertArrayEquals(original.getStackTrace(), sanitized.getStackTrace());
            } else {
                assertEquals(0, sanitized.getStackTrace().length);
                assertEquals(0, signal.getStackTrace().length);
            }
        }
    }

    @Test
    void testCompactExceptionHolderFullAndFallbackPaths() throws Exception {
        for (boolean fallback : new boolean[]{false, true}) {
            AuthorizationDeniedException denied = new AuthorizationDeniedException("leaf diagnostic");
            Throwable direct = roundTrip(denied, fallback);
            assertInstanceOf(AuthorizationDeniedException.class, direct);
            assertEquals("42501", KublingSQLException.create(direct).getSQLState());
            KublingProcessingException original = container(denied);
            KublingProcessingException copy = assertInstanceOf(KublingProcessingException.class,
                    roundTrip(original, fallback));
            assertInstanceOf(AuthorizationDeniedException.class, copy.getCause());
            assertContainer(copy, KublingSQLException.create(copy));
            if (!fallback) {
                assertEquals(original.getMessage(), copy.getMessage());
            } else {
                assertTrue(copy.getMessage().contains(original.getMessage()));
            }
        }
    }

    @Test
    void testSanitizedAndUnknownEngineWrappersSurviveCompactTransport() throws Exception {
        for (boolean sanitize : new boolean[]{false, true}) {
            for (boolean fallback : new boolean[]{false, true}) {
                UnknownEngineException original = new UnknownEngineException(MESSAGE);
                original.setCode(CODE);
                original.initCause(new AuthorizationDeniedException("leaf diagnostic"));
                assertThrows(ClassNotFoundException.class,
                        () -> ObjectInputStreamWithClassloader.checkClass(original.getClass().getName()));
                Throwable input = sanitize ? ExceptionUtil.sanitize(original, false) : original;
                KublingProcessingException copy = assertInstanceOf(KublingProcessingException.class,
                        roundTrip(input, fallback));
                assertEquals(KublingProcessingException.class, copy.getClass());
                assertEquals(UnknownEngineException.class.getName(), copy.getOriginalType());
                assertTrue(copy.getMessage().contains(input.getMessage()));
                assertInstanceOf(AuthorizationDeniedException.class, copy.getCause());
                assertContainer(copy, KublingSQLException.create(copy));
            }
        }
    }

    @Test
    void testResultMessageExceptionUsesSameTypedSignal() throws Exception {
        ResultsMessage original = new ResultsMessage();
        original.setException(container(new AuthorizationDeniedException("denied")));
        ResultsMessage copy = assertInstanceOf(ResultsMessage.class, compactRoundTrip(original));
        assertInstanceOf(AuthorizationDeniedException.class, copy.getException().getCause());
        assertContainer(copy.getException(), KublingSQLException.create(copy.getException()));
    }

    @Test
    void testCodeClassNameAndMessageAloneDoNotClassifyAuthorizationDenial() throws Exception {
        for (KublingProcessingException original : List.of(container(null),
                new KublingSecurityException("42501 AuthorizationDeniedException permission denied"),
                new UnknownEngineException("access denied"))) {
            original.setCode(CODE);
            original.setOriginalType("com.kubling.api.exception.query.QueryValidatorException");
            assertEquals("50000", KublingSQLException.create(original).getSQLState());
            for (boolean fallback : new boolean[]{false, true}) {
                assertEquals("50000", KublingSQLException.create(roundTrip(original, fallback)).getSQLState());
                assertEquals("50000", KublingSQLException.create(roundTrip(
                        ExceptionUtil.sanitize(original, false), fallback)).getSQLState());
            }
        }
        SQLException ordinary = new SQLException("ordinary validation", "50000", 30492);
        assertEquals("50000", KublingSQLException.create(ordinary).getSQLState());
    }

    @Test
    void testAuthenticationSyntaxValidationAndTransportClassificationsAreUnchanged() throws Exception {
        Object[][] cases = {
                {new LogonException(new LoginException("authentication rejected")), "28000"},
                {new KublingProcessingException("ordinary validation"), "50000"},
                {new KublingComponentException("component failure"), "38000"},
                {new CommunicationException("transport failure"), "08S01"},
                {new ConnectionException("connection failure"), "08001"}
        };
        for (Object[] entry : cases) {
            Throwable original = (Throwable) entry[0];
            String expected = (String) entry[1];
            assertEquals(expected, KublingSQLException.create(original).getSQLState());
            assertEquals(expected, KublingSQLException.create(roundTrip(original, false)).getSQLState());
            assertEquals(expected, KublingSQLException.create(roundTrip(
                    ExceptionUtil.sanitize(original, false), true)).getSQLState());
        }
        SQLException syntax = new SQLException("syntax error", "42601", 12);
        KublingSQLException direct = KublingSQLException.create(syntax);
        KublingSQLException wrapped = KublingSQLException.create(new KublingProcessingException(syntax));
        assertEquals("42601", direct.getSQLState());
        assertEquals("42601", wrapped.getSQLState());
        assertEquals(12, wrapped.getErrorCode());
        assertSame(direct, KublingSQLException.create(direct));
    }

    @Test
    void testSQLExceptionStateAloneStillDoesNotSurviveHolderFallback() throws Exception {
        KublingProcessingException oldPattern = container(new SQLException("denied", "42501"));
        assertEquals("42501", KublingSQLException.create(oldPattern).getSQLState());
        assertEquals("50000", KublingSQLException.create(roundTrip(oldPattern, false)).getSQLState());
        assertEquals("50000", KublingSQLException.create(roundTrip(oldPattern, true)).getSQLState());
    }

    @Test
    void testRejectedRemoteClassIsNotInitializedOrConstructed() throws Exception {
        String blockedName = UnregisteredRemoteException.class.getName();
        assertThrows(ClassNotFoundException.class, () -> ObjectInputStreamWithClassloader.checkClass(blockedName));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            ExternalizeUtil.writeList(out, List.of(blockedName, KublingProcessingException.class.getName()));
            out.writeObject(MESSAGE);
            out.writeObject(new StackTraceElement[0]);
            out.writeObject(CODE);
            out.writeObject(new ExceptionHolder(new AuthorizationDeniedException("denied"), true));
            out.writeObject(null);
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            ExceptionHolder holder = new ExceptionHolder();
            holder.readExternal(in);
            KublingProcessingException copy = assertInstanceOf(KublingProcessingException.class, holder.getException());
            assertEquals(KublingProcessingException.class, copy.getClass());
            assertEquals(blockedName, copy.getOriginalType());
            assertContainer(copy, KublingSQLException.create(copy));
        }
        assertEquals(0, blockedInitializations);
        assertEquals(0, blockedConstructions);
    }

    @Test
    void testUnknownWrapperReallyRequiresFallbackAndExistingUidsAreUnchanged() throws Exception {
        UnknownEngineException original = new UnknownEngineException(MESSAGE);
        original.initCause(new AuthorizationDeniedException("denied"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(original);
        }
        try (ObjectInputStreamWithClassloader in = new ObjectInputStreamWithClassloader(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            assertThrows(ClassNotFoundException.class, in::readObject);
        }
        assertEquals(4806584403379350586L, ObjectStreamClass.lookup(ExceptionHolder.class).getSerialVersionUID());
        assertEquals(3672305321346173922L, ObjectStreamClass.lookup(KublingSQLException.class).getSerialVersionUID());
        assertEquals(-4013536109023540872L,
                ObjectStreamClass.lookup(KublingProcessingException.class).getSerialVersionUID());
    }

    private static KublingProcessingException container(Throwable cause) {
        KublingProcessingException result = new KublingProcessingException(MESSAGE);
        result.setCode(CODE);
        if (cause != null) {
            result.initCause(cause);
        }
        return result;
    }

    private static void assertContainer(KublingException container, KublingSQLException result) {
        assertEquals("42501", result.getSQLState());
        assertEquals(container.getMessage(), result.getMessage());
        assertEquals(CODE, result.getKublingCode());
        assertEquals(30492, result.getErrorCode());
    }

    private static Throwable roundTrip(Throwable value, boolean fallback) throws Exception {
        Message envelope = new Message();
        envelope.setMessageKey(123L);
        envelope.setContents(new ExceptionHolder(value, fallback));
        Message copy = assertInstanceOf(Message.class, compactRoundTrip(envelope));
        assertEquals(123L, copy.getMessageKey());
        return assertInstanceOf(ExceptionHolder.class, copy.getContents()).getException();
    }

    private static Object compactRoundTrip(Object value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()),
                TestAuthorizationDeniedTransport.class.getClassLoader())) {
            return in.readObject();
        }
    }

    /** Simulates an engine exception that is deliberately absent from the Core payload allowlist. */
    public static final class UnknownEngineException extends KublingProcessingException {
        @Serial
        private static final long serialVersionUID = 1L;

        public UnknownEngineException(String message) {
            super(message);
        }
    }

    public static final class UnregisteredRemoteException extends KublingProcessingException {
        @Serial
        private static final long serialVersionUID = 1L;

        static {
            blockedInitializations++;
        }

        public UnregisteredRemoteException(String message) {
            super(message);
            blockedConstructions++;
        }
    }
}
