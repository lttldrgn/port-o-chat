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
package com.lttldrgn.portochat.common.encryption;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.Arrays;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import com.lttldrgn.portochat.common.Util;

class EncryptionManagerTest {

    private static final byte[] MESSAGE = "hello".getBytes(StandardCharsets.UTF_8);

    private final EncryptionManager manager = EncryptionManager.getInstance();
    private final SecretKey secretKey = manager.generateServerSecretKey();

    @Test
    void secretKeyIs256Bits() {
        assertEquals(32, secretKey.getEncoded().length);
    }

    @Test
    void secretKeySurvivesTransferToClient() {
        PublicKey publicKey = manager.getClientPublicKey(manager.getClientEncodedPublicKey());

        byte[] encryptedKey = manager.encryptSecretKeyWithPublicKey(secretKey, publicKey);

        assertEquals(secretKey, manager.decodeSecretKeyWithPrivateKey(encryptedKey));
    }

    @Test
    void tamperedSecretKeyIsRejected() {
        byte[] encryptedKey = manager.encryptSecretKeyWithPublicKey(
                secretKey, manager.getClientPublicKey());
        encryptedKey[encryptedKey.length - 1] ^= 1;

        assertNull(manager.decodeSecretKeyWithPrivateKey(encryptedKey));
    }

    @Test
    void messageRoundTrips() {
        assertArrayEquals(MESSAGE, manager.decrypt(secretKey, manager.encrypt(secretKey, MESSAGE)));
    }

    @Test
    void consecutiveMessagesAreDecryptedTogether() {
        byte[] both = Util.concat(manager.encrypt(secretKey, MESSAGE),
                manager.encrypt(secretKey, MESSAGE));

        assertArrayEquals(Util.concat(MESSAGE, MESSAGE), manager.decrypt(secretKey, both));
    }

    @Test
    void sameMessageEncryptsDifferentlyEachTime() {
        assertFalse(Arrays.equals(manager.encrypt(secretKey, MESSAGE),
                manager.encrypt(secretKey, MESSAGE)));
    }

    @Test
    void changingAnyByteIsDetected() {
        byte[] encrypted = manager.encrypt(secretKey, MESSAGE);
        for (int i = 0; i < encrypted.length; i++) {
            byte[] tampered = encrypted.clone();
            tampered[i] ^= 1;
            assertEquals(0, manager.decrypt(secretKey, tampered).length, "byte " + i);
        }
    }

    @Test
    void nothingIsReturnedWhenALaterMessageIsTampered() {
        byte[] both = Util.concat(manager.encrypt(secretKey, MESSAGE),
                manager.encrypt(secretKey, MESSAGE));
        both[both.length - 1] ^= 1;

        assertEquals(0, manager.decrypt(secretKey, both).length);
    }

    @Test
    void emptyIvIsRejected() {
        // IV length 0, data length 16, data
        byte[] encrypted = new byte[4 + 4 + 16];
        encrypted[7] = 16;

        assertEquals(0, manager.decrypt(secretKey, encrypted).length);
    }

    @Test
    void wrongKeyIsRejected() {
        byte[] encrypted = manager.encrypt(secretKey, MESSAGE);

        assertEquals(0, manager.decrypt(manager.generateServerSecretKey(), encrypted).length);
    }
}
