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
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.text.MessageFormat;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextPane;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import javax.swing.event.HyperlinkEvent;
import javax.swing.event.HyperlinkListener;
import javax.swing.text.BadLocationException;
import javax.swing.text.Element;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.HTMLEditorKit;
import com.lttldrgn.portochat.client.mls.EncryptedChat;
import com.lttldrgn.portochat.common.Settings;
import com.lttldrgn.portochat.common.User;
import com.lttldrgn.portochat.common.Util;
import java.util.ResourceBundle;

/**
 *
 * @author Brandon
 */
public class ChatPane extends JPanel implements PropertyChangeListener {

    private static final Logger logger =
            Logger.getLogger(ChatPane.class.getName());
    private static final String MESSAGE_STYLE = "message";
    private static final String OWN_MESSAGE_STYLE = "own";
    // How long messages are shown below the same name and time
    private static final Duration GROUP_DURATION = Duration.ofMinutes(5);
    private static final Color BLOCKED_COLOR = new Color(180, 0, 0);
    private final ResourceBundle messages = ResourceBundle.getBundle("portochat/resource/MessagesBundle", java.util.Locale.getDefault());
    private DefaultListModel<String> participantListModel = null;
    private JList<String> participantList = null;
    private JPopupMenu viewPaneRightClickMenu;
    private final JTextPane viewPane = new JTextPane();
    private final JTextArea textEntry = new JTextArea();
    private String recipient = null;
    private String myUserName = null;
    private ServerConnectionProvider serverConnectionProvider = null;
    private boolean isChannel = false;
    private Element chatTextElement = null; // element that chat text is inserted
    private HTMLDocument htdoc = null;
    private LocalDate lastDate = LocalDate.now(); // day of the last line
    // The name and time that a following message can be grouped under, the user
    // is null if the next message needs its own
    private String groupUser = null;
    private String groupStyle = null;
    private LocalDateTime groupTime = null;
    private final Client rootWindow;
    private final JLabel encryptionLabel = new JLabel();
    private final JButton verifyKeys = new JButton(messages.getString("ChatPane.button.VerifyKeys"));

    /**
     * Creates a Chat Pane
     *
     * @param rootWindow Provider of the server connection, null if the pane is
     * only an example
     * @param recipient Recipient of messages coming from this chat pane, either
     * a user name or channel name
     * @param myName Name of this user
     * @param isChannel True if this chat pane is a channel
     */
    private ChatPane(Client rootWindow, String recipient,
            String myName, boolean isChannel) {
        this.rootWindow = rootWindow;
        serverConnectionProvider = rootWindow;
        this.recipient = recipient;
        this.myUserName = myName;
        this.isChannel = isChannel;
    }

    private void init() {
        // construct GUI
        setLayout(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(3, 3, 3, 3);
        c.fill = GridBagConstraints.BOTH;
        c.gridx = 0;
        c.gridy = 0;
        c.weightx = 0.8;
        c.weighty = 0.9;
        JScrollPane viewScroll = new JScrollPane(viewPane);
        viewScroll.setPreferredSize(new Dimension(400, 400));
        viewScroll.setMinimumSize(new Dimension(200, 200));
        add(viewScroll, c);
        viewPane.setEditable(false);

        if (isChannel) {
            participantListModel = new DefaultListModel<>();
            participantList = new JList<>(participantListModel);
            participantList.setCellRenderer(GuiUtil.createUserRenderer());

            participantList.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() >= 2) {
                        String contact = participantList.getSelectedValue();
                        if (contact != null) {
                            rootWindow.showUserChatPane(contact);
                        }
                    }
                }
            });
            c.gridx = 1;
            c.weightx = 0.2;
            JScrollPane participantScroll = new JScrollPane(participantList);
            participantScroll.setPreferredSize(new Dimension(100, 300));
            participantScroll.setMinimumSize(new Dimension(100, 100));
            add(participantScroll, c);
            
            //set up gridwidth for next component
            c.gridwidth = 2;
        }

        c.gridx = 0;
        c.gridy = 1;
        c.weightx = 0.8;
        c.weighty = 0.1;
        JScrollPane textEntryScroll = new JScrollPane(textEntry);
        textEntryScroll.setPreferredSize(new Dimension(500, 50));
        add(textEntryScroll, c);

        // there is no window when this is only an example
        if (rootWindow != null) {
            JPanel encryptionPanel = new JPanel(new BorderLayout(5, 0));
            encryptionPanel.add(encryptionLabel, BorderLayout.CENTER);
            encryptionPanel.add(verifyKeys, BorderLayout.LINE_END);
            verifyKeys.addActionListener(e -> rootWindow.showEncryptionKeys(getUsernames()));
            c.gridy = 2;
            c.weighty = 0;
            add(encryptionPanel, c);
            updateEncryptionStatus();
        }
        
        textEntry.addKeyListener(new KeyAdapter() {

            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER) {

                    String text = textEntry.getText();
                    // A message that is too long stays, so it can be shortened
                    if (!text.isEmpty() && processInputMessage(text)) {
                        textEntry.setText("");
                    }
                    e.consume();
                }
            }
        });

        if (isChannel) {
            ArrayList<User> me = new ArrayList<>();
            User user = new User();
            user.setName(myUserName);
            me.add(user);
            addParticipants(me);
        }
        initStyles(viewPane);
        setupRightClickMenu();
        // disabling for now... not being used at the moment and is a memory 
        // leak anyway because we were not unregistering on pane close
        //ThemeManager.getInstance().addThemeListener(this);
        
        viewPane.addHyperlinkListener(new HyperlinkListener() {

            @Override
            public void hyperlinkUpdate(HyperlinkEvent e) {
                if (e.getEventType() == HyperlinkEvent.EventType.ACTIVATED) {
                    if (Desktop.isDesktopSupported()) {
                        Desktop desktop = Desktop.getDesktop();
                        if (desktop.isSupported(Desktop.Action.BROWSE)) {
                            try {
                                desktop.browse(URI.create(e.getDescription()));
                                textEntry.requestFocusInWindow();
                                viewPane.setCaretPosition(
                                        viewPane.getStyledDocument().getLength());
                            } catch (IOException ex) {
                                JOptionPane.showMessageDialog(viewPane, 
                                        messages.getString("ChatPane.msg.CouldNotLaunchDefaultBrowserSeeLogForReason"));
                                logger.log(Level.INFO, 
                                        messages.getString("ChatPane.msg.CouldNotLaunchBrowser"), ex);
                            }
                        }
                    }
                }
            }
            
        });
    }
    
    private void initStyles(JTextPane viewPane) {
        viewPane.setEditorKit(new HTMLEditorKit());
        
        htdoc = (HTMLDocument) viewPane.getStyledDocument();
        resetViewPane();
    }
    
    private void resetViewPane() {
        StringBuilder startContent = new StringBuilder();
        startContent.append("<html><head>");

        // define styles
        startContent.append("<style type=\"text/css\">");
        startContent.append(".joinpart {color:rgb(0, 153, 0); font-style:italic}");
        startContent.append(".header {padding-top:3px; font-size:16pt}");
        startContent.append("." + MESSAGE_STYLE + " {padding-bottom:3px}");
        startContent.append("." + OWN_MESSAGE_STYLE + " {padding-bottom:3px; background-color:rgb(232, 240, 250)}");
        startContent.append(".date {margin-top:8px; margin-bottom:5px; padding:3px; text-align:center; "
                + "font-weight:bold; color:rgb(70, 70, 70); background-color:rgb(228, 228, 228)}");
        startContent.append(".time {color:rgb(100, 100, 100)}");
        startContent.append(".headertime {color:rgb(100, 100, 100); font-size:11pt}");
        startContent.append(".bold {font-weight:bold; }");
        startContent.append(".boldaction {font-weight:bold; font-style:italic}");
        startContent.append(".action {color:rgb(145, 25, 139); font-style:italic}");
        startContent.append(".disconnect {color:rgb(0, 0, 153); font-style:italic}");
        startContent.append(".unknowncommand {color:rgb(219, 90, 39); font-style:italic}");
        startContent.append("</style>");

        startContent.append("</head><body id=\"body\">");
        startContent.append("<div id=\"chatText\"></div>");
        startContent.append("</body></html>");
        
        viewPane.setText(startContent.toString());
        chatTextElement = htdoc.getElement("chatText");
        groupUser = null;
        
    }
    
    private void setupRightClickMenu() {
        viewPaneRightClickMenu = new JPopupMenu();

        JMenuItem clear = new JMenuItem(messages.getString("ChatPane.menu.Clear"));
        viewPaneRightClickMenu.add(clear);
        clear.addActionListener((ActionEvent e) -> {
            resetViewPane();
        });

        viewPane.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseReleased(MouseEvent e) {
                if (e.isPopupTrigger() || e.getButton() == MouseEvent.BUTTON3) {
                    viewPaneRightClickMenu.show(e.getComponent(), e.getX(), e.getY());
                }
            }
        });
        
    }
    
    /**
     * Escapes the text for HTML, and converts anything in it starting with
     * 'http://' or 'www' to HTML anchor links
     *
     * @param text The text of a message
     *
     * @return HTML with any links converted to HTML anchor tags
     */
    static String convertLinks(String text) {
        StringBuilder html = new StringBuilder();
        int currentIndex = 0;
        int linkIndex = getNextLinkIndex(text, 0);
        while (linkIndex != -1) {
            html.append(GuiUtil.escapeHtml(text.substring(currentIndex, linkIndex)));
            int endLink = text.indexOf(' ', linkIndex);
            if (endLink == -1) {
                endLink = text.length();
            }
            String link = GuiUtil.escapeHtml(text.substring(linkIndex, endLink));
            if (isValidLink(text.substring(linkIndex, endLink))) {
                link = "<a href=\"" + link + "\">" + link + "</a>";
            }
            html.append(link);
            currentIndex = endLink;
            linkIndex = getNextLinkIndex(text, currentIndex);
        }
        return html.append(GuiUtil.escapeHtml(text.substring(currentIndex))).toString();
    }

    /**
     * Checks whether a link can be opened
     *
     * @param link The link as it was typed
     *
     * @return true if the link is a valid URI
     */
    private static boolean isValidLink(String link) {
        boolean valid = true;
        try {
            new URI(link);
        } catch (URISyntaxException ex) {
            valid = false;
        }
        return valid;
    }
    
    /**
     * Find the index of the next link with the given starting index
     *
     * @param text The text to search
     * @param start The index to start searching from
     *
     * @return Index of next link or -1 if none
     */
    private static int getNextLinkIndex(String text, int start) {
        String temp = text.toLowerCase();
        int nextLinkStart = -1;
        int httpIndex = temp.indexOf("http://", start);
        if (httpIndex == -1) {
            httpIndex = temp.indexOf("https://", start);
        }
        int wwwIndex = temp.indexOf("www", start);

        if (httpIndex == -1 && wwwIndex == -1) {
            // no links
            return -1;
        } else {
            // if there is more than one link then we need to check indexes
            // to see which comes first
            if (httpIndex != -1 && wwwIndex == -1) {
                // link only contains http
                nextLinkStart = httpIndex;
            } else if (httpIndex == -1 && wwwIndex != -1) {
                // link only contains www
                nextLinkStart = wwwIndex;
            } else {
                // contains both www and http
                nextLinkStart = httpIndex < wwwIndex ? httpIndex : wwwIndex;
            }
        }
        return nextLinkStart;
    }

    private void sendMessage(boolean action, String messageText) {
        if (serverConnectionProvider != null) {
            if (!serverConnectionProvider.sendMessage(recipient, isChannel, action, messageText)) {
                showInfoMessage(messages.getString("ChatPane.msg.NotConnected"), "disconnect");
            }
        }
    }
    
    /**
     * Adds a line that isn't a message to the end of the chat text and scrolls
     * to it. The next message shows its name and time again.
     *
     * @param html The content of the line as HTML
     */
    private void appendToChatText(String html) {
        groupUser = null;
        appendToChatText(html, null, LocalDate.now());
    }

    /**
     * Adds a line to the end of the chat text and scrolls to it. If the date
     * changed since the last line, the new date is shown above it.
     *
     * @param html The content of the line as HTML
     * @param style The style of the whole line, or null for none
     * @param date The date of the line
     */
    private void appendToChatText(String html, String style, LocalDate date) {
        String line = (style == null ? "<div>" : "<div class=\"" + style + "\">") + html + "</div>";
        if (!date.equals(lastDate)) {
            line = "<div class=\"date\">" + GuiUtil.escapeHtml(Util.formatDate(date)) + "</div>" + line;
            lastDate = date;
        }
        try {
            htdoc.insertBeforeEnd(chatTextElement, line);
        } catch (BadLocationException | IOException ex) {
            logger.log(Level.SEVERE, "Error inserting chat text", ex);
        }

        // Scroll down once the new line is part of the layout
        SwingUtilities.invokeLater(() ->
                viewPane.scrollRectToVisible(new Rectangle(0, viewPane.getHeight() - 1, 1, 1)));
    }

    private static String formatTime() {
        return formatTime(LocalDateTime.now(), "time");
    }

    private static String formatTime(LocalDateTime time, String style) {
        return "<span class=\"" + style + "\">" + Util.formatTime(time) + "</span>";
    }

    public String getPaneTitle() {
        return recipient;
    }

    public void setFocus() {
        textEntry.requestFocusInWindow();
        textEntry.selectAll();
    }
    /**
     * Creates a Chat Pane
     * @param rootWindow Client root window
     * @param recipient Recipient of messages coming from this chat pane, either
     * a user name or channel name
     * @param myName 
     * @param isChannel True if this chat pane is a channel
     * @return new ChatPane
     */
    public static ChatPane createChatPane(
            Client rootWindow,
            String recipient,
            String myName,
            boolean isChannel) {

        ChatPane channelPane = new ChatPane(rootWindow,
                recipient, myName, isChannel);
        channelPane.init();
        return channelPane;
    }

    /**
     * Adds a list of participants to this channels list
     * @param participants List of participants in this channel
     */
    public void addParticipants(final List<User> participants) {

        for (User user : participants) {
            userJoinedEvent(user, true);
        }
    }

    /**
     * Handles joining and parting of users in the channel.  If joined
     * is true then the user is added to the channel participant list, otherwise
     * the user is removed from the list.
     *
     * @param user The user that joined or left
     * @param joined True if the user joined, false if the user left
     */
    public void userJoinedEvent(final User user, final boolean joined) {
        SwingUtilities.invokeLater(new Runnable() {

            @Override
            public void run() {
                if (joined) {
                    if (GuiUtil.addSorted(participantListModel, user.getName())) {
                        String message = formatTime() + " <span class=\"joinpart\">" + 
                                GuiUtil.escapeHtml(user.toString()) +
                                messages.getString("ChatPane.msg.HasJoinedTheChannel") +
                                "</span>";
                        appendToChatText(message);
                    }
                } else {
                    participantListModel.removeElement(user.getName());

                    String message = formatTime() + " <span class=\"joinpart\">" + 
                            GuiUtil.escapeHtml(user.toString()) +
                            messages.getString("ChatPane.msg.HasLeftTheChannel") +
                            "</span>";
                    appendToChatText(message);
                }
            }
        });
    }

    /**
     * Handles users who are disconnecting from the server while in the channel.
     * This will remove the user from the list.
     *
     * @param user The user that disconnected
     */
    public void userDisconnectedEvent(final User user) {
        SwingUtilities.invokeLater(new Runnable() {

            @Override
            public void run() {
                if (participantListModel.contains(user.getName())) {
                    participantListModel.removeElement(user.getName());

                    String message = formatTime() + " <span class=\"disconnect\">" + 
                            GuiUtil.escapeHtml(user.toString()) +
                            messages.getString("ChatPane.msg.HasDisconnectedFromTheServer") +
                            "</span>";
                    appendToChatText(message);
                }
            }
        });
    }

    /**
     * Shows a message from a user. Actions are on a single line. Other messages
     * are below the name and time, which are only shown once for messages that
     * follow each other. Call this on the EDT.
     *
     * @param user Name of the user that sent the message
     * @param action True if the message is an action
     * @param message The message as plain text
     * @param own True if this user sent the message
     * @param time The time of the message
     */
    void showMessage(String user, boolean action, String message, boolean own, LocalDateTime time) {
        String style = own ? OWN_MESSAGE_STYLE : MESSAGE_STYLE;
        String color = " style=\"color:" + GuiUtil.toHtmlColor(GuiUtil.getUserColor(user)) + "\">";
        String name = GuiUtil.escapeHtml(user);
        String html;
        if (action) {
            html = formatTime(time, "time") + " <span class=\"boldaction\"" + color + name + " </span>"
                    + "<span class=\"action\">" + GuiUtil.escapeHtml(message) + "</span>";
            groupUser = null;
        } else {
            html = "<div>" + convertLinks(message) + "</div>";
            if (!isInGroup(user, style, time)) {
                html = "<div class=\"header\"><span class=\"bold\"" + color + name + "</span> "
                        + formatTime(time, "headertime") + "</div>" + html;
                groupUser = user;
                groupStyle = style;
                groupTime = time;
            }
        }
        appendToChatText(html, style, time.toLocalDate());
    }

    private boolean isInGroup(String user, String style, LocalDateTime time) {
        boolean inGroup = false;
        if (user.equals(groupUser) && style.equals(groupStyle)
                && time.toLocalDate().equals(groupTime.toLocalDate())) {
            Duration age = Duration.between(groupTime, time);
            // It is negative if the clock was set back
            inGroup = !age.isNegative() && age.compareTo(GROUP_DURATION) < 0;
        }
        return inGroup;
    }

    /**
     * Updates the pane with the received message.  This update is thrown on
     * the EDT.
     *
     * @param user Name of the user that sent the message
     * @param action True if the message is an action
     * @param message The message as plain text
     */
    public void receiveMessage(final String user, final boolean action,
            final String message) {

        SwingUtilities.invokeLater(new Runnable() {

            @Override
            public void run() {
                showMessage(user, action, message, false, LocalDateTime.now());
            }
        });
    }

    /**
     * Show informational message in the channel window.  This is not a message
     * from a user, but a message related to client or server status.
     * @param message Message to show
     * @param style Text style or null for regular text
     */
    public void showInfoMessage(final String message, final String style) {
        SwingUtilities.invokeLater(new Runnable() {
            @Override
            public void run() {

                // show something even if we don't recognize the style
                String text = GuiUtil.escapeHtml(message);
                if ("disconnect".equals(style)) {
                    text = "<span class=\"disconnect\">" + text + "</span>";
                }
                appendToChatText(formatTime() + " " + text);
            }
        });
    }
    
    /**
     * Gets the users whose keys matter for this pane
     *
     * @return The names of the other user, or of everybody in the channel
     */
    List<String> getUsernames() {
        return (isChannel ? Collections.list(participantListModel.elements()) : List.of(recipient));
    }

    /**
     * Shows whether messages in this pane are encrypted. Call this on the EDT.
     */
    void updateEncryptionStatus() {
        EncryptedChat.Status status = rootWindow.getEncryptionStatus(recipient, isChannel);
        String key = "ChatPane.msg.NotConnected";
        if (status != null) {
            key = switch (status) {
                case NOT_STARTED -> "ChatPane.msg.EncryptionNotStarted";
                case WAITING -> "ChatPane.msg.EncryptionWaiting";
                case ENCRYPTED -> "ChatPane.msg.Encrypted";
                case BLOCKED -> "ChatPane.msg.EncryptionBlocked";
            };
        }
        encryptionLabel.setText(messages.getString(key));
        // null is the default color
        encryptionLabel.setForeground(status == EncryptedChat.Status.BLOCKED ? BLOCKED_COLOR : null);
        verifyKeys.setEnabled(status != null);
    }

    /**
     * Updates the list of users in this channel
     * @param list List of users in the channel
     */
    public void updateUserList(final List<User> list) {
        for (User user : list) {
            userJoinedEvent(user, true);
        }
    }
    
    /**
     * This method should be called after a server disconnect to clean up any 
     * artifacts left from the disconnect.
     */
    public void rejoin() {
        myUserName = serverConnectionProvider.getConnectedUsername();
        if (isChannel) {
            participantListModel.clear();
        }
    }

    @Override
    public void propertyChange(PropertyChangeEvent evt) {
        if (evt.getPropertyName().equals(ThemeManager.TOP_PANE_BACKGROUND)) {
            Color newColor = (Color) evt.getNewValue();
            viewPane.setBackground(newColor);
        } else if (evt.getPropertyName().equals(ThemeManager.TOP_PANE_FOREGROUND)) {
            Color newColor = (Color) evt.getNewValue();
            viewPane.setForeground(newColor);
        }
    }
    
    /**
     * Processes the input message from the chat pane.
     * 
     * @param message The message to process
     *
     * @return false if the message is too long, so it was neither shown nor sent
     */
    boolean processInputMessage(String message) {
        boolean accepted = true;

        // Check for an action
        boolean action = message.startsWith(Settings.COMMAND_PREFIX + "me");

        if (!action && isCommand(message)) {
            // Process the command
            processCommand(message);
        } else {
            // If it's an action, remove the command
            if (action) {
                message = message.replaceFirst(Settings.COMMAND_PREFIX + "me", "");
            }
            accepted = message.length() <= Settings.MAX_MESSAGE_LENGTH;
            if (accepted) {
                showAndSend(action, message);
            } else {
                showInfoMessage(MessageFormat.format(messages.getString("ChatPane.msg.MessageTooLong"),
                        message.length(), Settings.MAX_MESSAGE_LENGTH), "disconnect");
            }
        }
        return accepted;
    }

    private void showAndSend(boolean action, String message) {
        showMessage(myUserName, action, message, true, LocalDateTime.now());

        sendMessage(action, message);
    }
    
    /**
     * Returns true if the specified text is a command 
     * @param text The text to check 
     * @return true if the specified text is a command
     */
    private boolean isCommand(String text) {
        return text.startsWith(Settings.COMMAND_PREFIX);
    }

    /**
     * Processes the command
     * @param command The command to process
     * @return true if the command was processed successfully
     */
    private boolean processCommand(String command) {
        
        boolean success = true;
        
        if (command.startsWith(Settings.COMMAND_PREFIX + "clear")) {
            resetViewPane();
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append(formatTime());
            sb.append("<span class=\"unknowncommand\">");
            sb.append(messages.getString("ChatPane.msg.UnknownCommand"));
            sb.append(GuiUtil.escapeHtml(command.split(" ")[0]));
            sb.append("</span>");

            appendToChatText(sb.toString());

            success = false;
        }
        
        return success;
    }

    // main for visual test purposes only
    public static void main(String[] args) {
        ResourceBundle messages = ResourceBundle.getBundle("portochat/resource/MessagesBundle", java.util.Locale.getDefault());
        JFrame frame = new JFrame();
        frame.setSize(600, 400);
        frame.getContentPane().add(createChatPane(null, messages.getString("ChatPane.msg.channel"), messages.getString("ChatPane.msg.bob"), true));
        frame.setVisible(true);
        frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
    }
}
