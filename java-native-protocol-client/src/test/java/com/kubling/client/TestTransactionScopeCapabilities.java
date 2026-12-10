/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at https://www.apache.org/licenses/LICENSE-2.0
 */
package com.kubling.client;

import com.kubling.client.security.LogonResult;
import com.kubling.client.security.SessionToken;
import com.kubling.netty.handler.codec.serialization.CompactObjectInputStream;
import com.kubling.netty.handler.codec.serialization.CompactObjectOutputStream;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import static com.kubling.client.TransactionScopeCapabilities.*;
import static org.junit.jupiter.api.Assertions.*;

public class TestTransactionScopeCapabilities {
    private static final List<String> FIELDS = List.of(VERSION, ACCEPTED, ID, SUPPORTED,
            DEFAULT_ISOLATION, ISOLATION_LEVELS, REVISION);

    @Test
    public void testOfferConsumesOptionAndStripsInheritedAndForgedFields() {
        Properties defaults = new Properties();
        defaults.setProperty(PROPERTY, "portable-local");
        FIELDS.forEach(k -> defaults.setProperty(k, "forged"));
        Properties input = new Properties(defaults);
        Object payload = new Object();
        input.put("payload", payload);
        input.setProperty(CLIENT_VERSION, "999");
        input.setProperty(REQUESTED_ID, "forged");
        Properties offer = offer(input);
        assertTrue(isOfferedBy(offer));
        assertEquals("portable-local", offer.getProperty(REQUESTED_ID));
        assertNull(offer.getProperty(PROPERTY));
        FIELDS.forEach(k -> assertNull(offer.getProperty(k)));
        assertSame(payload, offer.get("payload"));
        assertEquals("portable-local", input.getProperty(PROPERTY));
        assertEquals("forged", input.getProperty(REVISION));
        input.setProperty(PROPERTY, "changed");
        assertEquals("portable-local", offer(input, "portable-local").getProperty(REQUESTED_ID));
        assertNull(offer(input, null).getProperty(REQUESTED_ID));
    }

    @Test
    public void testInvalidLocalOption() {
        for (Object value : new Object[]{"", " ", 1, Boolean.TRUE}) {
            Properties input = new Properties();
            input.put(PROPERTY, value);
            assertThrows(IllegalArgumentException.class, () -> requestedId(input));
        }
        assertNull(requestedId(new Properties()));
    }

    @Test
    public void testAcceptanceIsRequiredAndDoesNotMutateGlobalV1() throws Exception {
        LogonResult response = result();
        TransactionCapabilities global = new TransactionCapabilities(false, Set.of(), 0, "global");
        global.writeTo(response);
        accepted().writeTo(response);
        assertEquals(global, TransactionCapabilities.parse(response).orElseThrow());
        assertEquals(accepted(), parse(response).orElseThrow());
        assertDoesNotThrow(() -> requireAcceptance("portable-local", parse(response)));
        assertState("08S01", () -> requireAcceptance(null, parse(response)));
        assertState("08S01", () -> requireAcceptance("other", parse(response)));
        assertState("0A000", () -> requireAcceptance("portable-local", Optional.empty()));
        var unsupported = new TransactionScopeCapabilities("portable-local", global);
        assertState("0A000", () -> requireAcceptance("portable-local", Optional.of(unsupported)));
        assertFalse(Serializable.class.isAssignableFrom(TransactionScopeCapabilities.class));
        assertThrows(UnsupportedOperationException.class,
                () -> accepted().getCapabilities().getIsolationLevels().add(8));
    }

    @Test
    public void testAbsentRejectedAndFutureContracts() throws Exception {
        assertTrue(parse(null).isEmpty());
        assertTrue(parse(result()).isEmpty());
        LogonResult rejected = result();
        writeRejectionTo(rejected);
        assertTrue(parse(rejected).isEmpty());
        assertState("0A000", () -> requireAcceptance("portable-local", parse(rejected)));
        LogonResult future = result();
        future.addProperty(VERSION, "2");
        future.addProperty(ACCEPTED, "future syntax");
        assertTrue(parse(future).isEmpty());
        assertState("0A000", () -> requireAcceptance("portable-local", parse(future)));
    }

    @Test
    public void testPartialAndMalformedResponsesFailClosed() {
        for (String key : FIELDS) {
            LogonResult partial = result();
            partial.addProperty(key, "1");
            assertThrows(IllegalArgumentException.class, () -> parse(partial));
            LogonResult wrong = result();
            accepted().writeTo(wrong);
            wrong.addProperty(key, Boolean.TRUE);
            assertThrows(IllegalArgumentException.class, () -> parse(wrong));
            LogonResult missing = result();
            accepted().writeTo(missing);
            missing.addProperty(key, null);
            assertThrows(IllegalArgumentException.class, () -> parse(missing));
        }
        for (String levels : List.of("", "8,2", "2,2", "0", "3", "02", "2,")) {
            LogonResult wrong = result();
            accepted().writeTo(wrong);
            wrong.addProperty(ISOLATION_LEVELS, levels);
            assertThrows(IllegalArgumentException.class, () -> parse(wrong));
        }
        LogonResult rejectedWithClaims = result();
        writeRejectionTo(rejectedWithClaims);
        rejectedWithClaims.addProperty(ID, "portable-local");
        assertThrows(IllegalArgumentException.class, () -> parse(rejectedWithClaims));
    }

    @Test
    public void testRealCompactLogonSerializationWithoutNewWireClasses() throws Exception {
        LogonResult original = result();
        accepted().writeTo(original);
        new TransactionCapabilities(false, Set.of(), 0, "global").writeTo(original);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (CompactObjectOutputStream out = new CompactObjectOutputStream(bytes)) {
            out.writeObject(original);
        }
        try (CompactObjectInputStream in = new CompactObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()), getClass().getClassLoader())) {
            LogonResult copy = (LogonResult) in.readObject();
            assertEquals(accepted(), parse(copy).orElseThrow());
            assertFalse(TransactionCapabilities.parse(copy).orElseThrow().supportsTransactions());
        }
    }

    private static TransactionScopeCapabilities accepted() {
        return new TransactionScopeCapabilities("portable-local", new TransactionCapabilities(true, Set.of(2), 2, "r1"));
    }

    private static LogonResult result() {
        return new LogonResult(new SessionToken(1, "user"), "vdb", "cluster");
    }

    private static void assertState(String state, org.junit.jupiter.api.function.Executable action) {
        assertEquals(state, assertThrows(SQLException.class, action).getSQLState());
    }
}
