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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import javax.swing.DefaultListModel;
import org.junit.jupiter.api.Test;

class GuiUtilTest {

    @Test
    void addSortedKeepsNamesInOrder() {
        DefaultListModel<String> model = new DefaultListModel<>();
        for (String name : List.of("dave", "Bob", "alice", "bob", "Carol")) {
            assertTrue(GuiUtil.addSorted(model, name));
        }
        assertFalse(GuiUtil.addSorted(model, "Carol"));

        assertEquals(List.of("alice", "Bob", "bob", "Carol", "dave"),
                Collections.list(model.elements()));
    }
}
