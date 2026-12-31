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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Test;

class TaskbarNotifierTest {

    @Test
    void badgeTextShortensLargeCounts() {
        assertEquals("1", TaskbarNotifier.badgeText(1));
        assertEquals("9", TaskbarNotifier.badgeText(9));
        assertEquals("9+", TaskbarNotifier.badgeText(10));
    }

    @Test
    void badgeIsTransparentAroundTheCircle() {
        BufferedImage badge = TaskbarNotifier.createBadge(3);
        int middle = badge.getWidth() / 2;
        assertEquals(0, badge.getRGB(0, 0) >>> 24);
        assertNotEquals(0, badge.getRGB(middle, 2) >>> 24);
    }
}
