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
package com.kubling.core;

import com.kubling.core.util.ObjectInputStreamWithClassloader;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serial;

import static org.junit.jupiter.api.Assertions.*;

class TestAuthorizationDeniedException {
    @Test
    void testPublicNeutralConstructor() throws Exception {
        AuthorizationDeniedException denied = AuthorizationDeniedException.class.getConstructor(String.class)
                .newInstance("operation not permitted");
        assertInstanceOf(KublingProcessingException.class, denied);
        assertEquals("operation not permitted", denied.getMessage());
        assertNull(denied.getCode());
        assertNull(denied.getCause());
        assertEquals(1L, ObjectStreamClass.lookup(AuthorizationDeniedException.class).getSerialVersionUID());
    }

    @Test
    void testFilteredSerializationRetainsMessageCodeAndCause() throws Exception {
        AuthorizationDeniedException original = new AuthorizationDeniedException("operation not permitted");
        original.setCode("DENIED_TEST");
        original.initCause(new KublingProcessingException("detail"));

        AuthorizationDeniedException copy = assertInstanceOf(AuthorizationDeniedException.class, roundTrip(original));
        assertEquals(original.getMessage(), copy.getMessage());
        assertEquals("DENIED_TEST", copy.getCode());
        assertEquals("detail", copy.getCause().getMessage());
        assertArrayEquals(original.getStackTrace(), copy.getStackTrace());
    }

    @Test
    void testFilteredWrapperRetainsOuterCodeAndTypedSignal() throws Exception {
        KublingProcessingException original = new KublingProcessingException("outer diagnostic");
        original.setCode("KBL30492");
        original.initCause(new AuthorizationDeniedException("denied"));

        KublingProcessingException copy = assertInstanceOf(KublingProcessingException.class, roundTrip(original));
        assertEquals(original.getMessage(), copy.getMessage());
        assertEquals("KBL30492", copy.getCode());
        assertInstanceOf(AuthorizationDeniedException.class, copy.getCause());
    }

    @Test
    void testAddingMarkerDoesNotPermitOtherProcessingExceptions() {
        assertDoesNotThrow(() -> ObjectInputStreamWithClassloader.checkClass(
                AuthorizationDeniedException.class.getName()));
        ClassNotFoundException failure = assertThrows(ClassNotFoundException.class,
                () -> ObjectInputStreamWithClassloader.checkClass(UnregisteredException.class.getName()));
        assertEquals("Blocked class: " + UnregisteredException.class.getName(), failure.getMessage());
        assertThrows(ClassNotFoundException.class, () -> roundTrip(new UnregisteredException("blocked")));
    }

    private static Object roundTrip(Object value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(value);
        }
        try (ObjectInputStreamWithClassloader in = new ObjectInputStreamWithClassloader(
                new ByteArrayInputStream(bytes.toByteArray()),
                TestAuthorizationDeniedException.class.getClassLoader())) {
            return in.readObject();
        }
    }

    private static final class UnregisteredException extends KublingProcessingException {
        @Serial
        private static final long serialVersionUID = 1L;

        private UnregisteredException(String message) {
            super(message);
        }
    }
}
