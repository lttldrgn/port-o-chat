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
package com.lttldrgn.portochat.common;

/**
 *
 * @author Mike
 */
public class Settings {
     public static final int DEFAULT_SERVER_PORT = 3456;
     /**
      * Version of the network protocol. Increase it with every change that
      * older clients or servers can't handle.
      */
     public static final int PROTOCOL_VERSION = 2;
     /** The most characters a user name can have */
     public static final int MAX_USER_NAME_LENGTH = 24;
     /** The most characters a channel name can have, including the leading # */
     public static final int MAX_CHANNEL_NAME_LENGTH = 25;
     /** The most characters a chat message can have */
     public static final int MAX_MESSAGE_LENGTH = 2048;
     public static final String COMMAND_PREFIX = "/";
}
