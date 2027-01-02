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

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Taskbar;
import java.awt.Window;
import java.awt.image.BufferedImage;

/**
 * Notifies the user of unread messages on the icon of a window in the taskbar
 * or dock. Does nothing where the platform doesn't support it.
 */
class TaskbarNotifier {
    /** Larger than Windows shows it, so it stays sharp on scaled displays */
    private static final int BADGE_SIZE = 32;
    /** The highest count that fits in the badge image */
    private static final int MAX_BADGE_COUNT = 9;
    private static final Color BADGE_COLOR = new Color(0xC4, 0x2B, 0x1C);

    private final Window window;
    private final Taskbar taskbar;

    /**
     * Creates a notifier
     *
     * @param window The window whose icon is used. It needs an icon of its own,
     * which dialogs that belong to another window don't have.
     */
    TaskbarNotifier(Window window) {
        this.window = window;
        taskbar = Taskbar.isTaskbarSupported() ? Taskbar.getTaskbar() : null;
    }

    /**
     * Flashes or bounces the icon, without bringing the window to the front
     */
    void requestAttention() {
        if (isSupported(Taskbar.Feature.USER_ATTENTION_WINDOW)) {
            taskbar.requestWindowUserAttention(window);
        } else if (isSupported(Taskbar.Feature.USER_ATTENTION)) {
            taskbar.requestUserAttention(true, false);
        }
    }

    /**
     * Shows the number of unread messages on the icon
     *
     * @param count The number of unread messages, 0 removes the badge
     */
    void setUnreadCount(int count) {
        if (isSupported(Taskbar.Feature.ICON_BADGE_IMAGE_WINDOW)) {
            taskbar.setWindowIconBadge(window, count > 0 ? createBadge(count) : null);
        } else if (isSupported(Taskbar.Feature.ICON_BADGE_NUMBER)) {
            taskbar.setIconBadge(count > 0 ? Integer.toString(count) : null);
        }
    }

    /**
     * Checks whether the platform has a feature
     *
     * @param feature The feature to check
     *
     * @return true if the feature can be used
     */
    private boolean isSupported(Taskbar.Feature feature) {
        return taskbar != null && taskbar.isSupported(feature);
    }

    /**
     * Shortens a count so it fits in the badge image
     *
     * @param count The number of unread messages
     *
     * @return The text to show
     */
    static String badgeText(int count) {
        return count > MAX_BADGE_COUNT ? MAX_BADGE_COUNT + "+" : Integer.toString(count);
    }

    /**
     * Draws a round badge with a count in it
     *
     * @param count The number of unread messages
     *
     * @return The image, transparent around the badge
     */
    static BufferedImage createBadge(int count) {
        String text = badgeText(count);
        BufferedImage image = new BufferedImage(BADGE_SIZE, BADGE_SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        graphics.setColor(BADGE_COLOR);
        graphics.fillOval(0, 0, BADGE_SIZE - 1, BADGE_SIZE - 1);
        graphics.setColor(Color.WHITE);
        graphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, text.length() > 1 ? 20 : 24));
        FontMetrics metrics = graphics.getFontMetrics();
        int x = (BADGE_SIZE - metrics.stringWidth(text)) / 2;
        int y = (BADGE_SIZE - metrics.getHeight()) / 2 + metrics.getAscent();
        graphics.drawString(text, x, y);
        graphics.dispose();
        return image;
    }
}
