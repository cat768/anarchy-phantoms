package com.anarchyphantoms.phantomcontrol;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;

/**
 * The console splash printed once on enable: a phantom swooping head-on,
 * shaded from End purple at the wing tips down to phantom blue, with its
 * green eyes lit, and the plugin's name, version and build beside it.
 *
 * <p>The sprite is pixel art drawn with half-block characters, so each text
 * row holds two pixel rows and the pixels come out roughly square. A
 * character cell has only one (foreground) colour, so the eyes sit exactly
 * on one text row. Only the left half is stored: the right half is its
 * mirror image.
 *
 * <p>Turned off with {@code startup-banner: false} in config.yml.
 */
final class StartupBanner {

    /**
     * Left half of the sprite, centre column included (it is not repeated
     * when mirrored). '.' is empty, 'w' wing, 'h' head, 'e' eye. Must have an
     * even number of rows, and every 'e' must share its text row with
     * nothing but other 'e's.
     */
    private static final String[] LEFT_HALF = {
            "........w..........",
            ".......www.........",
            "......wwwww........",
            ".....wwwwwwww......",
            "....wwwwwwwwwww....",
            "...wwwwwwwwwwwwww..",
            "..wwww.wwwwwwwwwwhh",
            ".www...wwwwwwwwwhhh",
            "ww....w.ww.wwwwheeh",
            "w.......w...w.hheeh",
            "..............hhhhh",
            "...............hhhh",
    };

    private static final TextColor WING_TOP = TextColor.color(0xC39BFF);
    private static final TextColor WING_BOTTOM = TextColor.color(0x5B6FD6);
    private static final TextColor EYE = TextColor.color(0x9DFF4A);

    private static final TextColor NAME = TextColor.color(0xD9C6FF);
    private static final TextColor DETAIL = TextColor.color(0x8F9BD6);
    private static final TextColor MUTED = TextColor.color(0x5A6390);

    private static final String TAGLINE = "They only bite if you do.";

    /** Spaces between the sprite and the text beside it. */
    private static final int GAP = 4;

    private StartupBanner() {
    }

    /**
     * Every line of the banner, top to bottom, including a blank line above
     * and below. Each is logged as its own record.
     */
    static List<Component> lines(String version, BuildInfo buildInfo) {
        String[] pixels = mirrored();
        int textRows = pixels.length / 2;
        Component[] text = new Component[textRows];
        text[1] = Component.text("AnarchyPhantoms", NAME);
        text[2] = versionLine(version, buildInfo);
        text[4] = Component.text(TAGLINE, MUTED);

        List<Component> lines = new ArrayList<>();
        lines.add(Component.empty());
        String gap = " ".repeat(GAP);
        for (int row = 0; row < textRows; row++) {
            TextColor rowColour = TextColor.lerp(textRows == 1 ? 0f : (float) row / (textRows - 1), WING_TOP, WING_BOTTOM);
            boolean hasText = text[row] != null;
            Component line = spriteRow(pixels[2 * row], pixels[2 * row + 1], rowColour, hasText);
            if (hasText) {
                line = line.append(Component.text(gap)).append(text[row]);
            }
            lines.add(line);
        }
        lines.add(Component.empty());
        return lines;
    }

    /** "v1.0.0 · c4af3ce (main)", or just "v1.0.0" for a jar with no git metadata. */
    private static Component versionLine(String version, BuildInfo buildInfo) {
        TextComponent.Builder line = Component.text().append(Component.text("v" + version, DETAIL));
        if (buildInfo != null && buildInfo.isLoaded()) {
            String branch = buildInfo.isDirty() ? buildInfo.getBranch() + ", dirty" : buildInfo.getBranch();
            line.append(Component.text(" · ", MUTED))
                    .append(Component.text(buildInfo.getCommitAbbrev(), DETAIL))
                    .append(Component.text(" (" + branch + ")", MUTED));
        }
        return line.build();
    }

    /**
     * One text row of the sprite from its two pixel rows. Padded with spaces
     * to the sprite's full width when text follows it, so that text lines up
     * from row to row; otherwise it stops at the last drawn cell.
     */
    private static Component spriteRow(String top, String bottom, TextColor rowColour, boolean padToFullWidth) {
        int end = padToFullWidth ? top.length() - 1 : lastInkColumn(top, bottom);

        // Runs of same-coloured cells become one component, so the console
        // sees a handful of colour changes per row rather than one per cell.
        // A space takes the colour of the run it sits in, which it can't show.
        TextComponent.Builder line = Component.text();
        StringBuilder run = new StringBuilder();
        TextColor runColour = null;
        for (int col = 0; col <= end; col++) {
            char t = top.charAt(col);
            char b = bottom.charAt(col);
            char cell = cell(t, b);
            TextColor colour = cell == ' ' ? runColour : (t == 'e' || b == 'e') ? EYE : rowColour;
            if (!Objects.equals(colour, runColour) && run.length() > 0) {
                line.append(Component.text(run.toString(), runColour));
                run.setLength(0);
            }
            runColour = colour;
            run.append(cell);
        }
        if (run.length() > 0) {
            line.append(Component.text(run.toString(), runColour));
        }
        return line.build();
    }

    private static String[] mirrored() {
        String[] full = new String[LEFT_HALF.length];
        for (int i = 0; i < LEFT_HALF.length; i++) {
            String left = LEFT_HALF[i];
            String right = new StringBuilder(left.substring(0, left.length() - 1)).reverse().toString();
            full[i] = left + right;
        }
        return full;
    }

    private static char cell(char top, char bottom) {
        boolean inkTop = top != '.';
        boolean inkBottom = bottom != '.';
        if (inkTop && inkBottom) {
            return '█'; // █ full block
        }
        if (inkTop) {
            return '▀'; // ▀ upper half
        }
        if (inkBottom) {
            return '▄'; // ▄ lower half
        }
        return ' ';
    }

    private static int lastInkColumn(String top, String bottom) {
        for (int col = top.length() - 1; col >= 0; col--) {
            if (top.charAt(col) != '.' || bottom.charAt(col) != '.') {
                return col;
            }
        }
        return -1;
    }
}
