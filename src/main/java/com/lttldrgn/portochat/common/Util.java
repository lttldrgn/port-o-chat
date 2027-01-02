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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;

/**
 *
 * @author Mike
 */
public class Util {

    public static final int MASK_1_BIT = 0x1;
    public static final int MASK_2_BIT = 0x3;
    public static final int MASK_3_BIT = 0x7;
    public static final int MASK_4_BIT = 0xF;
    public static final int MASK_8_BIT = 0xFF;
    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("MMM-dd hh:mm.ssa");
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL);
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("h:mm a");

    private Util() {
        // hide default constructor for utility class
    }

    public static int getBitValue(int value, int bitStart, int bitMask) {
        if (bitStart > 0) {
            value = value >> bitStart;
        }
        return value & bitMask;
    }

    public static String getTimestamp() {
        return LocalDateTime.now().format(TIMESTAMP_FORMAT);
    }

    /**
     * Formats a time without its date or seconds
     *
     * @param time The time to format
     *
     * @return The time of day
     */
    public static String formatTime(LocalDateTime time) {
        return time.format(TIME_FORMAT);
    }

    /**
     * Formats a date with its weekday, in the user's language
     *
     * @param date The date to format
     *
     * @return The full date
     */
    public static String formatDate(LocalDate date) {
        return date.format(DATE_FORMAT);
    }

    public static byte[] concat(byte[] a, byte[] b) {
        byte[] c = new byte[a.length + b.length];
        System.arraycopy(a, 0, c, 0, a.length);
        System.arraycopy(b, 0, c, a.length, b.length);

        return c;
    }

    /**
     * Checks the length of a user name
     *
     * @param name The name to check
     *
     * @return true if the name isn't empty or too long
     */
    public static boolean isValidUserName(String name) {
        return !name.isEmpty() && name.length() <= Settings.MAX_USER_NAME_LENGTH;
    }

    /**
     * Checks the length of a channel name
     *
     * @param name The name to check, including the leading #
     *
     * @return true if the name isn't empty or too long
     */
    public static boolean isValidChannelName(String name) {
        return !name.isEmpty() && name.length() <= Settings.MAX_CHANNEL_NAME_LENGTH;
    }
}