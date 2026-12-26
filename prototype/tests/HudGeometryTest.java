package local.gamesubtv.probe;

public final class HudGeometryTest {
    public static void main(String[] args) {
        HudGeometry.Band reserved = new HudGeometry.Band(192, 810, 1728, 941);
        HudGeometry.Band lower = HudGeometry.dialogue("belowOfficial", 0);
        require(lower.top >= 941 && lower.bottom <= 1026, "dialogue stays within the bottom band");
        HudGeometry.Band upper = HudGeometry.dialogue("aboveOfficial", 0);
        require(upper.bottom < 810 && upper.height() > 60, "explicit upper preset");
        require(!lower.intersects(reserved) && !upper.intersects(reserved), "default safe zones");

        HudGeometry.Band custom = new HudGeometry.Band(540, 850, 1380, 1000);
        HudGeometry.Band clipped = HudGeometry.avoidOfficial(custom, true);
        require(clipped.top >= 941 && clipped.bottom == 1000, "custom layout cannot cover native captions");
        HudGeometry.Band centered = new HudGeometry.Band(540, 860, 1380, 900);
        require(HudGeometry.avoidOfficial(centered, false).height() == 0,
                "entirely unsafe area is hidden");
        HudGeometry.Band inset = HudGeometry.dialogue("belowOfficial", 150);
        require(inset.height() == 0, "system inset never expands unsafe dialogue band");
        HudGeometry.Band top = HudGeometry.dialogue("top", 0);
        HudGeometry.Band card = new HudGeometry.Band(32, 140, 332, 400);
        require(!HudGeometry.avoidTopCard(top, card).intersects(card), "avoid police status card");
        System.out.println("HUD geometry checks passed");
    }

    private static void require(boolean result, String detail) {
        if (!result) {
            throw new AssertionError(detail);
        }
    }
}
