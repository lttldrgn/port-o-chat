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

/**
 * Decides whether a signature key belongs to the user claiming it. MLS proves
 * that a member holds a key, but not whose key it is.
 */
@FunctionalInterface
public interface MemberVerifier {

    /**
     * Called for every member that is new to a group, or new to this client
     * because it just joined
     *
     * @param member The member to check
     *
     * @return false to reject the change that would bring in the member
     */
    boolean isTrusted(MlsMember member);
}
