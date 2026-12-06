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

package com.kubling.net.socket;

import com.kubling.client.DQP;
import com.kubling.client.RequestMessage;
import com.kubling.client.ResultsMessage;
import com.kubling.client.security.ILogon;
import com.kubling.client.security.KublingSecurityException;
import com.kubling.client.security.LogonException;
import com.kubling.client.util.ExceptionHolder;
import com.kubling.client.util.ExceptionUtil;
import com.kubling.client.util.ResultsFuture;
import com.kubling.core.KublingComponentException;
import com.kubling.core.util.AccessibleBufferedInputStream;
import com.kubling.jdbc.KublingSQLException;
import com.kubling.net.CommunicationException;
import com.kubling.net.ConnectionException;
import com.kubling.net.HostInfo;
import com.kubling.net.KublingURL;
import com.kubling.netty.handler.codec.serialization.ObjectDecoderInputStream;
import com.kubling.netty.handler.codec.serialization.ObjectEncoderOutputStream;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.security.auth.login.LoginException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@SuppressWarnings("nls")
public class TestSocketServerInstanceImpl {

    private static final class ExceptionResponseChannel extends FakeObjectChannel {
        private final Throwable exception;
        private final boolean exceptionInKey;

        private ExceptionResponseChannel(Throwable exception, boolean exceptionInKey) {
            super(List.of(new Handshake()));
            this.exception = exception;
            this.exceptionInKey = exceptionInKey;
        }

        @Override
        public Object read() throws IOException {
            if (readCount == 0) {
                return super.read();
            }
            Message request = (Message) msgs.getLast();
            Message response = new Message();
            if (exceptionInKey) {
                response.setMessageKey(new ExceptionHolder(exception));
                response.setContents(request.getMessageKey());
            } else {
                response.setMessageKey(request.getMessageKey());
                response.setContents(new ExceptionHolder(exception));
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectEncoderOutputStream out = new ObjectEncoderOutputStream(new DataOutputStream(bytes), 512)) {
                out.writeObject(response);
            }
            try (ObjectDecoderInputStream in = new ObjectDecoderInputStream(
                    new AccessibleBufferedInputStream(new ByteArrayInputStream(bytes.toByteArray()), 8192),
                    getClass().getClassLoader(), 1024 * 1024)) {
                return in.readObject();
            } catch (ClassNotFoundException e) {
                throw new IOException(e);
            }
        }
    }

    @Test
    public void testRejectedLogonRetainsAuthorizationStateAfterTransport() throws Exception {
        for (boolean exceptionInKey : new boolean[]{true, false}) {
            LogonException rejection = new LogonException(new LoginException("arbitrary diagnostic"));
            rejection.setCode("AUTH_TEST");
            Throwable failure = connectWithTransportedFailure(rejection, exceptionInKey);

            assertInstanceOf(ConnectionException.class, failure);
            LogonException copy = assertInstanceOf(LogonException.class, failure.getCause());
            assertInstanceOf(LoginException.class, copy.getCause());
            assertEquals("AUTH_TEST", copy.getCode());
            assertEquals("28000", KublingSQLException.create(failure).getSQLState());
        }
    }

    @Test
    public void testTransportedLogonFailuresKeepTheirClassification() throws Exception {
        Throwable component = connectWithTransportedFailure(new KublingComponentException("unavailable"), true);
        assertInstanceOf(KublingComponentException.class, component.getCause());
        assertEquals("08S01", KublingSQLException.create(component).getSQLState());

        Throwable transport = connectWithTransportedFailure(new CommunicationException("unavailable"), true);
        assertEquals("08S01", KublingSQLException.create(transport).getSQLState());

        Throwable security = connectWithTransportedFailure(new KublingSecurityException("access denied"), true);
        assertInstanceOf(KublingSecurityException.class,
                ExceptionUtil.getExceptionOfType(security, KublingSecurityException.class));
        assertEquals("50000", KublingSQLException.create(security).getSQLState());
    }

    private Throwable connectWithTransportedFailure(Throwable exception, boolean exceptionInKey) throws Exception {
        ExceptionResponseChannel channel = new ExceptionResponseChannel(exception, exceptionInKey);
        SocketServerInstanceImpl instance = createInstance(channel);
        SocketServerInstanceFactory factory = Mockito.mock(SocketServerInstanceFactory.class);
        Mockito.when(factory.getServerInstance(Mockito.any())).thenReturn(instance);
        UrlServerDiscovery discovery = new UrlServerDiscovery(new KublingURL("mm://127.0.0.1:31000"));
        try {
            return assertThrows(Exception.class,
                    () -> new SocketServerConnection(factory, false, discovery, new Properties()));
        } finally {
            instance.shutdown();
            assertFalse(channel.isOpen());
        }
    }

    private static class FakeObjectChannel implements ObjectChannel, ObjectChannelFactory {
        List<Object> msgs = new ArrayList<>();
        List<Object> controlMsgs = new ArrayList<>();
        List<?> readMsgs;
        int readCount;
        boolean closed;

        public FakeObjectChannel(List<?> readMsgs) {
            this.readMsgs = readMsgs;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public boolean isOpen() {
            return !closed;
        }

        @Override
        public Future<?> write(Object msg) {
            msgs.add(msg);
            ResultsFuture<?> result = new ResultsFuture<Void>();
            result.getResultsReceiver().receiveResults(null);
            return result;
        }

        @Override
        public Future<?> writeControl(Object msg) {
            controlMsgs.add(msg);
            ResultsFuture<Void> result = new ResultsFuture<>();
            result.getResultsReceiver().receiveResults(null);
            return result;
        }

        @Override
        public Object read() throws IOException {
            if (readCount >= readMsgs.size()) {
                return "";
            }

            Object msg = readMsgs.get(readCount++);
            if (msg instanceof IOException) {
                if (msg instanceof SocketTimeoutException) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                    }
                }
                throw (IOException) msg;
            }
            return msg;
        }

        @Override
        public SocketAddress getRemoteAddress() {
            return null;
        }

        @Override
        public ObjectChannel createObjectChannel(HostInfo info) {
            return this;
        }

        @Override
        public int getSoTimeout() {
            return 1;
        }

        @Override
        public InetAddress getLocalAddress() {
            return null;
        }

    }

    @Test
    public void testHandshakeTimeout() throws Exception {
        SocketTimeoutException[] exs = new SocketTimeoutException[1];
        Arrays.fill(exs, new SocketTimeoutException());
        final FakeObjectChannel channel = new FakeObjectChannel(Arrays.asList(exs));

        try {
            createInstance(channel);
            fail("Exception expected");
        } catch (IOException e) {

        }
    }

    private SocketServerInstanceImpl createInstance(ObjectChannelFactory channelFactory)
            throws CommunicationException, IOException {
        HostInfo info = new HostInfo("0.0.0.0", 1);
        info.getInetAddress();
        SocketServerInstanceImpl ssii = new SocketServerInstanceImpl(info, 1, 1);
        ssii.connect(channelFactory);
        return ssii;
    }

    @Test
    public void testSuccessfulHandshake() throws Exception {
        final FakeObjectChannel channel =
                new FakeObjectChannel(Arrays.asList(new Handshake(), new SocketTimeoutException()));

        SocketServerInstanceImpl instance = createInstance(channel);

        //no remote server is hooked up, so this will time out
        ILogon logon = instance.getService(ILogon.class);
        try {
            logon.logon(new Properties());
            fail("Exception expected");
        } catch (SingleInstanceCommunicationException e) {
            assertInstanceOf(TimeoutException.class, e.getCause());
        }
    }

    @Test
    public void testCancelRequestUsesControlWriteWithoutWaitingForResponse() throws Exception {
        FakeObjectChannel channel =
                new FakeObjectChannel(Arrays.asList(new Handshake(), new SocketTimeoutException()));
        SocketServerInstanceImpl instance = createInstance(channel);

        DQP dqp = instance.getService(DQP.class);
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertTrue(dqp.cancelRequest(7)));

        assertEquals(1, channel.controlMsgs.size());
        Message message = assertInstanceOf(Message.class, channel.controlMsgs.getFirst());
        ServiceInvocationStruct invocation =
                assertInstanceOf(ServiceInvocationStruct.class, message.getContents());
        assertEquals("cancelRequest", invocation.methodName);
        assertEquals(7L, invocation.args[0]);

        instance.shutdown();
        assertFalse(channel.isOpen());
    }

    @Test
    public void testShutdownCompletesPendingInvocation() throws Exception {
        FakeObjectChannel channel =
                new FakeObjectChannel(Arrays.asList(new Handshake(), new SocketTimeoutException()));
        SocketServerInstanceImpl instance = createInstance(channel);
        ResultsFuture<ResultsMessage> pending = instance.getService(DQP.class)
                .executeRequest(9, new RequestMessage());

        instance.shutdown();

        assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> assertThrows(ExecutionException.class, pending::get));
        assertFalse(channel.isOpen());
    }

}
