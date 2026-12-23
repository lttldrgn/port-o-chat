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

import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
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
                byte[] error = new ProtoMessage(
                        ProtoUtil.createChannelDoesNotExistError("#gone")).toByteArray();
                DataOutputStream out = new DataOutputStream(client.getOutputStream());
                out.writeShort(error.length + 1);
                out.writeByte(0); // not encrypted
                out.write(error);
                out.flush();
                assertEquals("#gone", missing.get(10, TimeUnit.SECONDS));
            } finally {
                connection.disconnect();
            }
        }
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
