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

import javax.swing.text.Element;
import javax.swing.text.View;
import javax.swing.text.ViewFactory;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.InlineView;

/**
 * An HTML editor kit that also wraps text without spaces, such as long links.
 * The default one makes the whole document as wide as the longest word, so
 * nothing in it wraps at the edge of the view anymore.
 */
class WrappingHtmlEditorKit extends HTMLEditorKit {

    private static final ViewFactory VIEW_FACTORY = new HTMLFactory() {
        @Override
        public View create(Element element) {
            View view = super.create(element);
            // Subclasses, such as the one for line breaks, are left as they are
            if (view.getClass() == InlineView.class) {
                view = new WrappingInlineView(element);
            }
            return view;
        }
    };

    @Override
    public ViewFactory getViewFactory() {
        return VIEW_FACTORY;
    }

    /**
     * Text that doesn't need the width of its longest word. Lines still break
     * at spaces where possible, and within a word only if it doesn't fit.
     */
    private static class WrappingInlineView extends InlineView {

        WrappingInlineView(Element element) {
            super(element);
        }

        @Override
        public float getMinimumSpan(int axis) {
            return axis == View.X_AXIS ? 0 : super.getMinimumSpan(axis);
        }
    }
}
