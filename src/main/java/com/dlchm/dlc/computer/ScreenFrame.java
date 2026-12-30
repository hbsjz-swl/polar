package com.dlchm.dlc.computer;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.LinkedHashMap;
import java.util.Map;

/** One generation of screen-local coordinates. Only visible elements get references. */
record ScreenFrame(
        int id,
        Desktop.Window window,
        Rectangle area,
        BufferedImage image,
        Map<String, Desktop.Element> refs) {
    static ScreenFrame create(
            int id, Desktop.Window window, Rectangle area, BufferedImage raw, int maxWidth) {
        double scale =
                Math.min(1, Math.min((double) maxWidth / raw.getWidth(), 1600d / raw.getHeight()));
        int w = Math.max(1, (int) Math.round(raw.getWidth() * scale)),
                h = Math.max(1, (int) Math.round(raw.getHeight() * scale));
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(raw, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        Map<String, Desktop.Element> refs = new LinkedHashMap<>();
        for (var e : window.elements()) {
            if (!e.bounds().isEmpty() && area.contains(e.bounds()))
                refs.put("e" + (refs.size() + 1), e);
        }
        return new ScreenFrame(id, window, area, image, refs);
    }

    Point point(String ref, Integer x, Integer y) {
        if (ref != null && !ref.isBlank()) {
            var e = refs.get(ref);
            if (e == null) throw new IllegalArgumentException("元素引用已失效");
            return new Point((int) e.bounds().getCenterX(), (int) e.bounds().getCenterY());
        }
        if (x == null
                || y == null
                || x < 0
                || y < 0
                || x >= image.getWidth()
                || y >= image.getHeight()) throw new IllegalArgumentException("坐标超出截图");
        return new Point(
                area.x + (int) ((x + 0.5) * area.width / image.getWidth()),
                area.y + (int) ((y + 0.5) * area.height / image.getHeight()));
    }

    String details() {
        StringBuilder out =
                new StringBuilder(
                        "frame="
                                + id
                                + " app="
                                + clean(window.app())
                                + " title="
                                + clean(window.title())
                                + " image="
                                + image.getWidth()
                                + "x"
                                + image.getHeight()
                                + "\n");
        refs.forEach(
                (ref, e) -> {
                    Point p = point(ref, null, null);
                    out.append(ref)
                            .append(' ')
                            .append(clean(e.role()))
                            .append(' ')
                            .append(clean(e.label()))
                            .append(" @")
                            .append((p.x - area.x) * image.getWidth() / area.width)
                            .append(',')
                            .append((p.y - area.y) * image.getHeight() / area.height)
                            .append('\n');
                });
        return out.toString();
    }

    static String clean(String value) {
        String s = value.replaceAll("[\\p{Cc}\\p{Cf}]", " ");
        return s.substring(0, Math.min(120, s.length()));
    }

    static double difference(BufferedImage a, BufferedImage b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) return 1;
        int changed = 0, total = 0;
        for (int y = 0; y < a.getHeight(); y += Math.max(1, a.getHeight() / 100))
            for (int x = 0; x < a.getWidth(); x += Math.max(1, a.getWidth() / 140)) {
                if (a.getRGB(x, y) != b.getRGB(x, y)) changed++;
                total++;
            }
        return (double) changed / total;
    }
}
