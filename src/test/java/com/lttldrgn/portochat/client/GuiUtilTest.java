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

import java.awt.Color;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.swing.DefaultListModel;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.SwingUtilities;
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

    @Test
    void userColorsAreStableAndReadable() {
        Set<Color> colors = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            Color color = GuiUtil.getUserColor("user" + i);
            assertEquals(color, GuiUtil.getUserColor("user" + i));
            // The background of this user's own messages
            assertTrue(contrast(color, new Color(232, 240, 250)) >= 4.5, "Low contrast: " + color);
            colors.add(color);
        }
        assertEquals(10, colors.size());
        // This name has a negative hash code
        assertTrue("polygenelubricants".hashCode() < 0);
        assertTrue(colors.contains(GuiUtil.getUserColor("polygenelubricants")));
    }

    @Test
    void htmlColorsKeepLeadingZeros() {
        assertEquals("#00010a", GuiUtil.toHtmlColor(new Color(0, 1, 10)));
    }

    @Test
    void userListShowsColorsUnlessSelected() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JList<String> list = new JList<>();
            String name = "<html><b>name</b>";
            JLabel cell = (JLabel) GuiUtil.createUserRenderer()
                    .getListCellRendererComponent(list, name, 0, false, false);
            assertEquals(GuiUtil.getUserColor(name), cell.getForeground());
            assertEquals(null, cell.getClientProperty("html"));

            cell = (JLabel) GuiUtil.createUserRenderer()
                    .getListCellRendererComponent(list, name, 0, true, false);
            assertEquals(list.getSelectionForeground(), cell.getForeground());
        });
    }

    private static double contrast(Color dark, Color light) {
        return (luminance(light) + 0.05) / (luminance(dark) + 0.05);
    }

    private static double luminance(Color color) {
        return 0.2126 * linear(color.getRed()) + 0.7152 * linear(color.getGreen())
                + 0.0722 * linear(color.getBlue());
    }

    private static double linear(int channel) {
        double value = channel / 255.0;
        return (value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4));
    }
}
