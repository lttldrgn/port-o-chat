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

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.text.DefaultCaret;
import com.lttldrgn.portochat.client.mls.EncryptedChat.UserKey;

/**
 * Shows the encryption keys of users, so they can compare them, and lets this
 * user accept keys that have changed
 */
public class EncryptionKeysDialog extends JDialog {

    private static final int TEXT_WIDTH = 420;
    private final ResourceBundle messages = ResourceBundle.getBundle("portochat/resource/MessagesBundle", java.util.Locale.getDefault());
    private final JPanel keyPanel = new JPanel();
    private final String myUserName;
    private final Supplier<List<UserKey>> keys;
    private final Predicate<UserKey> acceptor;

    /**
     * Creates the dialog without showing it
     *
     * @param parent Parent frame to attach to
     * @param myUserName Name of this user
     * @param keys Gets the keys to show
     * @param acceptor Accepts the changed key of a user, returns false if that
     *         failed
     */
    EncryptionKeysDialog(JFrame parent, String myUserName, Supplier<List<UserKey>> keys,
            Predicate<UserKey> acceptor) {
        super(parent);
        this.myUserName = myUserName;
        this.keys = keys;
        this.acceptor = acceptor;
        setTitle(messages.getString("EncryptionKeysDialog.title.EncryptionKeys"));
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        JTextArea explanation = createText(messages.getString("EncryptionKeysDialog.msg.Explanation"));
        explanation.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        getContentPane().add(explanation, BorderLayout.NORTH);

        keyPanel.setLayout(new BoxLayout(keyPanel, BoxLayout.PAGE_AXIS));
        keyPanel.setBorder(BorderFactory.createEmptyBorder(0, 10, 0, 10));
        // Keeps the keys together at the top
        JPanel top = new JPanel(new BorderLayout());
        top.add(keyPanel, BorderLayout.NORTH);
        JScrollPane scrollPane = new JScrollPane(top,
                JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scrollPane.getVerticalScrollBar().setUnitIncrement(16);
        scrollPane.setPreferredSize(new Dimension(480, 320));
        getContentPane().add(scrollPane, BorderLayout.CENTER);

        JButton close = new JButton(messages.getString("AboutDialog.button.Close"));
        close.addActionListener(e -> dispose());
        getContentPane().add(close, BorderLayout.SOUTH);
        getRootPane().setDefaultButton(close);

        showKeys();
        pack();
        setLocationRelativeTo(parent);
    }

    /**
     * Replaces the shown keys with the current ones
     */
    private void showKeys() {
        keyPanel.removeAll();
        for (UserKey key : keys.get()) {
            addKey(key);
        }
        keyPanel.revalidate();
        keyPanel.repaint();
    }

    /**
     * Adds the name and the keys of a user
     *
     * @param key What is known about the key of the user
     */
    private void addKey(UserKey key) {
        // Names come from other users
        JLabel name = GuiUtil.disableHtml(new JLabel());
        name.setText(key.username().equals(myUserName)
                ? key.username() + messages.getString("EncryptionKeysDialog.msg.You") : key.username());
        name.setFont(name.getFont().deriveFont(Font.BOLD));
        keyPanel.add(Box.createVerticalStrut(10));
        addLeftAligned(name);

        if (key.changedKey() != null) {
            addLeftAligned(createText(messages.getString("EncryptionKeysDialog.msg.KeyChanged")));
            if (key.knownKey() != null) {
                addLeftAligned(new JLabel(messages.getString("EncryptionKeysDialog.msg.OldKey")));
                addLeftAligned(createFingerprint(key.knownKey()));
            }
            addLeftAligned(new JLabel(messages.getString("EncryptionKeysDialog.msg.NewKey")));
            addLeftAligned(createFingerprint(key.changedKey()));
            JButton accept = new JButton(messages.getString("EncryptionKeysDialog.button.AcceptNewKey"));
            accept.addActionListener(e -> accept(key));
            addLeftAligned(accept);
        } else if (key.knownKey() != null) {
            addLeftAligned(createFingerprint(key.knownKey()));
        } else {
            addLeftAligned(createText(messages.getString("EncryptionKeysDialog.msg.NoKey")));
        }
    }

    /**
     * Adds a component below the others
     *
     * @param component The component to add
     */
    private void addLeftAligned(JComponent component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        keyPanel.add(component);
        keyPanel.add(Box.createVerticalStrut(3));
    }

    /**
     * Accepts the changed key of a user, and tells this user if that failed
     *
     * @param key The key as it was shown to this user
     */
    private void accept(UserKey key) {
        if (!acceptor.test(key)) {
            JOptionPane.showMessageDialog(this,
                    messages.getString("EncryptionKeysDialog.msg.NotAccepted"),
                    getTitle(), JOptionPane.ERROR_MESSAGE);
        }
        showKeys();
    }

    /**
     * Creates text that wraps and can be copied
     *
     * @param text The text to show
     *
     * @return A component that looks like a label
     */
    private static JTextArea createText(String text) {
        JTextArea area = new JTextArea();
        // Otherwise adding text scrolls the dialog down to it
        ((DefaultCaret) area.getCaret()).setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
        area.setText(text);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setEditable(false);
        area.setOpaque(false);
        area.setFont(new JLabel().getFont());
        // The preferred height is only right once the width for wrapping is known
        area.setSize(TEXT_WIDTH, Short.MAX_VALUE);
        return area;
    }

    /**
     * Creates text that shows a key in groups of characters
     *
     * @param key The key in hex
     *
     * @return A component with a fixed-width font
     */
    private static JTextArea createFingerprint(String key) {
        JTextArea area = createText(formatFingerprint(key));
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize() + 1));
        return area;
    }

    /**
     * Splits a key into groups that are easy to read out: two lines of eight
     *
     * @param key The key in hex
     *
     * @return The key in upper case, in groups of four characters
     */
    static String formatFingerprint(String key) {
        StringBuilder formatted = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            if (i > 0 && i % 4 == 0) {
                formatted.append(i % 32 == 0 ? '\n' : ' ');
            }
            formatted.append(key.charAt(i));
        }
        return formatted.toString().toUpperCase(Locale.ROOT);
    }
}
