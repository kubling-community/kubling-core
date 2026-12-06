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

import com.kubling.jdbc.JDBCPlugin;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;

import java.security.GeneralSecurityException;
import java.security.Provider;

/** Client-only TLS provider selection; no provider is registered with Security. */
final class JdbcTlsProvider {

    private JdbcTlsProvider() {
    }

    static Provider select(String selection) throws GeneralSecurityException {
        if (selection == null || "default".equalsIgnoreCase(selection.trim())) {
            return null;
        }
        if (!"bcjsse".equalsIgnoreCase(selection.trim())) {
            throw new GeneralSecurityException(JDBCPlugin.Util.getString("SocketUtil.invalid_provider", selection));
        }
        try {
            return BcBridge.create();
        } catch (RuntimeException | LinkageError e) {
            throw new GeneralSecurityException(JDBCPlugin.Util.getString("SocketUtil.bcjsse_unavailable"), e);
        }
    }

    // Load the optional BC classes only when this provider is selected.
    private static final class BcBridge {
        private static Provider create() {
            return new BouncyCastleJsseProvider(false, new BouncyCastleProvider());
        }
    }
}
