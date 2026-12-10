/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.jdbc;

import com.kubling.client.ResultsMessage;
import com.kubling.client.util.ExceptionHolder;
import com.kubling.client.util.ExceptionUtil;
import com.kubling.core.KublingComponentException;
import com.kubling.core.KublingProcessingException;
import com.kubling.core.util.ExternalizeUtil;
import com.kubling.core.util.ObjectInputStreamWithClassloader;
import com.kubling.netty.handler.codec.serialization.CompactObjectInputStream;
import com.kubling.netty.handler.codec.serialization.CompactObjectOutputStream;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLWarning;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class TestSQLExceptionTransport {
    private static final String[] STATES = {"25006", "0A000", "08S01"};

    @Test
    public void testResultsMessagePreservesSqlDiagnostics() throws Exception {
        for (String state : STATES) {
            SQLException original = new SQLException("server diagnostic", state, 31311);
            ResultsMessage message = new ResultsMessage();
            message.setException(original);
            ResultsMessage copy = (ResultsMessage) roundTrip(message);
            assertDiagnostics(original, KublingSQLException.create(copy.getException()));
        }
    }

    @Test
    public void testSanitizedWrappedSqlDiagnostics() throws Exception {
        for (String state : STATES) {
            for (boolean preserveStack : new boolean[]{false, true}) {
                SQLException original = new SQLException("private server detail", state, 31311);
                Throwable wrapper = new KublingComponentException(new KublingProcessingException(original));
                Throwable sanitized = ExceptionUtil.sanitize(wrapper, preserveStack);
                SQLException sanitizedSql = ExceptionUtil.getExceptionOfType(sanitized, SQLException.class);
                assertDiagnostics(original, sanitizedSql);
                assertFalse(sanitizedSql.getMessage().contains("private server detail"));
                ResultsMessage message = new ResultsMessage();
                message.setException(sanitized);
                ResultsMessage copy = (ResultsMessage) roundTrip(message);
                assertDiagnostics(original, KublingSQLException.create(copy.getException()));
            }
        }
    }

    @Test
    public void testHolderFallbackPreservesSqlDiagnostics() throws Exception {
        for (String state : STATES) {
            SQLException original = new SQLException("fallback diagnostic", state, 31311);
            ExceptionHolder copy = (ExceptionHolder) roundTrip(new ExceptionHolder(original, true));
            assertDiagnostics(original, assertInstanceOf(SQLException.class, copy.getException()));
        }
    }

    @Test
    public void testUnknownWrapperRetainsSqlStateAndContainerCode() throws Exception {
        for (String state : STATES) {
            for (boolean sanitized : new boolean[]{false, true}) {
                SQLException original = new SQLException("leaf diagnostic", state, 31311);
                UnknownEngineException wrapper = new UnknownEngineException("wrapper detail");
                wrapper.setCode("KBL99999");
                wrapper.initCause(original);
                ResultsMessage message = new ResultsMessage();
                message.setException(sanitized ? ExceptionUtil.sanitize(wrapper, false) : wrapper);
                ResultsMessage copy = (ResultsMessage) roundTrip(message);
                assertEquals("KBL99999", copy.getException().getCode());
                KublingSQLException client = KublingSQLException.create(copy.getException());
                assertDiagnostics(original, client);
                assertEquals("KBL99999", client.getKublingCode());
                assertEquals(0, rejectedReads);
            }
        }
    }

    @Test
    public void testRejectedSerializedCauseFallsBackWithoutLosingSqlChain() throws Exception {
        for (boolean sanitized : new boolean[]{false, true}) {
            SQLException original = new SQLException("root detail", "25006", 31311);
            original.initCause(new RejectedCauseException("private cause"));
            original.setNextException(new SQLException("next detail", "0A000", 31312));
            original.setNextException(new SQLException("last detail", "08S01", 31313));
            Throwable input = sanitized ? ExceptionUtil.sanitize(original, false) : original;
            SQLException copy = assertInstanceOf(SQLException.class,
                    ((ExceptionHolder) roundTrip(new ExceptionHolder(input))).getException());
            assertDiagnostics(original, copy);
            assertDiagnostics(original.getNextException(), copy.getNextException());
            assertDiagnostics(original.getNextException().getNextException(),
                    copy.getNextException().getNextException());
            assertNull(copy.getNextException().getNextException().getNextException());
            assertNotNull(copy.getCause());
            if (sanitized) {
                assertFalse(copy.getMessage().contains("root detail"));
                assertEquals(0, copy.getStackTrace().length);
            }
            assertEquals(0, rejectedReads);
        }
    }

    @Test
    public void testKnownSqlTypesAndSubtypeFallbackKeepDiagnostics() throws Exception {
        List<SQLException> cases = List.of(
                new SQLException("detail", "25006", 31311),
                new SQLWarning("detail", "01000", 31312),
                new SQLFeatureNotSupportedException("detail", "0A000", 31313),
                new SQLNonTransientConnectionException("detail", "08S01", 31314),
                new KublingSQLException(null, "detail", "25006", 31315),
                new KublingSQLWarning("detail", "01000", 31316, null),
                new PartialResultsWarning("detail", "01000", 31317));
        for (SQLException original : cases) {
            for (boolean fallback : new boolean[]{false, true}) {
                for (boolean sanitized : new boolean[]{false, true}) {
                    Throwable input = sanitized ? ExceptionUtil.sanitize(original, false) : original;
                    SQLException copy = assertInstanceOf(SQLException.class,
                            ((ExceptionHolder) roundTrip(new ExceptionHolder(input, fallback))).getException());
                    assertDiagnostics(original, copy);
                    if (original instanceof SQLWarning) {
                        assertInstanceOf(SQLWarning.class, copy);
                    }
                }
            }
        }
    }

    @Test
    public void testNullSqlStateStillPreservesWrappedVendorCode() throws Exception {
        SQLException original = new SQLException("no state", null, -31311);
        for (boolean sanitized : new boolean[]{false, true}) {
            Throwable input = new KublingComponentException(original);
            if (sanitized) {
                input = ExceptionUtil.sanitize(input, false);
            }
            ResultsMessage message = new ResultsMessage();
            message.setException(input);
            ResultsMessage copy = (ResultsMessage) roundTrip(message);
            SQLException cause = ExceptionUtil.getExceptionOfType(copy.getException(), SQLException.class);
            assertDiagnostics(original, cause);
            KublingSQLException client = KublingSQLException.create(copy.getException());
            assertEquals(-31311, client.getErrorCode());
            assertEquals("38000", client.getSQLState());
        }
    }

    @Test
    public void testPreviousWriterWithAndWithoutSerializedBlock() throws Exception {
        // Both fixtures were written by the unmodified installed Core 26.7.1 driver, using Java 21.
        for (boolean fallback : new boolean[]{false, true}) {
            String resource = fallback ? "/sql-exception-fallback-26.7.1.ser" : "/sql-exception-26.7.1.ser";
            try (ObjectInputStreamWithClassloader in = new ObjectInputStreamWithClassloader(
                    getClass().getResourceAsStream(resource), getClass().getClassLoader())) {
                SQLException copy = assertInstanceOf(SQLException.class,
                        ((ExceptionHolder) in.readObject()).getException());
                assertEquals(fallback ? null : "25006", copy.getSQLState());
                assertEquals(fallback ? 0 : 31311, copy.getErrorCode());
                assertEquals("after-holder", in.readObject());
            }
        }
    }

    @Test
    public void testPreviousReaderSkipsOptionalTailAndKeepsFollowingObject() throws Exception {
        SQLException original = new SQLException("diagnostic", "25006", 31311);
        original.setNextException(new SQLException("next diagnostic", "0A000", 31312));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new ExceptionHolder(original, true));
            out.writeObject("after-holder");
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray())) {
            @Override
            protected ObjectStreamClass readClassDescriptor() throws IOException, ClassNotFoundException {
                ObjectStreamClass descriptor = super.readClassDescriptor();
                return descriptor.getName().equals(ExceptionHolder.class.getName())
                        ? ObjectStreamClass.lookup(LegacySqlReader.class) : descriptor;
            }
        }) {
            LegacySqlReader copy = assertInstanceOf(LegacySqlReader.class, in.readObject());
            assertEquals("diagnostic", copy.exception.getMessage());
            assertNull(copy.exception.getSQLState()); // An old reader cannot use the new diagnostics.
            assertEquals("after-holder", in.readObject());
        }
        assertEquals(4806584403379350586L, ObjectStreamClass.lookup(ExceptionHolder.class).getSerialVersionUID());
    }

    @Test
    public void testBaseSqlPermissionDoesNotAuthorizeRemoteSubclasses() throws Exception {
        assertDoesNotThrow(() -> ObjectInputStreamWithClassloader.checkClass(SQLException.class.getName()));
        assertDoesNotThrow(() -> ObjectInputStreamWithClassloader.checkClass(SQLWarning.class.getName()));
        assertThrows(ClassNotFoundException.class,
                () -> ObjectInputStreamWithClassloader.checkClass(RejectedSqlException.class.getName()));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new RejectedSqlException("blocked payload"));
        }
        try (ObjectInputStreamWithClassloader in = new ObjectInputStreamWithClassloader(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            assertThrows(ClassNotFoundException.class, in::readObject);
        }
        assertEquals(0, rejectedReads);
        Throwable fallback = rawFallback(UninitializedSqlException.class.getName(), 1, "25006");
        assertEquals(SQLException.class, fallback.getClass());
        assertEquals("25006", ((SQLException) fallback).getSQLState());
        assertEquals(0, rejectedInitializations);
        assertEquals(0, rejectedConstructions);
    }

    @Test
    public void testMalformedSqlMetadataIsRejected() {
        assertThrows(StreamCorruptedException.class, () -> rawFallback(SQLException.class.getName(), 2, "25006"));
        assertThrows(StreamCorruptedException.class, () -> rawFallback(SQLException.class.getName(), 1, 25006));
    }

    private static Throwable rawFallback(String name, int version, Object state) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            ExternalizeUtil.writeList(out, List.of(name, SQLException.class.getName()));
            out.writeObject("remote diagnostic");
            out.writeObject(new StackTraceElement[0]);
            out.writeObject(null);
            out.writeObject(null);
            out.writeObject(null);
            out.writeInt(0);
            out.writeByte(version);
            out.writeObject(state);
            out.writeInt(31311);
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()), TestSQLExceptionTransport.class.getClassLoader())) {
            ExceptionHolder holder = new ExceptionHolder();
            holder.readExternal(in);
            return holder.getException();
        }
    }

    public static final class UnknownEngineException extends KublingProcessingException {
        @Serial
        private static final long serialVersionUID = 1L;

        public UnknownEngineException(String message) {
            super(message);
        }
    }

    private static int rejectedReads;
    private static int rejectedInitializations;
    private static int rejectedConstructions;

    public static final class RejectedCauseException extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;

        public RejectedCauseException(String message) {
            super(message);
        }

        @Serial
        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            rejectedReads++;
            in.defaultReadObject();
        }
    }

    public static final class RejectedSqlException extends SQLException {
        @Serial
        private static final long serialVersionUID = 1L;

        public RejectedSqlException(String message) {
            super(message);
        }

        @Serial
        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            rejectedReads++;
            in.defaultReadObject();
        }
    }

    public static final class UninitializedSqlException extends SQLException {
        @Serial
        private static final long serialVersionUID = 1L;

        static {
            rejectedInitializations++;
        }

        public UninitializedSqlException(String message) {
            super(message);
            rejectedConstructions++;
        }
    }

    /** Reads exactly the legacy SQL holder prefix and intentionally ignores the new tail. */
    public static final class LegacySqlReader implements Externalizable {
        @Serial
        private static final long serialVersionUID = 1L;
        private SQLException exception;

        public LegacySqlReader() {
        }

        @Override
        public void readExternal(ObjectInput in) throws IOException, ClassNotFoundException {
            ExternalizeUtil.readList(in, String.class);
            exception = new SQLException((String) in.readObject());
            exception.setStackTrace((StackTraceElement[]) in.readObject());
            in.readObject(); // Kubling code
            in.readObject(); // Cause holder
            in.readObject(); // Serialized block
            int count = in.readInt();
            for (int i = 0; i < count; i++) {
                LegacySqlReader next = (LegacySqlReader) in.readObject();
                exception.setNextException(next.exception);
            }
        }

        @Override
        public void writeExternal(ObjectOutput out) {
            throw new UnsupportedOperationException();
        }
    }

    private static void assertDiagnostics(SQLException expected, SQLException actual) {
        assertNotNull(actual);
        assertEquals(expected.getSQLState(), actual.getSQLState());
        assertEquals(expected.getErrorCode(), actual.getErrorCode());
    }

    private static Object roundTrip(Object value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()), TestSQLExceptionTransport.class.getClassLoader())) {
            return in.readObject();
        }
    }
}
