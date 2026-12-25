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
package com.lttldrgn.portochat.common.network;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKey;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.Util;
import com.lttldrgn.portochat.common.protocol.DefaultData;
import com.lttldrgn.portochat.common.network.event.NetEvent;
import com.lttldrgn.portochat.common.network.event.NetListener;
import com.lttldrgn.portochat.common.network.handler.BufferHandler;
import com.lttldrgn.portochat.common.network.handler.ChatHandler;
import com.lttldrgn.portochat.common.protocol.ProtoMessage;
import com.lttldrgn.portochat.common.protocol.ProtoUtil;
import com.lttldrgn.portochat.server.UserDatabase;

/**
 * This class handles server and client TCP connections.
 * 
 * @author Mike
 */
public class ConnectionHandler {

    private static final Logger logger = Logger.getLogger(ConnectionHandler.class.getName());
    /** Largest frame that fits the unsigned short length prefix */
    static final int MAX_FRAME_LENGTH = 65535;
    private String name = "TCPSocket";
    
    private Socket clientSocket = null;
    private List<NetListener> listeners = null;
    private LinkedBlockingQueue<NetData> writeQueue = null;

    // A server has one task for each connected client
    private final Set<IncomingTask> incomingTasks = ConcurrentHashMap.newKeySet();
    private OutgoingThread outgoingThread = null;
    protected UserDatabase userDatabase = null;
    private User serverUser = null;
    private ChatHandler chatHandler = null; // only for a client
    private volatile boolean isClientSocket = false;

    /*
     * Public constructor
     * 
     * @param name The socket name
     */
    public ConnectionHandler(String name) {
        this.name = name;
        writeQueue = new LinkedBlockingQueue<>();
        userDatabase = UserDatabase.getInstance();
    }

    /**
     * This method connects to a specified host and port. Call this only once
     * per instance. Create a new ConnectionHandler to reconnect.
     *
     * @param host the hostname
     * @param port the port number
     *
     * @return true if successful
     *
     * @throws IOException If the connection can't be made
     */
    public boolean connect(String host, int port) throws IOException {

        serverUser = new User();
        serverUser.setHost(host);

        chatHandler = new ChatHandler();
        serverUser.addHandler(chatHandler);
        isClientSocket = true;
        clientSocket = new Socket(host, port);
        startProcessingThreads(clientSocket);

        return clientSocket.isConnected();
    }

    /**
     * Encrypts a client's connection from now on
     *
     * @param secretKey The key received from the server
     */
    public void setServerSecretKey(SecretKey secretKey) {
        chatHandler.setServerSecretKey(secretKey);
    }

    /**
     * Calling this method disconnects this socket from the remote host
     */
    public void disconnect() {
        if (outgoingThread != null) {
            outgoingThread.interrupt();
        }
        cleanup();
    }

    /**
     * This method starts the processing threads for the associated socket
     * 
     * @param socket The socket
     */
    protected void startProcessingThreads(Socket socket) {
        IncomingTask incomingTask = new IncomingTask(socket);
        incomingTasks.add(incomingTask);
        Thread.ofVirtual()
                .name("Incoming " + socket.getRemoteSocketAddress())
                .start(incomingTask);

        if (outgoingThread == null) {
            outgoingThread = new OutgoingThread();
            outgoingThread.start();
        }
    }

    /**
     * This method writes the data to the specified socket
     *
     * @param socket The socket
     * @param defaultData the data to be sent
     */
    public void writeData(Socket socket, DefaultData defaultData) {
        writeData(socket, defaultData, false);
    }

    /**
     * Writes a last message to the socket. The remote end then sees the end of
     * the stream, and the connection is cleaned up once it closes its side.
     * Closing the socket here instead could discard the message.
     *
     * @param socket The socket
     * @param defaultData the data to be sent
     */
    public void writeLastData(Socket socket, DefaultData defaultData) {
        writeData(socket, defaultData, true);
    }

    /**
     * Queues a message for the outgoing thread
     *
     * @param socket The socket
     * @param defaultData The data to be sent
     * @param last True to end the stream after this message
     */
    private void writeData(Socket socket, DefaultData defaultData, boolean last) {
        NetData netData = new NetData();
        netData.last = last;
        netData.socket = socket;
        defaultData.populate();
        netData.data = defaultData.toByteArray();
        netData.canBeEncrypted = defaultData.canBeEncrypted();
        writeQueue.offer(netData);
    }
    
    /**
     * Writes the data to the client socket
     * @param defaultData Data to write
     */
    public void writeData(DefaultData defaultData) {
        writeData(clientSocket, defaultData);
    }

    /**
     * This method is used to add listeners who wish to know about 
     * incoming DefaultData messages
     * 
     * @param listener the NetListener
     */
    public void addListener(NetListener listener) {
        if (listeners == null) {
            listeners = new CopyOnWriteArrayList<>();
        }
        listeners.add(listener);
    }

    /*
     * This method is used to remove listeners from knowing about
     * incoming DefaultData messages
     * 
     * @param listener the NetListener
     */
    public void removeListener(NetListener listener) {
        listeners.remove(listener);
    }

    /**
     * Fires incoming messages
     * 
     * @param socket The socket this message came from
     * @param defaultData the data that was received or generated
     * @param local true if the data was generated locally rather than received from the network
     */
    private void fireIncomingMessage(Socket socket, DefaultData defaultData, boolean local) {
        NetEvent e = new NetEvent(socket, defaultData, local);

        if (listeners != null) {

            for (NetListener l : listeners) {
                l.incomingMessage(e);
            }
        }
    }

    /*
     * @return The client socket
     */
    public Socket getClientSocket() {
        return clientSocket;
    }

    /**
     * @return The name of this socket
     */
    public String getName() {
        return name;
    }

    /**
     * Cleans up everything after socket is disconnected
     */
    protected synchronized void cleanup() {
        incomingTasks.forEach(IncomingTask::shutdown);
        if (clientSocket != null) {
            try {
                clientSocket.close();
            } catch (IOException ex) {
                logger.log(Level.FINE, "Error thrown closing socket", ex);
            } finally {
                clientSocket = null;
            }
        }

        writeQueue.clear();
        // Listeners are kept: each IncomingTask still has to report its disconnect
    }

    private List<BufferHandler> getHandlers(Socket socket) {
        User user = (serverUser != null
                ? serverUser : userDatabase.getUserOfSocket(socket));

        // user can be null if the socket disconnected after data was queued
        return (user != null ? user.getHandlers() : Collections.emptyList());
    }

    private void removeHandler(Socket socket, BufferHandler handler) {
        List<BufferHandler> handlers = getHandlers(socket);

        if (handlers != null) {
            handlers.remove(handler);
        }
    }

    /**
     * This class is used to processIncoming incoming data. Each connection
     * runs one of these on its own virtual thread.
     */
    private class IncomingTask implements Runnable {

        private final Socket incomingSocket;
        private DataInputStream inputStream;
        private User user = null;
        private volatile boolean processingIncoming = true;

        public IncomingTask(Socket incomingSocket) {
            this.incomingSocket = incomingSocket;
            user = userDatabase.getUserOfSocket(incomingSocket);
            try {
                inputStream = new DataInputStream(incomingSocket.getInputStream());
            } catch (IOException ex) {
                logger.log(Level.SEVERE, "Error getting inputstream", ex);
            }
        }

        /**
         * Read a single message from the stream
         *
         * @return The message without its length prefix (null if the connection
         *         was closed or failed)
         */
        private byte[] readMessage() {
            byte buffer[];
            try {
                int length = inputStream.readUnsignedShort();
                buffer = new byte[length];
                inputStream.readFully(buffer);
            } catch (EOFException ex) {
                // remote end closed the connection
                logger.log(Level.FINE, "End of stream", ex);
                buffer = null;
            } catch (IOException ex) {
                if (processingIncoming) {
                    // unexpected error so log error
                    logger.log(Level.SEVERE, "Error reading stream", ex);
                }
                buffer = null;
            }
            return buffer;
        }

        /**
         * Stops this task. Closing the socket ends a read in progress.
         */
        void shutdown() {
            processingIncoming = false;
            closeSocket();
        }

        private void closeSocket() {
            try {
                incomingSocket.close();
            } catch (IOException ex) {
                reportError(user, Level.INFO,
                        "Error when closing socket", ex);
            }
        }

        @Override
        public void run() {

            byte[] buffer;

            // inputStream is null if the socket closed before this task was created
            while (processingIncoming && inputStream != null
                    && (buffer = readMessage()) != null) {
                try {
                    processMessage(buffer);
                } catch (RuntimeException ex) {
                    // Leave the loop so the disconnect below still runs.
                    // Otherwise the user would never be cleaned up.
                    reportError(user, Level.SEVERE,
                            "Error processing message, disconnecting", ex);
                    break;
                }
            }

            try {
                sendUserDisconnect();
            } catch (RuntimeException ex) {
                reportError(user, Level.SEVERE,
                        "Error sending user disconnect", ex);
            } finally {
                closeSocket();
                incomingTasks.remove(this);
            }
        }
        
        /**
         * Runs a single message through the socket's handlers
         *
         * @param buffer The message read from the socket
         */
        private void processMessage(byte[] buffer) {
            for (BufferHandler handler : getHandlers(incomingSocket)) {

                // If finished go to next, remove on outgoing
                if (handler.isFinished()) {
                    continue;
                }

                handler.processIncoming(incomingSocket, buffer, buffer.length);

                // Retrieve any data that needs to be sent to listeners
                List<DefaultData> listenerDataList = handler.getListenerData();
                if (listenerDataList != null && !listenerDataList.isEmpty()) {
                    for (DefaultData defaultData : listenerDataList) {
                        fireIncomingMessage(incomingSocket, defaultData, false);
                    }
                }

                // Retrieve any data that needs to be sent to the socket
                List<DefaultData> socketDataList = handler.getSocketData();
                if (socketDataList != null && !socketDataList.isEmpty()) {
                    for (DefaultData defaultData : socketDataList) {

                        writeData(incomingSocket, defaultData);
                    }
                }

                // If this handler consumes the message, stop iterating
                if (handler.isMessageConsumed()) {
                    break;
                }
            }
        }

        /**
         * Sends a disconnect message for the user associated to this task
         * 
         */
        protected void sendUserDisconnect() {
            User theUser = null;
            if (!isClientSocket) {
                theUser = user;
                // this is a server so report which user has disconnected
                if (theUser == null) {
                    // Hasn't set a username yet
                    theUser = new User();
                    theUser.setName("unknown");
                    theUser.setHost(incomingSocket.getInetAddress().getHostName());
                }
            }
            ProtoMessage userConnectStatus = new ProtoMessage(ProtoUtil.createUserConnectionStatus(theUser, false));
            fireIncomingMessage(incomingSocket, userConnectStatus, true);
        }
    }

    /**
     * This class is used to processIncoming outgoing messages
     */
    private class OutgoingThread extends Thread {
        private volatile boolean processingOutbound = true;
        public OutgoingThread() {
            super("Outgoing Thread");
        }

        @Override
        public void run() {
            User user = null;
            // Write the data
            try {
                while (processingOutbound) {
                    NetData netData = writeQueue.take();

                    user = userDatabase.getUserOfSocket(netData.socket);
                    try {
                        writeNetData(netData, user);
                        if (netData.last) {
                            netData.socket.shutdownOutput();
                        }
                    } catch (IOException ex) {
                        reportError(user, Level.INFO, "Error ending output", ex);
                    } catch (RuntimeException ex) {
                        // drop this message but keep the thread alive, since
                        // it services every socket on the server
                        reportError(user, Level.SEVERE,
                                "Error writing data, message dropped", ex);
                    }
                }
            } catch (InterruptedException ex) {
                // if still processing then this is unexpected so log as SEVERE, otherwise FINE
                Level level = processingOutbound ? Level.SEVERE : Level.FINE;
                reportError(user, level, "Exiting outgoing thread due to interruption", ex);
            } finally {
                cleanup();
            }
        }

        /**
         * Runs the data through the socket's handlers and writes the result
         *
         * @param netData The data to write
         * @param user The user of the socket (can be null)
         */
        private void writeNetData(NetData netData, User user) {
            byte[] data;
            for (BufferHandler handler : getHandlers(netData.socket)) {

                if (handler.isFinished()
                        && (handler.getSocketData() == null
                        || handler.getSocketData().isEmpty())) {
                    // If the hander is finished and has no response,
                    // remove the handler
                    removeHandler(netData.socket, handler);
                    continue;
                }

                data = handler.processOutgoing(netData);

                if (data != null && data.length > MAX_FRAME_LENGTH) {
                    // The length prefix would be cut off, and the remote end
                    // couldn't make sense of anything sent after this
                    logger.log(Level.SEVERE, "Message of {0} bytes is too long, dropped",
                            data.length);
                } else if (data != null) {
                    try {
                        DataOutputStream dos = new DataOutputStream(
                                netData.socket.getOutputStream());
                        if (logger.isLoggable(Level.FINEST)) {
                            logger.log(Level.FINEST, "{0} is writing:{1}",
                                    new Object[]{handler, Util.byteArrayToHexString(data)});
                        }
                        dos.writeShort(data.length);
                        dos.write(data);
                        dos.flush();
                    } catch (IOException ex) {
                        if (isClientSocket) {
                            processingOutbound = false;
                            reportError(user, Level.INFO,
                                "Closing connection to server due to exception", ex);
                        } else {
                            // just log and let the IncomingTask code
                            // clean up the user information
                            reportError(user, Level.INFO,
                                "Closing connection to client due to exception", ex);
                        }
                        break;
                    }
                }

                // If handler is finished, remove it
                if (handler.isFinished()) {
                    removeHandler(netData.socket, handler);
                }

                // If this handler consumes the message, stop iterating
                if (handler.isMessageConsumed()) {
                    break;
                }
            }
        }

        @Override
        public void interrupt() {
            processingOutbound = false;
            super.interrupt();
        }
    }

    /**
     * Reports socket errors
     * 
     * @param user The user
     * @param level The level
     * @param message The message
     * @param ex The exception
     */
    private void reportError(User user, Level level,
            String message, Exception ex) {
        if (logger.isLoggable(level)) {
            StringBuilder sb = new StringBuilder();

            if (user != null) {
                sb.append(user.toString());
                sb.append("> ");
            }
            sb.append(message);

            logger.log(level, sb.toString(), ex);
        }
    }

    /*
     * Used to bundle up the socket and data byte array
     */
    public class NetData {

        public Socket socket = null;
        public byte[] data = null;
        public boolean canBeEncrypted;
        private boolean last = false;
        
        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(socket.getInetAddress());
            sb.append("> ");
            sb.append(Util.byteArrayToHexString(data));
            
            return sb.toString();
        }
    }
}
