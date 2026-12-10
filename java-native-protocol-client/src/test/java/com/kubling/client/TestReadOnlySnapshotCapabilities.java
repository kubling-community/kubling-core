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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Serializable;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static com.kubling.client.ReadOnlySnapshotCapabilities.*;
import static org.junit.jupiter.api.Assertions.*;

public class TestReadOnlySnapshotCapabilities {
    @Test
    public void testOffByDefaultAndExplicitRequiredOffer() {
        Properties defaults = new Properties();
        defaults.setProperty(ACCEPTED_MODE, LOCAL_READ_ONLY);
        Properties input = new Properties(defaults);
        Object payload = new Object();
        input.put("payload", payload);
        input.setProperty(VERSION, "999");
        input.setProperty(REVISION, "forged");
        input.setProperty(SUPPORTED, "true");
        input.setProperty(SNAPSHOT_ID, "forged");
        Properties off = offer(input);
        assertTrue(isOfferedBy(off));
        assertFalse(isRequestedBy(off));
        assertEquals(NONE, off.getProperty(REQUESTED_MODE));
        assertSame(payload, off.get("payload"));
        for (String key : List.of(VERSION, SUPPORTED, REVISION, ACCEPTED_MODE, SNAPSHOT_ID)) {
            assertNull(off.getProperty(key));
        }
        assertEquals(LOCAL_READ_ONLY, input.getProperty(ACCEPTED_MODE));
        input.setProperty(PROPERTY, REQUIRED);
        Properties required = offer(input);
        assertTrue(isRequestedBy(required));
        assertNull(required.getProperty(PROPERTY));
        assertEquals(REQUIRED, input.getProperty(PROPERTY));
    }

    @Test
    public void testUnknownOrNonStringOptionIsRejected() {
        for (Object value : new Object[]{"true", "optional", "REQUIRED", "", Boolean.TRUE}) {
            Properties properties = new Properties();
            properties.put(PROPERTY, value);
            assertThrows(IllegalArgumentException.class, () -> offer(properties));
        }
    }

    @Test
    public void testAbsenceAndFutureVersionCannotAcceptRequiredMode() throws Exception {
        assertTrue(parse(null).isEmpty());
        LogonResult result = result();
        assertTrue(parse(result).isEmpty());
        result.addProperty(VERSION, "2");
        result.addProperty(SUPPORTED, "future syntax");
        assertTrue(parse(result).isEmpty());
        assertEquals("0A000", assertThrows(SQLException.class,
                () -> requireAcceptance(true, parse(result))).getSQLState());
        assertDoesNotThrow(() -> requireAcceptance(false, Optional.empty()));
    }

    @Test
    public void testAdvertisementIsNotAcceptance() throws Exception {
        ReadOnlySnapshotCapabilities advertised = new ReadOnlySnapshotCapabilities(true, NONE, "physical-policy:1");
        LogonResult result = result();
        advertised.writeTo(result);
        assertEquals(advertised, parse(result).orElseThrow());
        assertTrue(advertised.isSupported());
        assertFalse(advertised.isAccepted());
        assertEquals("0A000", assertThrows(SQLException.class,
                () -> requireAcceptance(true, Optional.of(advertised))).getSQLState());
        assertDoesNotThrow(() -> requireAcceptance(false, Optional.of(advertised)));
        ReadOnlySnapshotCapabilities accepted = accepted();
        assertDoesNotThrow(() -> requireAcceptance(true, Optional.of(accepted)));
        assertEquals("08S01", assertThrows(SQLException.class,
                () -> requireAcceptance(false, Optional.of(accepted))).getSQLState());
        assertFalse(Serializable.class.isAssignableFrom(ReadOnlySnapshotCapabilities.class));
    }

    @Test
    public void testMalformedV1AndPartialResponsesAreNotLegacyServers() {
        for (String key : List.of(VERSION, SUPPORTED, REVISION, ACCEPTED_MODE)) {
            for (Object value : new Object[]{Boolean.TRUE, "", "unexpected"}) {
                if (REVISION.equals(key) && "unexpected".equals(value)) {
                    continue; // Revisions are opaque nonblank strings.
                }
                LogonResult result = result();
                accepted().writeTo(result);
                result.addProperty(key, value);
                assertThrows(IllegalArgumentException.class, () -> parse(result), key);
            }
            LogonResult partial = result();
            partial.addProperty(key, "1");
            assertThrows(IllegalArgumentException.class, () -> parse(partial), key);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new ReadOnlySnapshotCapabilities(false, LOCAL_READ_ONLY, "r1"));
        assertThrows(IllegalArgumentException.class,
                () -> new ReadOnlySnapshotCapabilities(true, NONE, " "));
    }

    @Test
    public void testBeginRequiresVersionModeRevisionAndIdentifier() throws Exception {
        ReadOnlySnapshotCapabilities accepted = accepted();
        Map<String, String> response = accepted.beginResponse("snapshot:41");
        assertEquals("snapshot:41", accepted.confirmBegin(response));
        for (String key : List.of(VERSION, ACCEPTED_MODE, REVISION, SNAPSHOT_ID)) {
            Map<String, Object> wrong = new HashMap<>(response);
            wrong.remove(key);
            assertEquals("08S01", assertThrows(SQLException.class, () -> accepted.confirmBegin(wrong)).getSQLState());
            wrong.put(key, Boolean.TRUE);
            assertEquals("08S01", assertThrows(SQLException.class, () -> accepted.confirmBegin(wrong)).getSQLState());
            wrong.put(key, " ");
            assertEquals("08S01", assertThrows(SQLException.class, () -> accepted.confirmBegin(wrong)).getSQLState());
        }
        for (Object wrong : new Object[]{new Object(), "1", Map.of(), accepted.beginResponse("id")}) {
            if (wrong instanceof Map<?, ?> map && !map.isEmpty()) {
                @SuppressWarnings("unchecked")
                Map<String, String> changed = (Map<String, String>) map;
                changed.put(REVISION, "changed");
            }
            assertEquals("08S01", assertThrows(SQLException.class, () -> accepted.confirmBegin(wrong)).getSQLState());
        }
        assertEquals("08S01", assertThrows(SQLException.class, () -> accepted.confirmBegin(null)).getSQLState());
    }

    @Test
    public void testExistingCompactProtocolCarriesOnlyPropertiesAndStringMap() throws Exception {
        LogonResult logon = result();
        accepted().writeTo(logon);
        Object decodedLogon = roundTrip(logon);
        assertEquals(accepted(), parse((LogonResult) decodedLogon).orElseThrow());
        Object decodedBegin = roundTrip(accepted().beginResponse("snapshot:7"));
        assertInstanceOf(HashMap.class, decodedBegin);
        assertEquals("snapshot:7", accepted().confirmBegin(decodedBegin));
    }

    private static Object roundTrip(Object value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var output = new CompactObjectOutputStream(bytes)) {
            output.writeObject(value);
        }
        try (var input = new CompactObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()),
                TestReadOnlySnapshotCapabilities.class.getClassLoader())) {
            return input.readObject();
        }
    }

    private static LogonResult result() {
        return new LogonResult(new SessionToken(1, "user"), "vdb", "cluster");
    }

    private static ReadOnlySnapshotCapabilities accepted() {
        return new ReadOnlySnapshotCapabilities(true, LOCAL_READ_ONLY, "certified-resource:1");
    }
}
