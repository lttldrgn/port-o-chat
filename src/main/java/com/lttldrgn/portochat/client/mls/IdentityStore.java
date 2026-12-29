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
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps the signature key of each username in a file that only the current
 * operating system user can read, and finds the file with the keys that username trusts
 */
public class IdentityStore {

    private static final Logger logger = Logger.getLogger(IdentityStore.class.getName());
    private final Path directory;

    /**
     * Creates a store for the identities of this user
     *
     * @param directory Where to keep the files. Created when needed.
     */
    public IdentityStore(Path directory) {
        this.directory = directory;
    }

    /**
     * Loads the identity of a user, or creates it the first time
     *
     * @param username The user's name
     *
     * @return The identity (null if it can't be loaded or stored). An existing
     *         file is never replaced, because other users would see the new key
     *         as somebody else.
     */
    public MlsIdentity loadOrCreate(String username) {
        MlsIdentity identity = null;
        try {
            Path file = directory.resolve("identity-" + hash(username) + ".key");
            if (Files.exists(file)) {
                String encoded = Files.readString(file, StandardCharsets.US_ASCII).trim();
                identity = MlsIdentity.fromPrivateKey(username, Base64.getDecoder().decode(encoded));
            } else {
                MlsIdentity created = MlsIdentity.generate(username);
                if (created != null) {
                    write(file, Base64.getEncoder().encodeToString(created.getPrivateKey()));
                    identity = created;
                }
            }
        } catch (IOException | NoSuchAlgorithmException | IllegalArgumentException ex) {
            logger.log(Level.SEVERE, "Unable to load or store the encryption identity", ex);
        }
        return identity;
    }

    /**
     * Gets the keys of other users that a user trusts. Each username has its own
     * file, so accepting a changed key doesn't accept it for this computer's other
     * logins.
     *
     * @param username Name of the user that is logged in
     * @param server The address of the server
     *
     * @return The known keys (null if the file can't be determined)
     */
    public KnownKeys getKnownKeys(String username, String server) {
        KnownKeys knownKeys = null;
        try {
            knownKeys = new KnownKeys(directory.resolve("known-keys-" + hash(username)), server);
        } catch (NoSuchAlgorithmException ex) {
            logger.log(Level.SEVERE, "Unable to find the known keys", ex);
        }
        return knownKeys;
    }

    /**
     * Hashes a username, since names can have characters that aren't allowed in
     * file names
     *
     * @param username The name to hash
     *
     * @return The hash in hex
     *
     * @throws NoSuchAlgorithmException If SHA-256 isn't available
     */
    private static String hash(String username) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(username.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Writes a new file that only the current user can read
     *
     * @param file The file to create
     * @param content The text to write
     *
     * @throws IOException If the file already exists or can't be written
     */
    private void write(Path file, String content) throws IOException {
        Files.createDirectories(directory);
        // Move it in place when complete, so a crash can't leave half a key
        Path temporary = Files.createTempFile(directory, "identity", ".tmp");
        try {
            restrictToOwner(temporary);
            Files.writeString(temporary, content, StandardCharsets.US_ASCII);
            Files.move(temporary, file);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * Takes away access to a file from everybody except the current user
     *
     * @param file The file to protect
     *
     * @throws IOException If the permissions can't be changed
     */
    private static void restrictToOwner(Path file) throws IOException {
        PosixFileAttributeView posix =
                Files.getFileAttributeView(file, PosixFileAttributeView.class);
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString("rw-------"));
        } else if (acl != null) {
            // Not the file's owner, which can be a group when running as administrator
            UserPrincipal user = file.getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(System.getProperty("user.name"));
            acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        }
    }
}
