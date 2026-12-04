package com.infinicanvas.nomad;

final class PenSettings {
    enum Style {
        NEEDLE("Needle-point", 10, 200, 450, 900),
        INK("Ink", 16, 400, 700, 1100),
        MARKER("Marker", 11, 1500, 2500, 3800),
        CALLIGRAPHY("Calligraphy", 15, 700, 1100, 1800);

        final String label;
        final int firmwareType;
        final int[] widths;

        Style(String label, int firmwareType, int... widths) {
            this.label = label;
            this.firmwareType = firmwareType;
            this.widths = widths;
        }

        static Style fromId(int id) {
            for (Style style : values()) if (style.firmwareType == id) return style;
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

    int firmwareWidth() { return style.widths[thickness.ordinal()]; }

    // Editable ink stores the sampled width. Pressure and stroke direction approximate
    // the firmware's Ink and Calligraphy nibs when Android redraws or exports the canvas.
    float screenWidth(float pressure, float dx, float dy) {
        float width = firmwareWidth() * 0.009f;
        float force = (float) Math.sqrt(Math.max(0, Math.min(1, pressure)));
        switch (style) {
            case INK:
                return width * (0.31f + 0.96f * force);
            case CALLIGRAPHY:
                float distance = InkGeometry.distance(dx, dy);
                float crossNib = distance == 0 ? 0.4f
                        : Math.min(1, Math.abs(dy - dx) * 0.7071f / distance);
                return width * (0.19f + 0.38f * crossNib) * (0.74f + 0.46f * force);
            default:
                return width;
        }
    }
}
