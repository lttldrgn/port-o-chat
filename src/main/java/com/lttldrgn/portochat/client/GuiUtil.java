/*
 * To change this template, choose Tools | Templates
 * and open the template in the editor.
 */

package com.lttldrgn.portochat.client;

import java.awt.Color;
import java.awt.Component;
import java.awt.Point;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.prefs.Preferences;
import java.util.ResourceBundle;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.ListCellRenderer;

/**
 *
 * @author Brandon
 */
public class GuiUtil {
    private GuiUtil() {
        // Utility class, not meant to be instantiated
    }

    /**
     * Makes text from users safe to insert into HTML. Otherwise a message could
     * for example load an image, which tells its sender this user's address.
     *
     * @param text Plain text from any source
     *
     * @return HTML that shows the text as it is
     */
    static String escapeHtml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /**
     * Makes a Swing component show text that starts with a html tag as it is
     *
     * @param <T> The type of the component
     * @param component The component to change
     *
     * @return The same component
     */
    static <T extends JComponent> T disableHtml(T component) {
        component.putClientProperty("html.disable", Boolean.TRUE);
        return component;
    }

    /**
     * Creates a label that doesn't interpret its text as HTML. Use it for
     * messages with names in a JOptionPane, which would otherwise show each line
     * of a string in a label of its own that could be HTML.
     *
     * @param text The text to show
     *
     * @return A label with the text as it is
     */
    static JLabel createPlainLabel(String text) {
        // The text has to be set after HTML is disabled
        JLabel label = disableHtml(new JLabel());
        label.setText(text);
        return label;
    }

    /**
     * Makes a tab title that Swing doesn't treat as HTML. Java 21 ignores the
     * setting of {@link #disableHtml} for these.
     *
     * @param name The name of a user or channel
     *
     * @return The name, with a space in front if needed
     */
    static String plainTitle(String name) {
        return (name.startsWith("<") ? " " + name : name);
    }

    /**
     * Creates a list renderer that doesn't interpret names as HTML
     *
     * @return A renderer for a list of names
     */
    static ListCellRenderer<Object> createPlainRenderer() {
        return disableHtml(new DefaultListCellRenderer());
    }

    // Dark enough to read on a white or lightly tinted background, and different
    // from the colors ChatPane uses for joins, actions, disconnects and errors
    private static final List<Color> USER_COLORS = List.of(
            new Color(0xB3261E), // red
            new Color(0x00695C), // teal
            new Color(0x8A4B08), // brown
            new Color(0x1F5FBF), // blue
            new Color(0xB0165E), // raspberry
            new Color(0x636300), // olive
            new Color(0x5B3FC4), // indigo
            new Color(0x00688A), // cyan
            new Color(0x6E2C2C), // maroon
            new Color(0x4A5A68)); // slate

    /**
     * Gets the color for the name of a user. A name always has the same color,
     * but different names can share one.
     *
     * @param name The name of a user
     *
     * @return The color to show the name in
     */
    static Color getUserColor(String name) {
        return USER_COLORS.get(Math.floorMod(name.hashCode(), USER_COLORS.size()));
    }

    /**
     * Converts a color for use in HTML
     *
     * @param color The color to convert, its transparency is ignored
     *
     * @return The color in the format #rrggbb
     */
    static String toHtmlColor(Color color) {
        return String.format("#%06x", color.getRGB() & 0xFFFFFF);
    }

    /**
     * Creates a list renderer that shows the names of users in their colors, and
     * doesn't interpret them as HTML
     *
     * @return A renderer for a list of user names
     */
    static ListCellRenderer<Object> createUserRenderer() {
        ListCellRenderer<Object> renderer = createPlainRenderer();
        return (list, value, index, selected, focused) -> {
            Component cell = renderer.getListCellRendererComponent(list, value, index, selected, focused);
            // The color of a selected name has to fit the selection's background
            if (!selected) {
                cell.setForeground(getUserColor(value.toString()));
            }
            return cell;
        };
    }

    // Names that only differ in case are different names
    private static final Comparator<String> NAME_ORDER =
            String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder());

    /**
     * Adds a name to a list that is sorted by name, ignoring case, unless the
     * list already contains it. Call this on the EDT.
     *
     * @param model The list to add to. All its names must have been added with
     * this method.
     * @param name The name of a user or channel
     *
     * @return True if the name was added, false if it was already in the list
     */
    static boolean addSorted(DefaultListModel<String> model, String name) {
        int index = Collections.binarySearch(Collections.list(model.elements()), name, NAME_ORDER);
        boolean added = index < 0;
        if (added) {
            // binarySearch returns -(insertion point) - 1 for a missing name
            model.add(-index - 1, name);
        }
        return added;
    }

    private static final int X_DEFAULT = 0;
    private static final int Y_DEFAULT = 0;

    private static final String POSITION = "Position";
    private static final String USERNAME = "username";
    private static final String SERVER = "server";
    private static final String SERVER_PORT = "serverPort";

    /**
     * Retrieves the last window position saved to preferences
     * @param clazz Class calling this method.  Used to generate pref location.
     * @param nodeName Preference node name.
     * @return Point representing the last saved location of the window
     */
    public static Point getLastWindowPosition(Class<?> clazz, String nodeName) {
        Point lastPos = new Point();
        Preferences prefs = Preferences.userNodeForPackage(clazz).node(nodeName);
        String position = prefs.get(POSITION, X_DEFAULT + "," + Y_DEFAULT);
        try {
            int i = position.indexOf(',');
            lastPos.x = Integer.parseInt(position.substring(0, i));
            lastPos.y = Integer.parseInt(position.substring(i + 1));
        } catch(Exception e) {
            // Value was corrupt, just use defaults
            lastPos.x = X_DEFAULT;
            lastPos.y = Y_DEFAULT;
        }

        return lastPos;
    }

    /**
     * Saves a window position to preferences
     * @param clazz Class calling this method.  Used to generate pref location.
     * @param nodeName Preference node name.
     * @param location Location of window.
     */
    public static void saveWindowPosition(Class<?> clazz, String nodeName, Point location) {
        Preferences prefs = Preferences.userNodeForPackage(clazz).node(nodeName);
        prefs.put(POSITION, location.x + "," + location.y);
    }
    
    /**
     * Store the user name for later retrieval
     * @param clazz Class calling this method
     * @param userName Username to save
     */
    public static void saveUserName(Class<?> clazz, String userName) {
        Preferences prefs = Preferences.userNodeForPackage(clazz);
        prefs.put(USERNAME, userName);
    }
    
    /**
     * Get the user name that is saved in the preferences
     * @param clazz Class calling this method
     * @return Saved user name or "user" if none is saved
     */
    public static String getUserName(Class<?> clazz) {
        ResourceBundle messages = ResourceBundle.getBundle("portochat/resource/MessagesBundle", java.util.Locale.getDefault());
        Preferences prefs = Preferences.userNodeForPackage(clazz);
        return prefs.get(USERNAME, messages.getString("GuiUtil.defaultvalue.User"));
    }
    
    /**
     * Save server name to preferences
     * @param clazz Class calling this method
     * @param serverName Server name to write to preferences
     */
    public static void saveServerName(Class<?> clazz, String serverName) {
        Preferences prefs = Preferences.userNodeForPackage(clazz);
        prefs.put(SERVER, serverName);
    }
    
    /**
     * Get the last server name used
     * @param clazz Class calling this method
     * @return Last server name saved
     */
    public static String getServerName(Class<?> clazz) {
        Preferences prefs = Preferences.userNodeForPackage(clazz);
        return prefs.get(SERVER, "localhost");
    }
    
    /**
     * Save server name to preferences
     * @param clazz Class calling this method
     * @param serverPort Server port to write to preferences
     */
    public static void saveServerPort(Class<?> clazz, int serverPort) {
        Preferences prefs = Preferences.userNodeForPackage(clazz);
        prefs.putInt(SERVER_PORT, serverPort);
    }
    
    /**
     * Get the last server name used
     * @param clazz Class calling this method
     * @return Last server name saved
     */
    public static int getServerPort(Class<?> clazz) {
        Preferences prefs = Preferences.userNodeForPackage(clazz);
        return prefs.getInt(SERVER_PORT, ClientSettings.DEFAULT_SERVER_PORT);
    }
}
