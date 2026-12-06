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

package com.kubling.net.socket;

import com.kubling.net.HostInfo;
import com.kubling.net.KublingURL;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class TestSocketServerConnectionFactory {

    @Test
    public void testConnectionAndFailoverKeepTheirOwnSettings() throws Exception {
        SocketServerConnectionFactory shared = mock(SocketServerConnectionFactory.class, CALLS_REAL_METHODS);
        Properties defaults = TestJdbcTlsProvider.properties("default");
        defaults.setProperty("com.kubling.sockets.soTimeout", "1234");
        defaults.setProperty("com.kubling.sockets.synchronousTtl", "3000");
        shared.initialize(defaults);
        defaults.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "must-not-leak");
        List<Properties> snapshots = new ArrayList<>();
        List<List<?>> constructorArguments = new ArrayList<>();
        try (MockedConstruction<OioObjectChannelFactory> channels = mockConstruction(OioObjectChannelFactory.class,
                (factory, context) -> {
                    Properties props = (Properties) context.arguments().getFirst();
                    snapshots.add(props);
                    when(factory.getSoTimeout()).thenReturn(
                            Integer.parseInt(props.getProperty("com.kubling.sockets.soTimeout")));
                });
             MockedConstruction<SocketServerInstanceImpl> instances = mockConstruction(SocketServerInstanceImpl.class,
                     (instance, context) -> constructorArguments.add(context.arguments()))) {
            Properties first = new Properties();
            first.setProperty(SocketUtil.PROVIDER, "bcjsse");
            first.setProperty("com.kubling.sockets.synchronousTtl", "4000");
            SocketServerInstanceFactory bc = shared.createServerInstanceFactory(first);
            Properties second = new Properties();
            second.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "tls/unrelated-truststore.p12");
            SocketServerInstanceFactory jdk = shared.createServerInstanceFactory(second);
            first.setProperty(SocketUtil.PROVIDER, "invalid-after-creation");
            second.setProperty(SocketUtil.TRUSTSTORE_FILENAME, "invalid-after-creation");

            assertEquals("bcjsse", snapshots.get(0).getProperty(SocketUtil.PROVIDER));
            assertEquals("tls/truststore.p12", snapshots.get(0).getProperty(SocketUtil.TRUSTSTORE_FILENAME));
            assertEquals("default", snapshots.get(1).getProperty(SocketUtil.PROVIDER));
            assertEquals("tls/unrelated-truststore.p12", snapshots.get(1).getProperty(SocketUtil.TRUSTSTORE_FILENAME));
            HostInfo firstHost = new HostInfo("localhost",
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 31000));
            HostInfo failoverHost = new HostInfo("localhost",
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 31001));
            bc.getServerInstance(firstHost);
            bc.getServerInstance(failoverHost);
            jdk.getServerInstance(firstHost);

            verify(instances.constructed().get(0)).connect(channels.constructed().get(0));
            verify(instances.constructed().get(1)).connect(channels.constructed().get(0));
            verify(instances.constructed().get(2)).connect(channels.constructed().get(1));
            assertEquals(4000L, constructorArguments.get(0).get(1));
            assertEquals(4000L, constructorArguments.get(1).get(1));
            assertEquals(3000L, constructorArguments.get(2).get(1));
            assertEquals(1234, constructorArguments.get(0).get(2));
        }
    }

    @Test
    public void testGetConnectionUsesScopedFactory() throws Exception {
        SocketServerConnectionFactory shared = mock(SocketServerConnectionFactory.class, CALLS_REAL_METHODS);
        shared.initialize(new Properties());
        Properties props = new Properties();
        props.setProperty(KublingURL.CONNECTION.SERVER_URL, "mms://localhost:31000");
        List<SocketServerInstanceFactory> factories = new ArrayList<>();
        try (MockedConstruction<SocketServerConnection> ignored = mockConstruction(SocketServerConnection.class,
                (connection, context) -> {
                    factories.add((SocketServerInstanceFactory) context.arguments().getFirst());
                    assertEquals(true, context.arguments().get(1));
                    assertSame(props, context.arguments().get(3));
                })) {
            shared.getConnection(props);
            shared.getConnection(props);
        }
        assertEquals(2, factories.size());
        assertNotSame(shared, factories.get(0));
        assertNotSame(factories.get(0), factories.get(1));
    }
}
