/*
 * Copyright 2026 Juri Calleri (spazio17) and the Muralis contributors
 * Licensed under the PolyForm Shield License 1.0.0: see LICENSE.md at the repository root.
 */
package org.spazio17.muralis;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.Map;

/**
 * QR codes drawn with ZXing (Apache 2.0). Always dark on light with a quiet zone, whatever the
 * theme, since that is what a camera reads.
 */
final class QrCodes {
    private QrCodes() {
    }

    /** The numbers of res/drawable/ic_launcher_foreground.xml. */
    static final int ICON_UNITS = 108;
    static final int ICON_TILE = 0xFF12131D;
    static final int ICON_LIGHT = 0xFFB9C3FF;
    static final int ICON_DEEP = 0xFF6F86FF;
    /** Left, top, right, bottom, corner and stroke width. */
    static final float[] ICON_OUTLINE = {26, 30, 82, 78, 6, 4};
    /** Centre x, y and radius. */
    static final float[] ICON_DOT = {54, 30, 1.25f};
    static final float ICON_PANE_CORNER = 2;
    static final float ICON_GLYPH_SCALE = 41f / 28f;
    /** Left, top, right, bottom, and whether the pane is the light one. */
    static final float[][] ICON_PANES = {
            {33, 40, 57, 52, 1}, {61, 40, 75, 52, 0}, {33, 56, 47, 68, 0}, {51, 56, 75, 68, 1}};

    static BitMatrix matrix(String content) {
        return matrix(content, false);
    }

    /** The strongest error correction reads through the icon. */
    static BitMatrix matrix(String content, boolean withIcon) {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.ERROR_CORRECTION,
                withIcon ? ErrorCorrectionLevel.H : ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 4);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        try {
            return new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints);
        } catch (WriterException | IllegalArgumentException tooLong) {
            return null;
        }
    }

    /** An odd number, so that the icon sits on the centre module. */
    static int iconModules(BitMatrix modules) {
        int code = modules.getWidth() - 8;
        int side = Math.max(7, Math.round(code * 0.22f));
        return side % 2 == 0 ? side + 1 : side;
    }

    static String svg(String content) {
        return svg(content, false);
    }

    static String svg(String content, boolean withIcon) {
        BitMatrix modules = matrix(content, withIcon);
        if (modules == null) {
            return null;
        }
        int width = modules.getWidth();
        int height = modules.getHeight();
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < height; y++) {
            int x = 0;
            while (x < width) {
                if (!modules.get(x, y)) {
                    x++;
                    continue;
                }
                int run = 1;
                while (x + run < width && modules.get(x + run, y)) {
                    run++;
                }
                path.append('M').append(x).append(' ').append(y)
                        .append('h').append(run).append("v1h-").append(run).append('z');
                x += run;
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + width + " " + height
                + "\" shape-rendering=\"crispEdges\"><rect width=\"" + width + "\" height=\""
                + height + "\" fill=\"#fff\"/><path fill=\"#000\" d=\"" + path + "\"/>"
                + (withIcon ? iconSvg(modules) : "") + "</svg>";
    }

    private static String iconSvg(BitMatrix modules) {
        int side = iconModules(modules);
        float start = (modules.getWidth() - side) / 2f;
        float tile = side - 1f;
        float scale = tile / ICON_UNITS;
        float x0 = start + 0.5f;
        StringBuilder icon = new StringBuilder();
        icon.append("<g shape-rendering=\"geometricPrecision\"><rect x=\"").append(start)
                .append("\" y=\"").append(start).append("\" width=\"").append(side)
                .append("\" height=\"").append(side).append("\" fill=\"#fff\"/>")
                .append("<g transform=\"translate(").append(x0).append(' ').append(x0)
                .append(") scale(").append(scale).append(")\"><rect width=\"").append(ICON_UNITS)
                .append("\" height=\"").append(ICON_UNITS).append("\" rx=\"24\" fill=\"")
                .append(hex(ICON_TILE)).append("\"/><g transform=\"translate(54 54) scale(")
                .append(ICON_GLYPH_SCALE).append(") translate(-54 -54)\"><rect x=\"")
                .append(ICON_OUTLINE[0])
                .append("\" y=\"").append(ICON_OUTLINE[1]).append("\" width=\"")
                .append(ICON_OUTLINE[2] - ICON_OUTLINE[0]).append("\" height=\"")
                .append(ICON_OUTLINE[3] - ICON_OUTLINE[1]).append("\" rx=\"").append(ICON_OUTLINE[4])
                .append("\" fill=\"none\" stroke=\"").append(hex(ICON_LIGHT))
                .append("\" stroke-width=\"").append(ICON_OUTLINE[5]).append("\"/><circle cx=\"")
                .append(ICON_DOT[0]).append("\" cy=\"").append(ICON_DOT[1]).append("\" r=\"")
                .append(ICON_DOT[2]).append("\" fill=\"").append(hex(ICON_TILE)).append("\"/>");
        for (float[] pane : ICON_PANES) {
            icon.append("<rect x=\"").append(pane[0]).append("\" y=\"").append(pane[1])
                    .append("\" width=\"").append(pane[2] - pane[0]).append("\" height=\"")
                    .append(pane[3] - pane[1]).append("\" rx=\"").append(ICON_PANE_CORNER)
                    .append("\" fill=\"")
                    .append(hex(pane[4] > 0 ? ICON_LIGHT : ICON_DEEP)).append("\"/>");
        }
        return icon.append("</g></g></g>").toString();
    }

    private static String hex(int argb) {
        return String.format(java.util.Locale.ROOT, "#%06X", argb & 0xFFFFFF);
    }
}
