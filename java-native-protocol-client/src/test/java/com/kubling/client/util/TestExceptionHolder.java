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

package com.kubling.client.util;

import com.kubling.client.SourceWarning;
import com.kubling.client.ProcedureErrorInstructionException;
import com.kubling.client.security.LogonException;
import com.kubling.core.ExecutionDiagnosticException;
import com.kubling.core.KublingException;
import com.kubling.core.KublingProcessingException;
import com.kubling.core.KublingRuntimeException;
import com.kubling.core.crypto.CryptoException;
import com.kubling.core.types.TransformationException;
import com.kubling.core.util.ObjectInputStreamWithClassloader;
import com.kubling.core.util.ReflectionHelper;
import com.kubling.core.util.UnitTestUtil;
import com.kubling.netty.handler.codec.serialization.CompactObjectInputStream;
import com.kubling.netty.handler.codec.serialization.CompactObjectOutputStream;
import com.kubling.jdbc.KublingSQLWarning;
import com.kubling.jdbc.KublingSQLException;
import com.kubling.jdbc.PartialResultsWarning;
import com.kubling.net.CommunicationException;
import com.kubling.net.ConnectionException;
import com.kubling.net.socket.SingleInstanceCommunicationException;
import org.junit.jupiter.api.Test;

import javax.security.auth.login.LoginException;
import javax.transaction.xa.XAException;
import java.io.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("nls")
public class TestExceptionHolder {

    private static final AtomicInteger blockedInitializations = new AtomicInteger();
    private static final AtomicInteger blockedConstructions = new AtomicInteger();
    private static final AtomicInteger objectInitializations = new AtomicInteger();
    private static final AtomicInteger objectConstructions = new AtomicInteger();

    public static final class BlockedException extends Exception {
        static {
            blockedInitializations.incrementAndGet();
        }

        public BlockedException(String message) {
            super(message);
            blockedConstructions.incrementAndGet();
        }
    }

    public static final class RegisteredNonThrowable {
        static {
            objectInitializations.incrementAndGet();
        }

        public RegisteredNonThrowable(String message) {
            objectConstructions.incrementAndGet();
        }
    }

    public static final class RegisteredException extends Exception {
        public RegisteredException(String message) {
            super(message);
        }
    }

    @Test
    public void testBlockedExceptionIsNotInitializedOrConstructed() throws Exception {
        assertThrows(ClassNotFoundException.class,
                () -> ObjectInputStreamWithClassloader.checkClass(BlockedException.class.getName()));

        Throwable result = readFallback(List.of(BlockedException.class.getName()), null);

        KublingRuntimeException diagnostic = assertInstanceOf(KublingRuntimeException.class, result);
        assertTrue(diagnostic.getMessage().contains(BlockedException.class.getName()));
        assertEquals("REMOTE_TEST", diagnostic.getCode());
        assertEquals(0, blockedInitializations.get());
        assertEquals(0, blockedConstructions.get());
    }

    @Test
    public void testRegisteredNonThrowableIsNotInitializedOrConstructed() throws Exception {
        ObjectInputStreamWithClassloader.registerSafeClass(RegisteredNonThrowable.class);

        Throwable result = readFallback(List.of(RegisteredNonThrowable.class.getName()), null);

        assertInstanceOf(KublingRuntimeException.class, result);
        assertEquals(0, objectInitializations.get());
        assertEquals(0, objectConstructions.get());
    }

    @Test
    public void testRegisteredCustomExceptionAndNestedCause() throws Exception {
        ObjectInputStreamWithClassloader.registerSafeClass(RegisteredException.class);

        Throwable result = readFallback(List.of(RegisteredException.class.getName()),
                new ExceptionHolder(new LoginException("nested authentication diagnostic"), true));

        assertInstanceOf(RegisteredException.class, result);
        assertInstanceOf(LoginException.class, result.getCause());
        assertEquals("remoteMethod", result.getStackTrace()[0].getMethodName());
    }

    @Test
    public void testUnknownExceptionRetainsAllowedSuperclassClassification() throws Exception {
        Throwable result = readFallback(
                List.of("unavailable.CustomLogonException", LogonException.class.getName()), null);

        LogonException logon = assertInstanceOf(LogonException.class, result);
        assertEquals("unavailable.CustomLogonException", logon.getOriginalType());
        assertEquals("REMOTE_TEST", logon.getCode());
    }

    @Test
    public void testProtocolExceptionFallbackKeepsConcreteTypes() throws Exception {
        for (Class<? extends Throwable> type : List.of(CryptoException.class, TransformationException.class,
                CommunicationException.class, ConnectionException.class, SingleInstanceCommunicationException.class,
                ProcedureErrorInstructionException.class, KublingSQLException.class, KublingSQLWarning.class,
                PartialResultsWarning.class, XAException.class)) {
            Throwable original = type.getConstructor(String.class).newInstance("protocol diagnostic");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
                out.writeObject(new ExceptionHolder(original, true));
            }
            try (CompactObjectInputStream in = new CompactObjectInputStream(
                    new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
                Throwable copy = ((ExceptionHolder) in.readObject()).getException();
                assertEquals(type, copy.getClass());
            }
        }
    }

    private Throwable readFallback(List<String> names, ExceptionHolder cause) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            com.kubling.core.util.ExternalizeUtil.writeList(out, names);
            out.writeObject("remote diagnostic");
            out.writeObject(new StackTraceElement[]{new StackTraceElement("Remote", "remoteMethod", "Remote.java", 12)});
            out.writeObject("REMOTE_TEST");
            out.writeObject(cause);
            out.writeObject(null);
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            ExceptionHolder holder = new ExceptionHolder();
            holder.readExternal(in);
            return holder.getException();
        }
    }

    @Test
    public void testLogonExceptionFallbackAfterRejectedSerializedCause() throws Exception {
        LogonException exception = new LogonException(new LoginException("authentication rejected"));
        exception.setCode("AUTH_TEST");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(exception);
        }
        try (ObjectInputStream in = new ObjectInputStreamWithClassloader(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            ClassNotFoundException failure = assertThrows(ClassNotFoundException.class, in::readObject);
            assertEquals("Blocked class: javax.security.auth.login.LoginException", failure.getMessage());
        }

        assertLogonFallback(exception, false);
    }

    @Test
    public void testLogonExceptionFallbackWithoutSerializedBlock() throws Exception {
        LogonException exception = new LogonException(new LoginException("authentication rejected"));
        exception.setCode("AUTH_TEST");

        assertLogonFallback(exception, true);
    }

    @Test
    public void testSanitizedLogonExceptionRetainsType() {
        LogonException exception = new LogonException(new LoginException("authentication rejected"));
        exception.setCode("AUTH_TEST");

        LogonException copy = assertInstanceOf(LogonException.class, ExceptionUtil.sanitize(exception, true));

        assertEquals(exception.getCode(), copy.getCode());
        assertInstanceOf(LoginException.class, copy.getCause());
        assertArrayEquals(exception.getStackTrace(), copy.getStackTrace());
    }

    private void assertLogonFallback(LogonException exception, boolean nested) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            out.writeObject(new ExceptionHolder(exception, nested));
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            ExceptionHolder holder = (ExceptionHolder) in.readObject();
            LogonException copy = assertInstanceOf(LogonException.class, holder.getException());
            assertEquals(exception.getCode(), copy.getCode());
            assertEquals(LogonException.class.getName(), copy.getOriginalType());
            assertInstanceOf(LoginException.class, copy.getCause());
            assertArrayEquals(exception.getStackTrace(), copy.getStackTrace());
        }
    }

    @Test
    public void testVersion26_6LogonExceptionCompatibility() throws Exception {
        // Written by unmodified kubling-client 26.6 with LogonException(LoginException).
        String encoded =
                "rO0ABXNyACdjb20ua3VibGluZy5jbGllbnQudXRpbC5FeGNlcHRpb25Ib2xkZXJCtGsMalvsOgwAAHhwdwQAAAAEdAAqY29t"
                + "Lmt1YmxpbmcuY2xpZW50LnNlY3VyaXR5LkxvZ29uRXhjZXB0aW9udAA0Y29tLmt1YmxpbmcuY2xpZW50LnNlY3VyaXR5Lkt1"
                + "YmxpbmdTZWN1cml0eUV4Y2VwdGlvbnQAK2NvbS5rdWJsaW5nLmNvcmUuS3VibGluZ1Byb2Nlc3NpbmdFeGNlcHRpb250ACFj"
                + "b20ua3VibGluZy5jb3JlLkt1YmxpbmdFeGNlcHRpb250AC1BVVRIX1RFU1RfMjZfNiBsZWdhY3kgYXV0aGVudGljYXRpb24g"
                + "cmVqZWN0ZWR1cgAeW0xqYXZhLmxhbmcuU3RhY2tUcmFjZUVsZW1lbnQ7AkYqPDz9IjkCAAB4cAAAAAB0AA5BVVRIX1RFU1Rf"
                + "MjZfNnNxAH4AAHcEAAAAAnQAKGphdmF4LnNlY3VyaXR5LmF1dGgubG9naW4uTG9naW5FeGNlcHRpb250ACZqYXZhLnNlY3Vy"
                + "aXR5LkdlbmVyYWxTZWN1cml0eUV4Y2VwdGlvbnQAHmxlZ2FjeSBhdXRoZW50aWNhdGlvbiByZWplY3RlZHVxAH4ABwAAAABw"
                + "cHB4dXIAAltCrPMX+AYIVOACAAB4cAAAAvus7QAFc3IAKmNvbS5rdWJsaW5nLmNsaWVudC5zZWN1cml0eS5Mb2dvbkV4Y2Vw"
                + "dGlvbsLWUVe6N1sbAgAAeHIANGNvbS5rdWJsaW5nLmNsaWVudC5zZWN1cml0eS5LdWJsaW5nU2VjdXJpdHlFeGNlcHRpb24I"
                + "o7DPy4xJ7QIAAHhyACtjb20ua3VibGluZy5jb3JlLkt1YmxpbmdQcm9jZXNzaW5nRXhjZXB0aW9uyE0OLGhyyXgCAAB4cgAh"
                + "Y29tLmt1YmxpbmcuY29yZS5LdWJsaW5nRXhjZXB0aW9u1ecZpIaU/C4CAAFMAARjb2RldAASTGphdmEvbGFuZy9TdHJpbmc7"
                + "eHIAE2phdmEubGFuZy5FeGNlcHRpb27Q/R8+GjscxAIAAHhyABNqYXZhLmxhbmcuVGhyb3dhYmxl1cY1Jzl3uMsDAARMAAVj"
                + "YXVzZXQAFUxqYXZhL2xhbmcvVGhyb3dhYmxlO0wADWRldGFpbE1lc3NhZ2VxAH4ABFsACnN0YWNrVHJhY2V0AB5bTGphdmEv"
                + "bGFuZy9TdGFja1RyYWNlRWxlbWVudDtMABRzdXBwcmVzc2VkRXhjZXB0aW9uc3QAEExqYXZhL3V0aWwvTGlzdDt4cHNyAChq"
                + "YXZheC5zZWN1cml0eS5hdXRoLmxvZ2luLkxvZ2luRXhjZXB0aW9uvxCG9XXf1RgCAAB4cgAmamF2YS5zZWN1cml0eS5HZW5l"
                + "cmFsU2VjdXJpdHlFeGNlcHRpb24MavYmsrAVpQIAAHhxAH4ABXEAfgANdAAebGVnYWN5IGF1dGhlbnRpY2F0aW9uIHJlamVj"
                + "dGVkdXIAHltMamF2YS5sYW5nLlN0YWNrVHJhY2VFbGVtZW50OwJGKjw8/SI5AgAAeHAAAAAAc3IAH2phdmEudXRpbC5Db2xs"
                + "ZWN0aW9ucyRFbXB0eUxpc3R6uBe0PKee3gIAAHhweHEAfgAOdXEAfgAPAAAAAHEAfgASeHQADkFVVEhfVEVTVF8yNl82eA==";
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(
                Base64.getDecoder().decode(encoded)))) {
            ExceptionHolder holder = (ExceptionHolder) in.readObject();
            LogonException exception = assertInstanceOf(LogonException.class, holder.getException());
            assertEquals("AUTH_TEST_26_6", exception.getCode());
            assertInstanceOf(LoginException.class, exception.getCause());
            assertEquals("Remote javax.security.auth.login.LoginException: legacy authentication rejected",
                    exception.getCause().getMessage());
        }
    }

    private static final class CustomStream extends ObjectOutputStream {
        final AtomicInteger count = new AtomicInteger();

        private CustomStream(OutputStream out)
                throws IOException {
            super(out);
            this.enableReplaceObject(true);
        }

        @Override
        protected Object replaceObject(Object obj) throws IOException {
            if (obj instanceof ExceptionHolder) {
                count.incrementAndGet();
            }
            return super.replaceObject(obj);
        }
    }

    @SuppressWarnings("all")
    public static class BadException extends KublingProcessingException {
        private Object obj;

        public BadException(String msg) {
            super(msg);
        }

        public BadException(Object obj) {
            this.obj = obj;
        }
    }

    @Test
    public void testDeserializationUnknownException() throws Exception {
        ObjectInputStreamWithClassloader.registerSafeClass(BadException.class);
        ClassLoader cl = new URLClassLoader(new URL[]{UnitTestUtil.getTestDataFile("test.jar").toURI().toURL()});
        Object obj = ReflectionHelper.create("test.Test", null, cl);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ObjectOutputStream oos = new ObjectOutputStream(baos);
        oos.writeObject(new ExceptionHolder(new BadException(obj)));
        oos.flush();

        ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()));
        ExceptionHolder holder = (ExceptionHolder) ois.readObject();
        assertInstanceOf(BadException.class, holder.getException());
        assertEquals("Remote com.kubling.client.util.TestExceptionHolder$BadException: null",
                holder.getException().getMessage());
    }


    @SuppressWarnings("all")
    public static class BadException2 extends KublingProcessingException {
        public BadException2(String msg) {
            super(msg);
        }

        public BadException2(Throwable e, String msg) {
            super(e, msg);
        }
    }

    @Test
    public void testDeserializationUnknownChildException() throws Exception {
        ObjectInputStreamWithClassloader.registerSafeClass(BadException2.class);
        ClassLoader cl = new URLClassLoader(new URL[]{UnitTestUtil.getTestDataFile("test.jar").toURI().toURL()});
        Exception obj = (Exception) ReflectionHelper.create("test.UnknownException", null, cl);
        obj.initCause(new SQLException("something bad happended"));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ObjectOutputStream oos = new ObjectOutputStream(baos);
        oos.writeObject(new ExceptionHolder(new BadException2(obj, "I have foreign exception embedded in me")));
        oos.flush();

        ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()));
        ExceptionHolder holder = (ExceptionHolder) ois.readObject();
        Throwable e = holder.getException();
        assertInstanceOf(BadException2.class, e);
        assertEquals("Remote com.kubling.client.util.TestExceptionHolder$BadException2: I have foreign exception embedded in me",
                e.getMessage());

        e = e.getCause();
        assertInstanceOf(KublingRuntimeException.class, e);

        e = e.getCause();
        assertInstanceOf(SQLException.class, e);

        assertEquals("Remote java.sql.SQLException: something bad happended", e.getMessage());
    }

    @Test
    public void testSQLExceptionChain() throws Exception {
        ClassLoader cl = new URLClassLoader(new URL[]{UnitTestUtil.getTestDataFile("test.jar").toURI().toURL()});
        Exception obj = (Exception) ReflectionHelper.create("test.UnknownException", null, cl);
        SQLException se = new SQLException("something bad happened", obj);

        SQLException next = se;
        for (int i = 0; i < 10; i++) {
            SQLException se1 = new SQLException("something else bad happened", obj);
            next.setNextException(se1);
            next = se1;
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CustomStream oos = new CustomStream(baos);
        oos.writeObject(new ExceptionHolder(se, false));
        oos.flush();

        assertEquals(22, oos.count.get());

        ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()));
        ExceptionHolder holder = (ExceptionHolder) ois.readObject();
        Throwable e = holder.getException();
        assertInstanceOf(SQLException.class, e);
        assertEquals("Remote java.sql.SQLException: something bad happened", e.getMessage());

        assertInstanceOf(KublingRuntimeException.class, e.getCause());

        e = ((SQLException) e).getNextException();
        assertInstanceOf(SQLException.class, e);

        assertEquals("Remote java.sql.SQLException: something else bad happened", e.getMessage());

        int count = 0;
        while ((e = ((SQLException) e).getNextException()) != null) {
            count++;
        }
        assertEquals(9, count);
    }

    @Test
    public void testDeserializationUnknownChildException2() throws Exception {
        ClassLoader cl = new URLClassLoader(new URL[]{UnitTestUtil.getTestDataFile("test.jar").toURI().toURL()});
        ArrayList<String> args = new ArrayList<>();
        args.add("Unknown Exception");
        Exception obj = (Exception) ReflectionHelper.create("test.UnknownException", args, cl);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ObjectOutputStream oos = new ObjectOutputStream(baos);
        oos.writeObject(new ExceptionHolder(obj));
        oos.flush();

        ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()));
        ExceptionHolder holder = (ExceptionHolder) ois.readObject();
        Throwable e = holder.getException();
        assertInstanceOf(KublingRuntimeException.class, e);
        assertEquals("Remote test.UnknownException: Unknown Exception", e.getMessage());
    }

    @Test
    public void testDeserializationNotSerializable() throws Exception {
        Exception ex = new KublingException() {
        };

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ObjectOutputStream oos = new ObjectOutputStream(baos);
        oos.writeObject(new ExceptionHolder(ex));
        oos.flush();

        ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()));
        ExceptionHolder holder = (ExceptionHolder) ois.readObject();
        Throwable e = holder.getException();
        assertInstanceOf(KublingException.class, e);
    }

    @Test
    public void testSourceWarningWithDiagnosticCause() throws Exception {
        ExecutionDiagnosticException diagnostic = new ExecutionDiagnosticException(
                "SOURCE_UNAVAILABLE", "one target is unavailable", "target-1", false);
        SourceWarning warning = new SourceWarning("model-1", "connector-1", diagnostic, true);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new ExceptionHolder(warning));
        }
        ExceptionHolder holder;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            holder = (ExceptionHolder) in.readObject();
        }

        SourceWarning copy = assertInstanceOf(SourceWarning.class, holder.getException());
        assertEquals("model-1", copy.getModelName());
        assertEquals("connector-1", copy.getConnectorBindingName());
        assertTrue(copy.isPartialResultsError());
        ExecutionDiagnosticException cause =
                assertInstanceOf(ExecutionDiagnosticException.class, copy.getCause());
        assertEquals("SOURCE_UNAVAILABLE", cause.getCode());
        assertEquals("one target is unavailable", cause.getMessage());
        assertEquals("target-1", cause.getTarget());
        assertFalse(cause.isRetryable());
    }

    @Test
    public void testSourceWarningWithUnknownCause() throws Exception {
        Exception unknown;
        try (URLClassLoader classLoader = new URLClassLoader(
                new URL[]{UnitTestUtil.getTestDataFile("test.jar").toURI().toURL()})) {
            unknown = (Exception) ReflectionHelper.create(
                    "test.UnknownException", List.of("Unknown Exception"), classLoader);
        }

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new ExceptionHolder(new SourceWarning("x", "y", unknown, true)));
        }

        ExceptionHolder holder;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            holder = (ExceptionHolder) in.readObject();
        }
        SourceWarning warning = assertInstanceOf(SourceWarning.class, holder.getException());
        assertEquals("y", warning.getConnectorBindingName());
        assertEquals("x", warning.getModelName());
        assertTrue(warning.isPartialResultsError());
        KublingRuntimeException cause = assertInstanceOf(KublingRuntimeException.class, warning.getCause());
        assertEquals("Remote test.UnknownException: Unknown Exception", cause.getMessage());
    }

    @Test
    public void testVersion26_2SourceWarningCompatibility() throws Exception {
        // Written by kubling-client 26.2. Add a new versioned fixture for a future compatibility boundary.
        ExceptionHolder holder;
        try (ObjectInputStream in = new ObjectInputStream(
                new FileInputStream(UnitTestUtil.getTestDataFile("exceptionholder-26.2.ser")))) {
            holder = (ExceptionHolder) in.readObject();
        }

        SourceWarning warning = assertInstanceOf(SourceWarning.class, holder.getException());
        assertEquals("legacy-model-26.2", warning.getModelName());
        assertEquals("legacy-connector-26.2", warning.getConnectorBindingName());
        assertTrue(warning.isPartialResultsError());
        KublingRuntimeException cause = assertInstanceOf(KublingRuntimeException.class, warning.getCause());
        assertEquals("Remote compat.v26_2.LegacyUnknownException: legacy failure", cause.getMessage());
    }
}
