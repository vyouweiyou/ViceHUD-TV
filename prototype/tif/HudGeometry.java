// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

/** Reference coordinates adapted from Veyra GameSubLayout.h and VideoOverlayLayer.qml. */
final class HudGeometry {
    static final float WIDTH = 1920f;
    static final float HEIGHT = 1080f;
    static final float UPPER_LIMIT = HEIGHT * .748f;
    static final float LOWER_LIMIT = HEIGHT * .872f;
    static final float BOTTOM = HEIGHT * .95f;
    static final float BILINGUAL_LOWER_LIMIT = HEIGHT * .878f;
    static final float BILINGUAL_BOTTOM = HEIGHT * .986f;
    static final float LEFT = WIDTH * .10f;
    static final float RIGHT = WIDTH * .90f;

    static final class Band {
        final float left, top, right, bottom;

        Band(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        float width() { return Math.max(0, right - left); }
        float height() { return Math.max(0, bottom - top); }

        boolean intersects(Band other) {
            return left < other.right && right > other.left
                    && top < other.bottom && bottom > other.top;
        }
    }

    static Band dialogue(String preset, float bottomInset) {
        return dialogue(preset, bottomInset, false);
    }

    static Band dialogue(String preset, float bottomInset, boolean bilingualLower) {
        float limit = HEIGHT - Math.max(0, bottomInset);
        if ("top".equals(preset)) {
            return new Band(LEFT, HEIGHT * .08f, RIGHT, Math.min(limit, HEIGHT * .36f));
        }
        if ("aboveOfficial".equals(preset)) {
            float bottom = Math.min(limit, UPPER_LIMIT);
            return new Band(LEFT, Math.max(HEIGHT * .08f, bottom - HEIGHT * .28f), RIGHT, bottom);
        }
        if (bilingualLower) {
            return new Band(LEFT, BILINGUAL_LOWER_LIMIT, RIGHT, Math.min(limit, BILINGUAL_BOTTOM));
        }
        return new Band(LEFT, LOWER_LIMIT, RIGHT, Math.min(limit, BOTTOM));
    }

    /** The central dialogue area stays protected even for imported layouts. */
    static Band avoidOfficial(Band band, boolean preferBelow) {
        if (!band.intersects(new Band(LEFT, UPPER_LIMIT, RIGHT, LOWER_LIMIT))) {
            return band;
        }
        Band above = new Band(band.left, band.top, band.right, Math.min(band.bottom, UPPER_LIMIT));
        Band below = new Band(band.left, Math.max(band.top, LOWER_LIMIT), band.right, band.bottom);
        if (preferBelow && below.height() >= 23) {
            return below;
        }
        return above.height() >= below.height() ? above : below;
    }

    static Band avoidTopCard(Band band, Band card) {
        if (card == null || !band.intersects(card)) {
            return band;
        }
        float left = Math.max(band.left, card.right + 16);
        return band.right - left >= 320
                ? new Band(left, band.top, band.right, band.bottom)
                : new Band(band.left, Math.max(band.top, card.bottom + 16), band.right, band.bottom);
    }

    static float clamp(float n, float low, float high) {
        return Math.max(low, Math.min(high, n));
    }

    private HudGeometry() {}
}
