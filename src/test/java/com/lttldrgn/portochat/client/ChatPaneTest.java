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
import com.lttldrgn.portochat.common.Util;
import java.awt.Component;
import java.awt.Container;
import java.awt.geom.Rectangle2D;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Pattern;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JTextPane;
import javax.swing.SwingUtilities;
import javax.swing.plaf.basic.BasicHTML;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLDocument;
import org.junit.jupiter.api.Test;

/**
 * Tests how messages are shown, and that text from other users can't add HTML to
 * the client
 */
class ChatPaneTest {

    private static final String IMAGE = "<img src=\"http://127.0.0.1:1/x.png\">";
    private static final String TIME = "\\d{1,2}:\\d\\d \\S+";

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
            for (String expected : List.of(IMAGE + "joiner has joined", IMAGE + "sender ",
                    IMAGE + "text &lt; x", IMAGE + "actor " + IMAGE + "acts", IMAGE + "acts",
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
            assertTrue(Pattern.compile(Pattern.quote(IMAGE + "me ") + TIME + "\\s*text\\s*"
                    + TIME + " " + Pattern.quote(IMAGE + "me acts")).matcher(text).find(), text);
        });
    }

    @Test
    void dateIsShownAboveTheFirstLineOfADay() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatPane pane = ChatPane.createChatPane(null, "#c", "me", false);
            LocalDateTime lateToday = LocalDate.now().atTime(23, 59);
            LocalDateTime tomorrow = lateToday.plusMinutes(1);
            String date = Pattern.quote(Util.formatDate(tomorrow.toLocalDate()));
            pane.showMessage("bob", false, "one", false, lateToday);
            assertEquals(1, count(pane, "bob " + TIME));

            // Not grouped with the message from the day before
            pane.showMessage("bob", false, "two", false, tomorrow);
            pane.showMessage("alice", false, "three", false, tomorrow);
            pane.showMessage("alice", true, "acts", false, tomorrow);
            assertEquals(1, count(pane, date + "\\s*bob " + TIME + "\\s*two"));
            assertEquals(1, count(pane, "alice " + TIME + "\\s*three"));
            assertEquals(1, count(pane, date));

            pane.showMessage("alice", true, "acts", false, tomorrow.plusDays(1));
            String nextDate = Pattern.quote(Util.formatDate(tomorrow.toLocalDate().plusDays(1)));
            assertEquals(1, count(pane, nextDate + "\\s*" + TIME + " alice acts"));
        });
    }

    @Test
    void messagesInARowShareTheNameAndTime() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatPane pane = ChatPane.createChatPane(null, "#c", "me", false);
            LocalDateTime time = LocalDate.now().atTime(12, 0);
            pane.showMessage("bob", false, "one", false, time);
            pane.showMessage("bob", false, "two", false, time.plusMinutes(4));
            assertEquals(1, count(pane, "bob " + TIME + "\\s*one\\s*two"));

            // The time is measured from the one that is shown
            pane.showMessage("bob", false, "three", false, time.plusMinutes(5));
            assertEquals(2, count(pane, "bob " + TIME));
            pane.showMessage("bob", false, "four", false, time);
            assertEquals(3, count(pane, "bob " + TIME), "Clock was set back");

            pane.showMessage("alice", false, "five", false, time);
            pane.showMessage("bob", false, "six", false, time);
            assertEquals(4, count(pane, "bob " + TIME), "Another user wrote");
            pane.showMessage("bob", false, "seven", true, time);
            assertEquals(5, count(pane, "bob " + TIME), "Own message");

            pane.showMessage("bob", true, "acts", true, time);
            pane.showMessage("bob", false, "eight", true, time);
            assertEquals(6, count(pane, "bob " + TIME), "After an action");
            pane.processInputMessage("/unknown");
            pane.showMessage("bob", false, "nine", true, time);
            assertEquals(7, count(pane, "bob " + TIME), "After another line");
            pane.processInputMessage("/clear");
            pane.showMessage("bob", false, "eleven", true, time);
            assertEquals(1, count(pane, "bob " + TIME), "After clearing");
        });
    }

    private static int count(ChatPane pane, String regex) {
        HTMLDocument document = (HTMLDocument) find(pane).getDocument();
        try {
            return (int) Pattern.compile(regex)
                    .matcher(document.getText(0, document.getLength())).results().count();
        } catch (javax.swing.text.BadLocationException ex) {
            throw new AssertionError(ex);
        }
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
    void longTextWithoutSpacesWraps() throws Exception {
        String words = "Lorem ipsum dolor sit amet ".repeat(20).trim();
        for (String text : List.of("x".repeat(300), "see https://example.com/" + "path/segment-".repeat(25),
                words.replace(' ', '\u00a0'))) {
            SwingUtilities.invokeAndWait(() -> {
                ChatPane pane = ChatPane.createChatPane(null, "#c", "me", true);
                LocalDateTime time = LocalDate.now().atTime(12, 0);
                pane.showMessage("bob", false, words, false, time);
                pane.showMessage("bob", false, text, false, time);
                pane.showMessage("bob", true, text, false, time);
                pane.setSize(600, 400);
                // The scroll bar changes the width, so this takes more than one pass
                for (int i = 0; i < 3; i++) {
                    layOut(pane);
                }

                JTextPane view = find(pane);
                assertTrue(view.getParent().getWidth() > 0, "No layout");
                assertEquals(view.getParent().getWidth(), view.getWidth(), "Wider than visible for " + text);
                assertWraps(view, words, true);
                assertWraps(view, text, false);
            });
        }
    }

    /**
     * Checks that text is shown unchanged, on several lines and within the view
     *
     * @param view The view that shows the text
     * @param expected The text to look for
     * @param wholeWords True if no word may be split between lines
     */
    private static void assertWraps(JTextPane view, String expected, boolean wholeWords) {
        try {
            String text = view.getDocument().getText(0, view.getDocument().getLength());
            int start = text.indexOf(expected);
            assertTrue(start >= 0, expected + " not in " + text);
            int lines = 1;
            for (int i = start + 1; i < start + expected.length(); i++) {
                Rectangle2D previous = view.modelToView2D(i - 1);
                Rectangle2D current = view.modelToView2D(i);
                assertTrue(current.getX() <= view.getWidth(), "Outside of the view");
                if (current.getY() > previous.getY()) {
                    lines++;
                    assertTrue(!wholeWords || text.charAt(i - 1) == ' ', "Word is split");
                }
            }
            assertTrue(lines > 1, "Not wrapped: " + expected);
        } catch (javax.swing.text.BadLocationException ex) {
            throw new AssertionError(ex);
        }
    }

    // validate() does nothing without a window
    private static void layOut(Container container) {
        container.doLayout();
        for (Component child : container.getComponents()) {
            if (child instanceof Container inner) {
                layOut(inner);
            }
        }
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
