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

import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.User;
import java.awt.Component;
import java.awt.Container;
import java.util.List;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JTextPane;
import javax.swing.SwingUtilities;
import javax.swing.plaf.basic.BasicHTML;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLDocument;
import org.junit.jupiter.api.Test;

/**
 * Tests that text from other users can't add HTML to the client
 */
class ChatPaneTest {

    private static final String IMAGE = "<img src=\"http://127.0.0.1:1/x.png\">";

    @Test
    void linksKeepTheirCaseAndAreEscaped() {
        assertEquals("a &lt;b&gt; <a href=\"http://Host/Path?x=1&amp;y=2\">http://Host/Path?x=1&amp;y=2</a>"
                + " and <a href=\"www.example.com\">www.example.com</a> end",
                ChatPane.convertLinks("a <b> http://Host/Path?x=1&y=2 and www.example.com end"));
    }

    @Test
    void invalidLinksStayText() {
        assertEquals("http://a&quot;&gt;&lt;img http://b&lt;",
                ChatPane.convertLinks("http://a\"><img http://b<"));
        assertEquals("", ChatPane.convertLinks(""));
    }

    @Test
    void textFromOthersIsShownAsItIs() throws Exception {
        ChatPane[] pane = new ChatPane[1];
        SwingUtilities.invokeAndWait(() -> pane[0] = ChatPane.createChatPane(null, "#c", "me", true));
        User user = new User();
        user.setName("<html>" + IMAGE + "joiner");

        pane[0].userJoinedEvent(user, true);
        pane[0].receiveMessage(IMAGE + "sender", false, IMAGE + "text &lt; x");
        pane[0].receiveMessage(IMAGE + "actor", true, IMAGE + "acts");
        pane[0].showInfoMessage(IMAGE + "info", null);
        pane[0].showInfoMessage(IMAGE + "warning", "disconnect");
        pane[0].updateUserList(List.of(user));

        SwingUtilities.invokeAndWait(() -> {
            HTMLDocument document = (HTMLDocument) find(pane[0]).getDocument();
            assertFalse(document.getIterator(HTML.Tag.IMG).isValid());
            String text = "";
            try {
                text = document.getText(0, document.getLength());
            } catch (javax.swing.text.BadLocationException ex) {
                throw new AssertionError(ex);
            }
            for (String expected : List.of(IMAGE + "joiner has joined", IMAGE + "sender: ",
                    IMAGE + "text &lt; x", IMAGE + "actor: ", IMAGE + "acts",
                    IMAGE + "info", IMAGE + "warning")) {
                assertTrue(text.contains(expected), expected + " not in " + text);
            }
        });
    }

    @Test
    void ownNameIsShownAsItIs() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            // The server decides what this user's name is
            ChatPane pane = ChatPane.createChatPane(null, "#c", IMAGE + "me", true);
            pane.processInputMessage("text");
            pane.processInputMessage("/me acts");

            HTMLDocument document = (HTMLDocument) find(pane).getDocument();
            assertFalse(document.getIterator(HTML.Tag.IMG).isValid());
            String text = "";
            try {
                text = document.getText(0, document.getLength());
            } catch (javax.swing.text.BadLocationException ex) {
                throw new AssertionError(ex);
            }
            assertTrue(text.contains(IMAGE + "me: text"), text);
            assertTrue(text.contains(IMAGE + "me: acts"), text);
        });
    }

    @Test
    void tooLongMessagesAreNotAccepted() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatPane pane = ChatPane.createChatPane(null, "#c", "me", true);
            String longest = "x".repeat(Settings.MAX_MESSAGE_LENGTH);
            assertFalse(pane.processInputMessage(longest + "x"));
            assertFalse(pane.processInputMessage("/me" + longest + "x"));
            assertFalse(find(pane).getText().contains("xxx"), "Rejected text is shown");

            assertTrue(pane.processInputMessage(longest));
            assertTrue(pane.processInputMessage("/me" + longest));
        });
    }

    @Test
    void namesInDialogsAreNotHtml() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            String name = "\"x\n<html><b>name</b>";
            assertTrue(hasHtmlLabel(new JOptionPane(name)), "JOptionPane no longer splits strings");
            assertFalse(hasHtmlLabel(new JOptionPane(GuiUtil.createPlainLabel(name))));
            assertFalse(hasHtmlLabel(new JOptionPane(GuiUtil.createPlainLabel("<html><b>name</b>"))));
        });
    }

    @Test
    void namesInListsAreNotHtml() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JLabel cell = (JLabel) GuiUtil.createPlainRenderer().getListCellRendererComponent(
                    new javax.swing.JList<>(), "<html><b>name</b>", 0, false, false);
            assertEquals("<html><b>name</b>", cell.getText());
            assertEquals(null, cell.getClientProperty("html"));
        });
    }

    @Test
    void namesInTabsAreNotHtml() {
        assertFalse(BasicHTML.isHTMLString(GuiUtil.plainTitle("<html><b>name</b>")));
        assertEquals("#channel", GuiUtil.plainTitle("#channel"));
    }

    private static boolean hasHtmlLabel(Container container) {
        boolean found = false;
        for (Component child : container.getComponents()) {
            found |= child instanceof JLabel label && label.getClientProperty(BasicHTML.propertyKey) != null;
            found |= child instanceof Container inner && hasHtmlLabel(inner);
        }
        return found;
    }

    private static JTextPane find(Container container) {
        JTextPane found = null;
        for (Component child : container.getComponents()) {
            if (child instanceof JTextPane textPane) {
                found = textPane;
            } else if (found == null && child instanceof Container inner) {
                found = find(inner);
            }
        }
        return found;
    }
}
