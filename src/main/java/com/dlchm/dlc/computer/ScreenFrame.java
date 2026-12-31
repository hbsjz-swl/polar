package com.dlchm.dlc.computer;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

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
            if (e == null) throw new IllegalArgumentException("desktop_ref_not_found：元素引用不存在于画面 " + id
                    + "，未执行任何动作。"
                    + (refs.isEmpty()
                            ? "这个画面没有元素编号。若截图中能核对目标，请省略 ref 并用图中的坐标；目标不清晰时先调用 computer_view 查看局部。"
                            : "仅可用本画面列出的编号；看不清时先重新观察。"));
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
        if (refs.isEmpty()) out.append("No accessibility element IDs are available for this frame. Do not invent a ref. "
                + "When an image is provided, use its coordinates only after identifying the target; zoom with computer_view if needed.\n");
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

    /** Divide the approved view into overlapping regions so small controls remain legible. */
    static List<ComputerTurn.ObservationTile> inspectionTiles(BufferedImage raw) throws IOException {
        int width = raw.getWidth(), height = raw.getHeight();
        int w = (int) Math.ceil(width * .6), h = (int) Math.ceil(height * .6);
        double scale = Math.min(1.75, Math.min(1120d / w, 850d / h));
        var tiles = new ArrayList<ComputerTurn.ObservationTile>(4);
        for (int y : new int[] {0, height - h}) {
            for (int x : new int[] {0, width - w}) {
                var tile = new BufferedImage(Math.max(1, (int) (w * scale)),
                        Math.max(1, (int) (h * scale)), BufferedImage.TYPE_INT_RGB);
                Graphics2D graphics = tile.createGraphics();
                try {
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphics.drawImage(raw, 0, 0, tile.getWidth(), tile.getHeight(), x, y, x + w, y + h, null);
                } finally {
                    graphics.dispose();
                }
                var encoded = new ByteArrayOutputStream();
                ImageIO.write(tile, "jpg", encoded);
                tiles.add(new ComputerTurn.ObservationTile(new Rectangle(x, y, w, h), encoded.toByteArray()));
            }
        }
        return tiles;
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
