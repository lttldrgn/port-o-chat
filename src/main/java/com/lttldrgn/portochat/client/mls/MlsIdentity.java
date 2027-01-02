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

import java.util.HexFormat;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;

/**
 * The username and long-lived signature key this client uses in MLS groups.
 * Use a separate key for each username, since a key can only be in a group once.
 */
public final class MlsIdentity {

    private static final Logger logger = Logger.getLogger(MlsIdentity.class.getName());
    private final String username;
    private final byte[] privateKey;
    private final byte[] publicKey;

    private MlsIdentity(String username, AsymmetricCipherKeyPair keyPair) throws Exception {
        this.username = username;
        privateKey = MlsManager.SUITE.serializeSignaturePrivateKey(keyPair.getPrivate());
        publicKey = MlsManager.SUITE.serializeSignaturePublicKey(keyPair.getPublic());
    }

    /**
     * Creates an identity with a new key
     *
     * @param username The user's name
     *
     * @return The identity (null if the key can't be generated)
     */
    public static MlsIdentity generate(String username) {
        MlsIdentity identity = null;
        try {
            identity = new MlsIdentity(username, MlsManager.SUITE.generateSignatureKeyPair());
        } catch (Exception ex) {
            logger.log(Level.SEVERE, "Unable to generate signature key", ex);
        }
        return identity;
    }

    /**
     * Restores an identity from a stored key
     *
     * @param username The user's name
     * @param privateKey The key returned by {@link #getPrivateKey()}
     *
     * @return The identity (null if the key isn't valid)
     */
    public static MlsIdentity fromPrivateKey(String username, byte[] privateKey) {
        MlsIdentity identity = null;
        try {
            identity = new MlsIdentity(username,
                    MlsManager.SUITE.deserializeSignaturePrivateKey(privateKey.clone()));
        } catch (Exception ex) {
            logger.log(Level.SEVERE, "Invalid signature key", ex);
        }
        return identity;
    }

    /**
     * Gets the name this identity is for
     *
     * @return The username
     */
    public String getUsername() {
        return username;
    }

    /**
     * Gets the key to store, so the identity can be used again later
     *
     * @return The private key, which must be kept secret
     */
    public byte[] getPrivateKey() {
        return privateKey.clone();
    }

    /**
     * Gets the key others use to check signatures of this identity
     *
     * @return The public signature key
     */
    byte[] getPublicKey() {
        return publicKey.clone();
    }

    /**
     * Gets the public part of this identity
     *
     * @return This identity as other members see it
     */
    public MlsMember toMember() {
        return new MlsMember(username, HexFormat.of().formatHex(publicKey));
    }
}
