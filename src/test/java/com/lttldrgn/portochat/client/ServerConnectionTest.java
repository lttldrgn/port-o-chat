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
package com.lttldrgn.portochat.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.proto.Portochat.PortoChatMessage;
import com.lttldrgn.portochat.server.Server;
import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ServerConnectionTest {

    @Test
    void listenerIsToldWhenServerClosesConnection() throws Exception {
        CompletableFuture<Object> lost = new CompletableFuture<>();
        ServerDataListener listener = listenFor("serverConnectionLost", lost);

        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection();
            connection.addDataListener(listener);
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try {
                serverSocket.accept().close();
                assertSame(connection, lost.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    @Test
    void listenerIsToldWhenChannelDoesNotExist() throws Exception {
        CompletableFuture<Object> missing = new CompletableFuture<>();
        ServerDataListener listener = listenFor("channelDoesNotExist", missing);

        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection();
            connection.addDataListener(listener);
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try (Socket client = serverSocket.accept()) {
                sendUnencrypted(client, ProtoUtil.createChannelDoesNotExistError("#gone"));
                assertEquals("#gone", missing.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    @Test
    void clientLogsInToRealServer() throws Exception {
        int port;
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            port = serverSocket.getLocalPort();
        }
        CompletableFuture<Object> loggedIn = new CompletableFuture<>();
        Server server = new Server();
        assertTrue(server.bind(port));
        try {
            ServerConnection connection = new ServerConnection();
            connection.addDataListener(listenFor("handleServerConnection", loggedIn));
            connection.setUsername("realclient");
            connection.connectToServer(InetAddress.getLoopbackAddress().getHostAddress(), port);
            try {
                assertEquals("realclient", loggedIn.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        } finally {
            server.shutdown();
        }
    }

    @Test
    void listenerIsToldWhenServerRejectsVersion() throws Exception {
        assertIncompatible(ProtoUtil.createIncompatibleVersionError(Settings.PROTOCOL_VERSION + 1));
    }

    @Test
    void listenerIsToldWhenServerHasAnotherVersion() throws Exception {
        assertIncompatible(ProtoUtil.createHello(Settings.PROTOCOL_VERSION + 1));
    }

    @Test
    void listenerIsToldWhenServerHasNoVersion() throws Exception {
        // Older servers ignore the Hello and only answer the public key
        assertIncompatible(ProtoUtil.createSetServerSharedKey(new byte[]{1, 2, 3}));
    }

    private static void assertIncompatible(PortoChatMessage reply) throws Exception {
        CompletableFuture<Object> incompatible = new CompletableFuture<>();
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (ServerSocket serverSocket = new ServerSocket(0, 1, loopback)) {
            ServerConnection connection = new ServerConnection();
            connection.addDataListener(listenFor("incompatibleServer", incompatible));
            connection.connectToServer(loopback.getHostAddress(), serverSocket.getLocalPort());
            try (Socket client = serverSocket.accept()) {
                sendUnencrypted(client, reply);
                assertSame(connection, incompatible.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
    }

    private static void sendUnencrypted(Socket client, PortoChatMessage message) throws Exception {
        byte[] data = new ProtoMessage(message).toByteArray();
        DataOutputStream out = new DataOutputStream(client.getOutputStream());
        out.writeShort(data.length + 1);
        out.writeByte(0); // not encrypted
        out.write(data);
        out.flush();
    }

    /** Creates a listener that completes the future with the named method's first argument */
    private static ServerDataListener listenFor(String methodName, CompletableFuture<Object> result) {
        return (ServerDataListener) Proxy.newProxyInstance(
                ServerDataListener.class.getClassLoader(),
                new Class<?>[]{ServerDataListener.class},
                (proxy, method, args) -> {
                    if (method.getName().equals(methodName)) {
                        result.complete(args[0]);
                    }
                    return null;
                });
    }
}
