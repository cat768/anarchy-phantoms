package com.anarchyphantoms.phantomcontrol;

import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link StartupBanner}: the sprite's shape survives rendering, the
 * text beside it lines up, and the eyes are the only green on it.
 */
class StartupBannerTest extends PluginTestBase {

    private static final TextColor EYE = TextColor.color(0x9DFF4A);

    private List<String> plainLines() {
        List<String> plain = new ArrayList<>();
        for (Component line : StartupBanner.lines("1.2.3", plugin.getBuildInfo())) {
            plain.add(PlainTextComponentSerializer.plainText().serialize(line));
        }
        return plain;
    }

    @Test
    void framedByBlankLinesAroundSixSpriteRows() {
        List<String> lines = plainLines();
        assertEquals(8, lines.size());
        assertEquals("", lines.get(0));
        assertEquals("", lines.get(lines.size() - 1));
    }

    @Test
    void spriteIsMirrorSymmetric() {
        for (String line : plainLines().subList(1, 7)) {
            String sprite = line.length() > 37 ? line.substring(0, 37) : line;
            String padded = String.format("%-37s", sprite);
            assertEquals(padded, new StringBuilder(padded).reverse().toString(), "row not symmetric: '" + line + "'");
        }
    }

    @Test
    void textBesideTheSpriteStartsInOneColumn() {
        List<String> lines = plainLines();
        int nameColumn = lines.get(2).indexOf("AnarchyPhantoms");
        assertTrue(nameColumn > 0);
        assertEquals(nameColumn, lines.get(3).indexOf("v1.2.3"));
        assertEquals(nameColumn, lines.get(5).indexOf("They only bite"));
    }

    @Test
    void rowsWithoutTextHaveNoTrailingSpaces() {
        for (String line : plainLines()) {
            assertFalse(line.endsWith(" "), "trailing space: '" + line + "'");
        }
    }

    @Test
    void theEyesAreTheOnlyGreenAndShareOneRow() {
        List<Component> lines = StartupBanner.lines("1.2.3", plugin.getBuildInfo());
        int rowsWithEyes = 0;
        for (Component line : lines) {
            List<String> eyeRuns = new ArrayList<>();
            collect(line, eyeRuns);
            if (!eyeRuns.isEmpty()) {
                rowsWithEyes++;
                assertEquals(List.of("██", "██"), eyeRuns);
            }
        }
        assertEquals(1, rowsWithEyes);
    }

    private static void collect(Component component, List<String> eyeRuns) {
        if (EYE.equals(component.color()) && component instanceof TextComponent text) {
            eyeRuns.add(text.content());
        }
        for (Component child : component.children()) {
            collect(child, eyeRuns);
        }
    }

    @Test
    void shippedConfigHasTheBannerOn() {
        assertTrue(plugin.getConfig().isBoolean("startup-banner"));
        assertTrue(plugin.getConfig().getBoolean("startup-banner"));
    }
}
