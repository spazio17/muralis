/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;

final class KioskTheme {
    final int base;
    final int mantle;
    final int surface;
    final int surfaceAlt;
    final int border;
    final int text;
    final int subtext;
    final int accent;
    final int accentAlt;
    final int inkAlt;
    final int ok;
    final int warn;
    final int bad;
    final boolean light;

    // The web page's stylesheet mixes the same fractions.
    final int card;
    final int cardHigh;
    final int outlineVariant;
    final int primaryContainer;
    final int onPrimaryContainer;
    final int secondaryContainer;
    final int onSecondaryContainer;
    final int errorContainer;
    final int onErrorContainer;
    final int onBad;

    private final int onAccent;
    private final int lowest;

    private KioskTheme(int base, int mantle, int surface, int surfaceAlt, int border, int text,
            int subtext, int accent, int accentAlt, int ok, int warn, int bad,
            int inkAlt, boolean light, int onAccent, int lowest) {
        this.onAccent = onAccent;
        this.lowest = lowest;
        this.base = base;
        this.mantle = mantle;
        this.surface = surface;
        this.surfaceAlt = surfaceAlt;
        this.border = border;
        this.text = text;
        this.subtext = subtext;
        this.accent = accent;
        this.accentAlt = accentAlt;
        this.ok = ok;
        this.warn = warn;
        this.bad = bad;
        this.inkAlt = inkAlt;
        this.light = light;
        this.card = mix(surface, base, 0.4f);
        this.cardHigh = surface;
        this.outlineVariant = mix(border, base, 0.55f);
        this.primaryContainer = mix(accent, base, light ? 0.18f : 0.35f);
        this.onPrimaryContainer = light ? mix(accent, Color.BLACK, 0.55f) : mix(accent, Color.WHITE, 0.65f);
        this.secondaryContainer = mix(accentAlt, base, light ? 0.16f : 0.32f);
        this.onSecondaryContainer = inkAlt;
        this.errorContainer = mix(bad, base, light ? 0.18f : 0.35f);
        this.onErrorContainer = light ? mix(bad, Color.BLACK, 0.6f) : mix(bad, Color.WHITE, 0.65f);
        // Material 3 baseline onError (tone 20 of the error hue in dark).
        this.onBad = light ? Color.WHITE : Color.rgb(0x69, 0x00, 0x05);
    }

    GradientDrawable pill(int fill) {
        return panel(fill, 999f);
    }

    GradientDrawable pillOutlined(int strokePx, int strokeColor) {
        GradientDrawable shape = pill(Color.TRANSPARENT);
        shape.setStroke(strokePx, strokeColor);
        return shape;
    }

    Drawable ripple(Drawable content, Drawable mask, int tint) {
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(withAlpha(tint, 0x33)), content, mask);
    }

    static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    static KioskTheme of(boolean lightTheme) {
        String[] hex = Palettes.colours(!lightTheme);
        int[] c = new int[15];
        for (int index = 0; index < 15; index++) {
            c[index] = Color.parseColor(hex[index]);
        }
        return new KioskTheme(c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7], c[8], c[9], c[10],
                c[11], c[12], lightTheme, c[13], c[14]);
    }

    GradientDrawable panel(int fill, float cornerRadiusPx) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setColor(fill);
        shape.setCornerRadius(cornerRadiusPx);
        return shape;
    }

    GradientDrawable outlinedPanel(int fill, float cornerRadiusPx, int strokePx) {
        return outlinedPanel(fill, cornerRadiusPx, strokePx, border);
    }

    GradientDrawable outlinedPanel(int fill, float cornerRadiusPx, int strokePx, int strokeColor) {
        GradientDrawable shape = panel(fill, cornerRadiusPx);
        shape.setStroke(strokePx, strokeColor);
        return shape;
    }

    GradientDrawable filledButton(int fill, float cornerRadiusPx) {
        return panel(fill, cornerRadiusPx);
    }

    /** An elevation shadow is nearly invisible on the dark palette. */
    Drawable raisedButton(GradientDrawable face, int edgeColor, float cornerRadiusPx, int edgePx) {
        GradientDrawable edge = new GradientDrawable();
        edge.setShape(GradientDrawable.RECTANGLE);
        edge.setColor(edgeColor);
        edge.setCornerRadius(cornerRadiusPx);
        LayerDrawable layered = new LayerDrawable(new Drawable[]{edge, face});
        layered.setLayerInset(1, 0, 0, 0, edgePx);
        return layered;
    }

    static int darken(int color, float factor) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[2] *= factor;
        return Color.HSVToColor(Color.alpha(color), hsv);
    }

    /** No alpha: inside a LayerDrawable a translucent layer shows the layer below, not the card. */
    static int mix(int over, int under, float fraction) {
        float keep = 1f - fraction;
        return Color.argb(255,
                Math.round(Color.red(over) * fraction + Color.red(under) * keep),
                Math.round(Color.green(over) * fraction + Color.green(under) * keep),
                Math.round(Color.blue(over) * fraction + Color.blue(under) * keep));
    }

    GradientDrawable outlinedButton(float cornerRadiusPx, int strokePx, int strokeColor) {
        return outlinedButton(cornerRadiusPx, strokePx, strokeColor, Color.TRANSPARENT);
    }

    /**
     * An opaque fill: the layers of a LayerDrawable do not mask each other, so a transparent one
     * would show the edge colour through the whole button.
     */
    GradientDrawable outlinedButton(float cornerRadiusPx, int strokePx, int strokeColor, int fill) {
        GradientDrawable shape = panel(fill, cornerRadiusPx);
        shape.setStroke(strokePx, strokeColor);
        return shape;
    }

    int lowest() {
        return lowest;
    }

    int onAccent() {
        return onAccent;
    }
}
