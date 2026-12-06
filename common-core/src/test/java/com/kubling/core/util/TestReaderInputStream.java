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

package com.kubling.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SuppressWarnings("nls")
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class TestReaderInputStream {

    @Test
    public void testUTF8() throws Exception {
        FileInputStream fis = new FileInputStream(UnitTestUtil.getTestDataFile("legal_notice.xml"));
        ReaderInputStream ris = new ReaderInputStream(new FileReader(UnitTestUtil.getTestDataFile("legal_notice.xml")), StandardCharsets.UTF_8);

        int value;
        do {
            value = fis.read();
            assertEquals(value, ris.read());
        } while (value != -1);
    }

    @Test
    public void testUTF16() throws Exception {
        String actual = "!?abc";
        ReaderInputStream ris = new ReaderInputStream(new StringReader(actual), StandardCharsets.UTF_16.newEncoder(), 2);
        byte[] result = ObjectConverterUtil.convertToByteArray(ris);
        String resultString = new String(result, StandardCharsets.UTF_16);
        assertEquals(resultString, actual);
    }

    @Test
    public void testASCII() throws Exception {
        String actual = "!?abc";
        ReaderInputStream ris = new ReaderInputStream(new StringReader(actual), StandardCharsets.US_ASCII.newEncoder(), 1);
        byte[] result = ObjectConverterUtil.convertToByteArray(ris);
        String resultString = new String(result, StandardCharsets.US_ASCII);
        assertEquals(resultString, actual);
    }

    @Test
    public void testASCIIError() {
        String actual = "!?abc\uffffafs";
        Charset cs = StandardCharsets.US_ASCII;
        ReaderInputStream ris = new ReaderInputStream(new StringReader(actual), cs.newEncoder(), 1);
        assertThrows(IOException.class, () -> ObjectConverterUtil.convertToByteArray(ris));
    }

    @Test
    public void testSupplementaryCharactersWithDefaultBuffers() throws Exception {
        String text = "áβ水\uD83C\uDF21\n".repeat(200000);
        try (ReaderInputStream stream = new ReaderInputStream(new StringReader(text), StandardCharsets.UTF_8)) {
            byte[] encoded = stream.readAllBytes();
            assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), encoded);
            assertEquals(text, new String(encoded, StandardCharsets.UTF_8));
        }
    }

    @Test
    public void testPendingSurrogateAfterOverflow() throws Exception {
        // The first fill ends in a high surrogate. Encoding the seven accented
        // characters overflows, then underflows with that surrogate still pending.
        String text = "á".repeat(7) + "\uD83C\uDF21z";
        for (CodingErrorAction action : new CodingErrorAction[]{CodingErrorAction.REPORT, CodingErrorAction.REPLACE}) {
            try (ReaderInputStream stream = new ReaderInputStream(new StringReader(text),
                    StandardCharsets.UTF_8.newEncoder().onMalformedInput(action), 8)) {
                assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
            }
        }
    }

    @Test
    public void testPendingSurrogateWithoutOverflow() throws Exception {
        String text = "a".repeat(7) + "\uD83C\uDF21z";
        try (ReaderInputStream stream = new ReaderInputStream(new StringReader(text),
                StandardCharsets.UTF_8.newEncoder(), 8)) {
            assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
        }
    }

    @Test
    public void testUnicodeWithIrregularReaderAndBlockReads() throws Exception {
        String text = "ASCII 012|áβ水\uD83C\uDF21\n".repeat(97);
        Charset[] charsets = {StandardCharsets.UTF_8, StandardCharsets.UTF_16,
                StandardCharsets.UTF_16BE, StandardCharsets.UTF_16LE};
        for (Charset charset : charsets) {
            byte[] expected = text.getBytes(charset);
            for (int bufferSize : new int[]{4, 5, 7, 8, 16, 31, 8191, 8192}) {
                try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text),
                        charset.newEncoder(), bufferSize)) {
                    byte[] actual = readBlocks(stream, expected.length);
                    assertArrayEquals(expected, actual, charset + ", buffer=" + bufferSize);
                    assertEquals(text, new String(actual, charset));
                }
            }
        }
    }

    @Test
    public void testUnicodeByteByByte() throws Exception {
        String text = "ASCII|áβ水\uD83C\uDF21\n".repeat(97);
        byte[] expected = text.getBytes(StandardCharsets.UTF_8);
        for (int bufferSize : new int[]{4, 5, 8, 8192}) {
            try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text),
                    StandardCharsets.UTF_8.newEncoder(), bufferSize)) {
                assertArrayEquals(expected, readBytes(stream, expected.length));
            }
        }
    }

    @Test
    public void testASCIIWithSmallBuffers() throws Exception {
        String text = "ASCII 0123456789\n".repeat(17);
        byte[] expected = text.getBytes(StandardCharsets.US_ASCII);
        for (int bufferSize : new int[]{1, 2, 3, 7, 8192}) {
            try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text),
                    StandardCharsets.US_ASCII.newEncoder(), bufferSize)) {
                assertArrayEquals(expected, readBlocks(stream, expected.length));
            }
        }
    }

    @Test
    public void testMultibyteBMPCharacters() throws Exception {
        String text = "aáβ水\n".repeat(97);
        byte[] expected = text.getBytes(StandardCharsets.UTF_8);
        for (int bufferSize : new int[]{3, 5, 8192}) {
            try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text),
                    StandardCharsets.UTF_8.newEncoder(), bufferSize)) {
                assertArrayEquals(expected, readBlocks(stream, expected.length));
            }
        }
    }

    @Test
    public void testMalformedSurrogatesReport() throws Exception {
        for (String text : new String[]{"\uD83C", "\uDF21", "x\uD83CY", "x\uDF21z"}) {
            for (int bufferSize : new int[]{4, 8}) {
                CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder();
                try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text), encoder, bufferSize)) {
                    IOException failure = assertThrows(IOException.class, stream::readAllBytes);
                    assertInstanceOf(CharacterCodingException.class, failure.getCause());
                    assertEquals(CodingErrorAction.REPORT, encoder.malformedInputAction());
                    assertEquals(CodingErrorAction.REPORT, encoder.unmappableCharacterAction());
                }
            }
        }
    }

    @Test
    public void testMalformedSurrogatesReplaceWithConfiguredBytes() throws Exception {
        String text = "x\uD83CY\uDF21z\uD83C";
        byte[] expected = "x!Y!z!".getBytes(StandardCharsets.UTF_8);
        for (int bufferSize : new int[]{4, 8}) {
            CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPLACE).replaceWith(new byte[]{'!'});
            try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text), encoder, bufferSize)) {
                assertArrayEquals(expected, readBlocks(stream, expected.length));
                assertEquals(CodingErrorAction.REPLACE, encoder.malformedInputAction());
                assertEquals(CodingErrorAction.REPORT, encoder.unmappableCharacterAction());
                assertArrayEquals(new byte[]{'!'}, encoder.replacement());
            }
        }
    }

    @Test
    public void testUnmappableCharactersReplaceWithConfiguredBytes() throws Exception {
        CharsetEncoder encoder = StandardCharsets.US_ASCII.newEncoder()
                .onUnmappableCharacter(CodingErrorAction.REPLACE).replaceWith(new byte[]{'!'});
        try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader("aá水z"), encoder, 1)) {
            assertArrayEquals("a!!z".getBytes(StandardCharsets.US_ASCII), stream.readAllBytes());
            assertEquals(CodingErrorAction.REPORT, encoder.malformedInputAction());
            assertEquals(CodingErrorAction.REPLACE, encoder.unmappableCharacterAction());
        }
    }

    @Test
    public void testZeroLengthReadDoesNotConsumeInput() throws Exception {
        ChunkedReader reader = new ChunkedReader("á\uD83C\uDF21");
        try (ReaderInputStream stream = new ReaderInputStream(reader, StandardCharsets.UTF_8.newEncoder(), 4)) {
            byte[] bytes = new byte[8];
            assertEquals(0, stream.read(bytes, bytes.length, 0));
            assertEquals(0, reader.readCalls);
            assertArrayEquals("á\uD83C\uDF21".getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
            int calls = reader.readCalls;
            assertEquals(0, stream.read(bytes, 2, 0));
            assertEquals(calls, reader.readCalls);
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(bytes, -1, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(bytes, 0, bytes.length + 1));
        }
    }

    @Test
    public void testRepeatedEOFAndEmptyInput() throws Exception {
        for (String text : new String[]{"", "ascii", "\uD83C\uDF21"}) {
            ChunkedReader reader = new ChunkedReader(text);
            try (ReaderInputStream stream = new ReaderInputStream(reader, StandardCharsets.UTF_8.newEncoder(), 4)) {
                assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), stream.readAllBytes());
                int calls = reader.readCalls;
                for (int i = 0; i < 3; i++) {
                    assertEquals(-1, stream.read());
                    assertEquals(-1, stream.read(new byte[8], 2, 3));
                    assertEquals(0, stream.read(new byte[0], 0, 0));
                }
                assertEquals(1, reader.eofReads);
                assertEquals(calls, reader.readCalls);
            }
        }
    }

    @Test
    public void testCloseClosesUnderlyingReader() throws Exception {
        ChunkedReader reader = new ChunkedReader("á\uD83C\uDF21");
        try (ReaderInputStream stream = new ReaderInputStream(reader, StandardCharsets.UTF_8)) {
            assertEquals(0xc3, stream.read());
        }
        assertEquals(1, reader.closeCalls);
    }

    @Test
    public void testFlushOverflowDoesNotEncodeAgainOrRereadEOF() throws Exception {
        for (String text : new String[]{"", "abc"}) {
            for (int bufferSize : new int[]{2, 3, 7}) {
                ChunkedReader reader = new ChunkedReader(text);
                TrailerEncoder encoder = new TrailerEncoder();
                byte[] expected = (text + "[END]").getBytes(StandardCharsets.US_ASCII);
                try (ReaderInputStream stream = new ReaderInputStream(reader, encoder, bufferSize)) {
                    assertArrayEquals(expected, readBlocks(stream, expected.length));
                    assertEquals(1, reader.eofReads);
                    assertEquals((5 + bufferSize - 1) / bufferSize, encoder.flushCalls);
                    assertEquals(-1, stream.read());
                }
            }
        }
    }

    @Test
    public void testEOFEncodingOverflowKeepsEndOfInput() throws Exception {
        ChunkedReader reader = new ChunkedReader("\uD83C");
        CharsetEncoder encoder = new EofOverflowEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE).replaceWith(new byte[]{'!', '!'});
        try (ReaderInputStream stream = new ReaderInputStream(reader, encoder, 2)) {
            assertArrayEquals("H!!".getBytes(StandardCharsets.US_ASCII), stream.readAllBytes());
            assertEquals(1, reader.eofReads);
            assertEquals(-1, stream.read());
        }
    }

    @Test
    public void testStatefulCharsetFlush() throws Exception {
        String text = "ASCII あいう漢字";
        Charset charset = Charset.forName("ISO-2022-JP");
        byte[] expected = text.getBytes(charset);
        for (int bufferSize : new int[]{8, 17}) {
            try (ReaderInputStream stream = new ReaderInputStream(new ChunkedReader(text),
                    charset.newEncoder(), bufferSize)) {
                byte[] actual = readBlocks(stream, expected.length);
                assertArrayEquals(expected, actual);
                assertEquals(text, new String(actual, charset));
            }
        }
    }

    @Test
    public void testUndersizedBuffersFailWithoutLooping() throws Exception {
        for (int bufferSize : new int[]{0, 1, 2, 3}) {
            try (ReaderInputStream stream = new ReaderInputStream(new StringReader("\uD83C\uDF21"),
                    StandardCharsets.UTF_8.newEncoder(), bufferSize)) {
                assertThrows(IOException.class, stream::readAllBytes);
            }
        }
    }

    private static byte[] readBlocks(ReaderInputStream stream, int expectedSize) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[37];
        int[] sizes = {1, 7, 3, 29, 2, 11};
        for (int i = 0; ; i++) {
            Arrays.fill(buffer, (byte) 0x55);
            int requested = sizes[i % sizes.length];
            int count = stream.read(buffer, 3, requested);
            if (count == -1) {
                return bytes.toByteArray();
            }
            assertTrue(count > 0 && count <= requested, "Nonempty reads must make progress");
            assertEquals(0x55, buffer[2]);
            assertEquals(0x55, buffer[3 + count]);
            bytes.write(buffer, 3, count);
            assertTrue(bytes.size() <= expectedSize, "Unexpected data after the encoded content");
        }
    }

    private static byte[] readBytes(ReaderInputStream stream, int expectedSize) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int value;
        while ((value = stream.read()) != -1) {
            assertTrue(value >= 0 && value <= 255);
            bytes.write(value);
            assertTrue(bytes.size() <= expectedSize, "Unexpected data after the encoded content");
        }
        return bytes.toByteArray();
    }

    private static final class ChunkedReader extends Reader {
        private final String text;
        private final int[] sizes = {1, 2, 7, 3, 11};
        private int position;
        private int readCalls;
        private int eofReads;
        private int closeCalls;

        private ChunkedReader(String text) {
            this.text = text;
        }

        @Override
        public int read(char[] buffer, int off, int len) {
            if (len == 0) {
                return 0;
            }
            int chunk = sizes[readCalls++ % sizes.length];
            if (position == text.length()) {
                eofReads++;
                return -1;
            }
            int count = Math.min(Math.min(len, chunk), text.length() - position);
            text.getChars(position, position + count, buffer, off);
            position += count;
            return count;
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }

    private static final class TrailerEncoder extends CharsetEncoder {
        private final byte[] trailer = "[END]".getBytes(StandardCharsets.US_ASCII);
        private int position;
        private int flushCalls;

        private TrailerEncoder() {
            super(StandardCharsets.US_ASCII, 1, 1);
        }

        @Override
        protected CoderResult encodeLoop(CharBuffer in, ByteBuffer out) {
            while (in.hasRemaining()) {
                if (!out.hasRemaining()) {
                    return CoderResult.OVERFLOW;
                }
                out.put((byte) in.get());
            }
            return CoderResult.UNDERFLOW;
        }

        @Override
        protected CoderResult implFlush(ByteBuffer out) {
            flushCalls++;
            while (position < trailer.length) {
                if (!out.hasRemaining()) {
                    return CoderResult.OVERFLOW;
                }
                out.put(trailer[position++]);
            }
            return CoderResult.UNDERFLOW;
        }
    }

    private static final class EofOverflowEncoder extends CharsetEncoder {
        private int attempts;

        private EofOverflowEncoder() {
            super(StandardCharsets.US_ASCII, 1, 2);
        }

        @Override
        protected CoderResult encodeLoop(CharBuffer in, ByteBuffer out) {
            // Delay a header until the incomplete character is retried at EOF.
            // Header + replacement do not fit together, forcing an EOF overflow.
            if (++attempts == 2) {
                out.put((byte) 'H');
            }
            return CoderResult.UNDERFLOW;
        }
    }

}
