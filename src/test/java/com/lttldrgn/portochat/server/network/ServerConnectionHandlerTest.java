/*
 *  This file is a part of port-o-chat.
 *
 *  port-o-chat is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.lttldrgn.portochat.server.network;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import com.lttldrgn.portochat.common.network.ConnectionHandler;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;

/**
 * Tests the threading and shutdown of the server's connection handler
 */
class ServerConnectionHandlerTest {

    private static final long TIMEOUT_SECONDS = 5;

    @Test
    void disconnectWithoutClients() throws Exception {
        ServerConnectionHandler server = new ServerConnectionHandler("Server");
        server.bind(freePort());

        assertDoesNotThrow(server::disconnect);
    }

    @Test
    void disconnectClosesEveryClient() throws Exception {
        int clientCount = 3;
        CountDownLatch pingsReceived = new CountDownLatch(clientCount);
        CountDownLatch clientsClosed = new CountDownLatch(clientCount);
        AtomicBoolean allVirtual = new AtomicBoolean(true);
        List<ConnectionHandler> clients = new ArrayList<>();
        int port = freePort();
        ServerConnectionHandler server = new ServerConnectionHandler("Server");
        server.addListener(event -> {
            if (!event.isLocal()) {
                allVirtual.compareAndSet(true, Thread.currentThread().isVirtual());
                pingsReceived.countDown();
            }
        });
        server.bind(port);

        try {
            for (int i = 0; i < clientCount; i++) {
                ConnectionHandler client = new ConnectionHandler("TestClient");
                client.addListener(event -> {
                    // the only local event is the report of a closed connection
                    if (event.isLocal()) {
                        clientsClosed.countDown();
                    }
                });
                client.connect("127.0.0.1", port);
                clients.add(client);
                client.writeData(new ProtoMessage(ProtoUtil.createPing(0)));
            }
            assertTrue(pingsReceived.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "server did not receive every ping");
            assertTrue(allVirtual.get(), "messages not read on virtual threads");

            server.disconnect();

            assertTrue(clientsClosed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "a client was left connected");
        } finally {
            server.disconnect();
            clients.forEach(ConnectionHandler::disconnect);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
