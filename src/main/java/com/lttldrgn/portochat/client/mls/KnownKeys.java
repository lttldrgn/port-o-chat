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
package com.lttldrgn.portochat.client.mls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Remembers the first signature key seen for each username, and only trusts
 * that key until the user accepts another one. Names are only unique on one server, so the keys are
 * kept for each server.
 */
public class KnownKeys implements MemberVerifier {

    private static final Logger logger = Logger.getLogger(KnownKeys.class.getName());
    private final Path file;
    private final String server;

    /**
     * Creates a view of the known keys for one server
     *
     * @param file The file to keep the keys in. Created when needed.
     * @param server The address of the server
     */
    public KnownKeys(Path file, String server) {
        this.file = file;
        this.server = server;
    }

    @Override
    public boolean isTrusted(MlsMember member) {
        boolean trusted = false;
        try {
            String known = find(member.username());
            if (known == null) {
                store(member);
                trusted = true;
            } else {
                trusted = known.equals(member.signatureKey());
            }
        } catch (IOException ex) {
            // Without the file a changed key would go unnoticed
            logger.log(Level.SEVERE, "Unable to check the key of " + member.username(), ex);
        }
        return trusted;
    }

    /**
     * Gets the trusted key of a user
     *
     * @param username Name of the user
     *
     * @return The key in hex (null if there is none, or the file can't be read)
     */
    public String getKey(String username) {
        String key = null;
        try {
            key = find(username);
        } catch (IOException ex) {
            logger.log(Level.SEVERE, "Unable to read the key of " + username, ex);
        }
        return key;
    }

    /**
     * Trusts this key from now on, instead of the user's earlier one
     *
     * @param member The user and the new key
     *
     * @return false if the key can't be stored
     */
    public boolean accept(MlsMember member) {
        boolean accepted = false;
        try {
            store(member);
            accepted = true;
        } catch (IOException ex) {
            logger.log(Level.SEVERE, "Unable to store the key of " + member.username(), ex);
        }
        return accepted;
    }

    /**
     * Reads the file every time, since other running clients with the same login
     * also add to it
     *
     * @param username Name of the user
     *
     * @return The last key stored for the user (null if there is none)
     *
     * @throws IOException If the file can't be read
     */
    private String find(String username) throws IOException {
        String key = null;
        if (Files.exists(file)) {
            String prefix = prefix(username);
            for (String line : Files.readAllLines(file, StandardCharsets.US_ASCII)) {
                if (line.startsWith(prefix)) {
                    key = line.substring(prefix.length());
                }
            }
        }
        return key;
    }

    /**
     * Adds a key to the end of the file
     *
     * @param member The user and the key
     *
     * @throws IOException If the file can't be written
     */
    private void store(MlsMember member) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        Files.writeString(file, prefix(member.username()) + member.signatureKey() + "\n",
                StandardCharsets.US_ASCII, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * Gets the start of the lines for a user. The parts are encoded, because names
     * can contain any character.
     *
     * @param username Name of the user
     *
     * @return The encoded server and username, each followed by a space
     */
    private String prefix(String username) {
        return encode(server) + " " + encode(username) + " ";
    }

    private static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
