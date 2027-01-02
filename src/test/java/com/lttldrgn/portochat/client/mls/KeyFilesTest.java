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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the files that hold this user's keys and the known keys of others
 */
class KeyFilesTest {

    @TempDir
    private Path directory;

    @Test
    void identityIsKeptForEachName() throws Exception {
        IdentityStore store = new IdentityStore(directory.resolve("new"));

        MlsIdentity first = store.loadOrCreate("bob/..\u00fc:");

        assertArrayEquals(first.getPrivateKey(), store.loadOrCreate("bob/..\u00fc:").getPrivateKey());
        assertNotEquals(first.toMember().signatureKey(),
                store.loadOrCreate("carol").toMember().signatureKey());
        assertEquals(2, files(directory.resolve("new")).size());
    }

    @Test
    void onlyTheOwnerCanReadAnIdentity() throws Exception {
        new IdentityStore(directory).loadOrCreate("bob");

        Path file = files(directory).get(0);
        PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (posix != null) {
            assertEquals("rw-------", PosixFilePermissions.toString(posix.readAttributes().permissions()));
        } else {
            assertEquals(1, Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl().size());
        }
    }

    @Test
    void damagedIdentityIsNotReplaced() throws Exception {
        IdentityStore store = new IdentityStore(directory);
        store.loadOrCreate("bob");
        Path file = files(directory).get(0);
        Files.writeString(file, "damaged");

        Logger logger = Logger.getLogger("com.lttldrgn.portochat.client.mls");
        logger.setLevel(Level.OFF);
        try {
            assertNull(store.loadOrCreate("bob"));
        } finally {
            logger.setLevel(null);
        }
        assertEquals("damaged", Files.readString(file));
    }

    @Test
    void onlyTheFirstKeyOfAUserIsTrusted() {
        Path file = directory.resolve("new").resolve("known-keys");
        MlsMember bob = new MlsMember("bob smith", "aa");
        MlsMember impostor = new MlsMember("bob smith", "bb");

        assertTrue(new KnownKeys(file, "server:1").isTrusted(bob));
        // A new instance has to read them from the file
        KnownKeys known = new KnownKeys(file, "server:1");
        assertTrue(known.isTrusted(bob));
        assertFalse(known.isTrusted(impostor));
        assertFalse(known.isTrusted(impostor));
        assertTrue(known.isTrusted(new MlsMember("bob", "bb")));
        // Somebody else can have the name on another server
        assertTrue(new KnownKeys(file, "server:2").isTrusted(impostor));
    }

    @Test
    void acceptedKeyReplacesTheOldOne() throws Exception {
        Path file = directory.resolve("known-keys");
        KnownKeys known = new KnownKeys(file, "server:1");
        MlsMember old = new MlsMember("bob", "aa");
        MlsMember accepted = new MlsMember("bob", "bb");
        assertNull(known.getKey("bob"));
        assertTrue(known.isTrusted(old));

        assertTrue(known.accept(accepted));

        assertEquals("bb", new KnownKeys(file, "server:1").getKey("bob"));
        assertTrue(known.isTrusted(accepted));
        assertFalse(known.isTrusted(old));
    }

    @Test
    void acceptedKeyIsOnlyTrustedByThatLogin() {
        IdentityStore store = new IdentityStore(directory);
        KnownKeys alice = store.getKnownKeys("alice", "server:1");
        KnownKeys carol = store.getKnownKeys("carol", "server:1");
        MlsMember old = new MlsMember("bob", "aa");
        MlsMember changed = new MlsMember("bob", "bb");
        assertTrue(alice.isTrusted(old));
        assertTrue(carol.isTrusted(old));

        assertTrue(alice.accept(changed));

        assertTrue(store.getKnownKeys("alice", "server:1").isTrusted(changed));
        assertFalse(carol.isTrusted(changed));
        assertTrue(carol.isTrusted(old));
    }

    private static List<Path> files(Path directory) throws Exception {
        try (Stream<Path> files = Files.list(directory)) {
            return files.toList();
        }
    }
}
