package com.infinicanvas.nomad;

final class PenSettings {
    enum Style {
        NEEDLE("Needle-point", 10, 200, 450, 900),
        INK("Ink", 16, 400, 700, 1100),
        MARKER("Marker", 11, 1500, 2500, 3800),
        CALLIGRAPHY("Calligraphy", 15, 700, 1100, 1800);

        final String label;
        final int id;
        final int[] widths;

        Style(String label, int id, int... widths) {
            this.label = label;
            this.id = id;
            this.widths = widths;
        }

        static Style fromId(int id) {
            for (Style style : values()) if (style.id == id) return style;
            return NEEDLE;
        }
    }

    enum Thickness {
        FINE("Fine"), MEDIUM("Medium"), BOLD("Bold");

        final String label;

        Thickness(String label) { this.label = label; }

        static Thickness fromIndex(int index) {
            Thickness[] sizes = values();
            return index >= 0 && index < sizes.length ? sizes[index] : MEDIUM;
        }
    }

    final Style style;
    final Thickness thickness;

    PenSettings(Style style, Thickness thickness) {
        this.style = style;
        this.thickness = thickness;
    }

    float nibAngle() { return style == Style.CALLIGRAPHY ? 45f : Float.NaN; }

    int firmwareWidth() { return style.widths[thickness.ordinal()]; }

    float screenWidth(float pressure) {
        float width = firmwareWidth() * 0.009f;
        if (style != Style.INK) return width;
        float force = (float) Math.sqrt(Math.max(0, Math.min(1, pressure)));
        return width * (0.31f + 0.96f * force);
    }
}
