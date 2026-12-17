/*
 * Copyright 2025 VK
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package one.nio.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLException;

import org.junit.Assume;
import org.junit.Test;

import one.nio.os.NativeLibrary;
import one.nio.rpc.InMemoryRpcServerMetrics;
import one.nio.rpc.RpcServer;
import one.nio.rpc.RpcServerListener.ParseStage;
import one.nio.rpc.RpcSession;
import one.nio.server.AcceptorConfig;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

/**
 * Exercises RPC parse metrics with a controlled body read failure.
 */
public class RpcSessionReadFailureTest {
    /**
     * Counts the same I/O failure only when the HTTP body read range is invalid.
     */
    @Test
    public void countsBodyReadSslExceptionOnlyForAnInvalidHttpRange() throws Exception {
        Assume.assumeTrue(NativeLibrary.IS_SUPPORTED);

        ServerConfig config = new ServerConfig();
        config.selectors = 1;
        AcceptorConfig acceptor = new AcceptorConfig();
        acceptor.address = "127.0.0.1";
        config.acceptors = new AcceptorConfig[]{acceptor};
        RpcServer<Void> server = new RpcServer<>(config);
        InMemoryRpcServerMetrics metrics = server.rpcMetrics();
        SSLException failure = new SSLException("controlled body read failure");
        try (Selector selector = new JavaSelector()) {
            assertReadFailure(server, selector, failure, 1);
            assertEquals(0, metrics.getParseErrors(ParseStage.HTTP_HEADER));

            assertReadFailure(server, selector, failure, -1);
            assertEquals(1, metrics.getParseErrors(ParseStage.HTTP_HEADER));
            assertEquals(0, metrics.getParseErrors(ParseStage.FRAME));
            assertEquals(0, metrics.getParseErrors(ParseStage.DESERIALIZATION));
        } finally {
            server.stop();
        }
    }

    private static void assertReadFailure(RpcServer<Void> server, Selector selector,
                                          SSLException failure, int remaining) throws IOException {
        byte[] header = ("POST / HTTP/1.1\r\nContent-Length: " + remaining + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        // A detached socket: every read is handled by this test double.
        Socket socket = new NativeSocket(-1) {
            @Override
            public int read(byte[] data, int offset, int count, int flags) throws IOException {
                if (offset == header.length) {
                    assertEquals(remaining, count);
                    throw failure;
                }
                int length = Math.min(count, header.length - offset);
                System.arraycopy(header, offset, data, offset, length);
                return length;
            }
        };
        ReadFailureSession session = new ReadFailureSession(socket, server, selector);
        assertSame(failure, assertThrows(SSLException.class, session::readRequest));
    }

    private static final class ReadFailureSession extends RpcSession<Void, Void> {
        ReadFailureSession(Socket socket, RpcServer<Void> server, Selector selector) {
            super(socket, server);
            this.selector = selector;
        }

        void readRequest() throws Exception {
            processRead(null);
        }
    }
}
