package dev.advancedtrains.atcs.display;

import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.List;

/**
 * Wayfinding signs in the New York subway manner, to match the station name sign and the website:
 * white lettering on black under a white pinstripe, route bullets in the line colours, and a
 * plain white arrow on the side it points to. Two shapes:
 * <ul>
 *     <li>a <b>direction</b> sign: arrow, bullets, a main line ("to Main St.", "Upper Level",
 *     "Exit") and an optional smaller line under it;</li>
 *     <li>a <b>panel</b>: a heading and rows of bullets, text and a note on the right, with
 *     optional section headings ("Transfer"), for the lines and interchanges of a station.</li>
 * </ul>
 * The frames decide the layout: a long strip keeps everything on one row, a squarer sign stacks
 * the text under the arrow and bullets.
 */
public final class WayfindingRenderer {
    /** Where an arrow points; {@link #NONE} draws none. */
    public enum Arrow {
        NONE(0), LEFT(180), RIGHT(0), UP(270), DOWN(90), UP_LEFT(225), UP_RIGHT(315), DOWN_LEFT(135), DOWN_RIGHT(45);

        private final double degrees;

        Arrow(double degrees) {
            this.degrees = degrees;
        }

        /** Arrows that point right go at the right end of the sign; all others at the left. */
        public boolean onRight() {
            return this == RIGHT || this == UP_RIGHT || this == DOWN_RIGHT;
        }

        public String key() {
            return "arrow-" + name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }
    }

    /** A route bullet: the badge text and the line colour; a diamond for an express. */
    public record Mark(String badge, int color, boolean express) {
        public Mark(String badge, int color) {
            this(badge, color, false);
        }
    }

    /** A panel row: bullets, the main text, a note on the right; a heading row is a section title. */
    public record Row(List<Mark> marks, String text, @Nullable String note, boolean heading) {
        public static Row heading(String text) {
            return new Row(List.of(), text, null, true);
        }
    }

    static final Color BLACK = StationSignRenderer.BLACK;
    static final Color SOFT = StationSignRenderer.SOFT;

    private WayfindingRenderer() {
    }

    // ---------------------------------------------------------------- direction sign

    public static BufferedImage direction(Arrow arrow, List<Mark> marks, String text, @Nullable String note, int width, int height) {
        return direction(arrow, new Side(marks, text, note), width, height);
    }

    public static BufferedImage direction(Arrow arrow, Side side, int width, int height) {
        BufferedImage image = Draw.canvas(width, height, BLACK);
        Graphics2D g = Draw.graphics(image);
        try {
            double u = Math.min(height, width * 0.9);
            double top = stripe(g, u, width);
            double bottom = height - u * 0.09;
            double pad = Draw.clamp(u * 0.13, 6, 40);
            double aspect = (double) width / height;
            if (aspect >= 2.2) {
                strip(g, arrow, side, pad, top, bottom, width);
            } else {
                stacked(g, arrow, side.marks(), side.text(), side.note(), pad, top, bottom, width);
            }
            return image;
        } finally {
            g.dispose();
        }
    }

    /** One row: [arrow] [bullets] [text] ... [arrow], all centred in the room under the stripe. */
    private static void strip(Graphics2D g, Arrow arrow, Side side, double pad, double top, double bottom, int width) {
        List<Mark> marks = side.marks();
        String text = side.text();
        String note = side.note();
        double content = bottom - top;
        double middle = (top + bottom) / 2;
        double d = content * 0.62;
        double gap = d * 0.2;
        double left = pad;
        double right = width - pad;
        if (arrow != Arrow.NONE) {
            double size = content * 0.68;
            if (arrow.onRight()) {
                drawArrow(g, arrow, right - size / 2, middle, size);
                right -= size + pad;
            } else {
                drawArrow(g, arrow, left + size / 2, middle, size);
                left += size + pad;
            }
        }
        if (side.track()) {
            track(g, side, left, right, top, bottom, false);
            return;
        }
        double bullets = bulletsWidth(g, marks, d, gap);
        if (!marks.isEmpty()) {
            bulletRow(g, marks, left, middle, d, gap);
            left += bullets + pad * 0.8;
        }
        double room = Math.max(10, right - left);
        if (text.isEmpty()) {
            return;
        }
        double mainCap = content * (note == null ? 0.42 : 0.34);
        double size = Draw.fit(g, Fonts.DISPLAY, text, room, sizeForCap(g, Fonts.DISPLAY, mainCap));
        Font font = Draw.of(Fonts.DISPLAY, size);
        if (note == null) {
            Draw.textMiddle(g, text, left, middle, font, Color.WHITE);
            return;
        }
        double cap = Draw.cap(g, font);
        Font small = Draw.of(Fonts.SEMIBOLD, Draw.fit(g, Fonts.SEMIBOLD, note, room, sizeForCap(g, Fonts.SEMIBOLD, content * 0.17)));
        double smallCap = Draw.cap(g, small);
        double block = cap + smallCap * 2.0;
        double baseline = middle - block / 2 + cap;
        Draw.text(g, text, left, baseline, font, Color.WHITE);
        Draw.text(g, note, left, baseline + smallCap * 2.0, small, SOFT);
    }

    /**
     * A track that several lines share: its name as large as fits, and the bullets of its lines small in a row
     * under it. More lines make the bullets smaller, down to what can still be read, then the rest is counted ("+3").
     */
    private static void track(Graphics2D g, Side side, double left, double right, double top, double bottom, boolean atRight) {
        double content = bottom - top;
        double middle = (top + bottom) / 2;
        double room = Math.max(10, right - left);
        List<Mark> marks = side.marks();
        Font font = Draw.of(Fonts.DISPLAY, Draw.fit(g, Fonts.DISPLAY, side.text(), room, sizeForCap(g, Fonts.DISPLAY, content * (marks.isEmpty() ? 0.42 : 0.38))));
        double textX = atRight ? right - Draw.width(g, font, side.text()) : left;
        if (marks.isEmpty()) {
            Draw.textMiddle(g, side.text(), textX, middle, font, Color.WHITE);
            return;
        }
        double d = content * 0.38;
        double row = bulletsWidth(g, marks, d, d * 0.28);
        if (row > room) {
            d = Math.max(content * 0.22, d * room / row);
        }
        double gap = d * 0.28;
        int shown = marks.size();
        String rest = "";
        Font small = Draw.of(Fonts.SEMIBOLD, sizeForCap(g, Fonts.SEMIBOLD, d * 0.55));
        while (shown > 1 && bulletsWidth(g, marks.subList(0, shown), d, gap) + (rest.isEmpty() ? 0 : gap + Draw.width(g, small, rest)) > room + 0.5) {
            shown--;
            rest = "+" + (marks.size() - shown);
        }
        List<Mark> first = marks.subList(0, shown);
        row = bulletsWidth(g, first, d, gap) + (rest.isEmpty() ? 0 : gap + Draw.width(g, small, rest));
        double cap = Draw.cap(g, font);
        double space = content * 0.12;
        double baseline = middle - (cap + space + d) / 2 + cap;
        Draw.text(g, side.text(), textX, baseline, font, Color.WHITE);
        double x = atRight ? right - row : left;
        bulletRow(g, first, x, baseline + space + d / 2, d, gap, true);
        if (!rest.isEmpty()) {
            Draw.textMiddle(g, rest, x + row - Draw.width(g, small, rest), baseline + space + d / 2, small, SOFT);
        }
    }

    /** Arrow and bullets on the first row, the text wrapped under them. */
    private static void stacked(Graphics2D g, Arrow arrow, List<Mark> marks, String text, @Nullable String note,
                                double pad, double top, double bottom, int width) {
        double inner = width - 2 * pad;
        double room = bottom - top;
        boolean headRow = arrow != Arrow.NONE || !marks.isEmpty();
        double rowHeight = headRow ? room * (text.isEmpty() ? 0.7 : 0.36) : 0;
        double d = Math.min(rowHeight * 0.86, inner / Math.max(1, marks.size() + (arrow == Arrow.NONE ? 0 : 1)) * 0.82);
        double gap = d * 0.2;
        double y = top + (headRow ? rowHeight / 2 + room * 0.04 : 0);
        if (headRow) {
            double x = pad;
            if (arrow != Arrow.NONE && !arrow.onRight()) {
                drawArrow(g, arrow, x + d / 2, y, d);
                x += d + gap * 1.5;
            }
            bulletRow(g, marks, x, y, d, gap);
            if (arrow != Arrow.NONE && arrow.onRight()) {
                drawArrow(g, arrow, width - pad - d / 2, y, d);
            }
        }
        if (text.isEmpty()) {
            return;
        }
        double textTop = top + rowHeight + room * 0.08;
        double textRoom = bottom - textTop - (note == null ? 0 : room * 0.14);
        int maxLines = headRow ? 2 : 3;
        double size = Draw.fitWrapped(g, Fonts.DISPLAY, text, inner, maxLines, sizeForCap(g, Fonts.DISPLAY, Math.min(textRoom * 0.42, room * 0.22)), 5);
        Font font = Draw.of(Fonts.DISPLAY, size);
        List<String> lines = Draw.wrap(g, font, text, inner, maxLines);
        if (lines == null) {
            lines = List.of(text);
        }
        double cap = Draw.cap(g, font);
        double yy = textTop + cap;
        for (String line : lines) {
            Draw.text(g, line, pad, yy, font, Color.WHITE);
            yy += cap * 1.4;
        }
        if (note != null) {
            Font small = Draw.of(Fonts.SEMIBOLD, Draw.fit(g, Fonts.SEMIBOLD, note, inner, sizeForCap(g, Fonts.SEMIBOLD, room * 0.07)));
            Draw.text(g, note, pad, yy - cap * 0.4 + Draw.cap(g, small) * 1.3, small, SOFT);
        }
    }

    // ---------------------------------------------------------------- pair (two tracks, one each way)

    /**
     * One side of a pair sign: the track's bullets, its name and where its trains go.
     *
     * @param track a track that several lines share: its name large, the bullets small in a row under it
     */
    public record Side(List<Mark> marks, String text, @Nullable String note, boolean track) {
        public Side(List<Mark> marks, String text, @Nullable String note) {
            this(marks, text, note, false);
        }
    }

    /**
     * Two tracks on one sign, as over an island platform: the left one with an arrow pointing left,
     * the right one with an arrow pointing right. A long strip puts them side by side with a rule
     * between; a narrow or tall sign (a pylon) puts the left one above the right one.
     */
    public static BufferedImage pair(Side left, Side right, int width, int height) {
        BufferedImage image = Draw.canvas(width, height, BLACK);
        Graphics2D g = Draw.graphics(image);
        try {
            double u = Math.min(height, width * 0.9);
            double aspect = (double) width / height;
            if (aspect >= 3.0) {
                double top = stripe(g, u, width);
                double bottom = height - u * 0.09;
                double pad = Draw.clamp(u * 0.13, 6, 40);
                int half = width / 2;
                strip(g, Arrow.LEFT, left, pad, top, bottom, half);
                AffineTransform saved = g.getTransform();
                g.translate(half, 0);
                stripRight(g, right, pad, top, bottom, width - half);
                g.setTransform(saved);
                g.setColor(new Color(0x5A5A5A));
                g.fill(new Rectangle2D.Double(half - Math.max(1, u * 0.012), top + (bottom - top) * 0.12, Math.max(2, u * 0.024), (bottom - top) * 0.76));
            } else {
                double top = stripe(g, Math.min(u, width * 0.9), width);
                double bottom = height - u * 0.05;
                double pad = Draw.clamp(width * 0.08, 4, 30);
                double mid = (top + bottom) / 2;
                narrowRow(g, true, left.marks(), left.text(), pad, top, mid, width);
                g.setColor(new Color(0x5A5A5A));
                g.fill(new Rectangle2D.Double(pad, mid - 1, width - 2 * pad, 2));
                narrowRow(g, false, right.marks(), right.text(), pad, mid, bottom, width);
            }
            return image;
        } finally {
            g.dispose();
        }
    }

    /**
     * Two tracks reached the same way, as at the foot of the stairs to an island: one arrow, then
     * each track on its own half with a rule between, so a track with no trains is still named and
     * the line shown belongs plainly to its own track.
     */
    public static BufferedImage split(Arrow arrow, Side left, Side right, int width, int height) {
        BufferedImage image = Draw.canvas(width, height, BLACK);
        Graphics2D g = Draw.graphics(image);
        try {
            double u = Math.min(height, width * 0.9);
            double top = stripe(g, u, width);
            double bottom = height - u * 0.09;
            double pad = Draw.clamp(u * 0.13, 6, 40);
            double content = bottom - top;
            double middle = (top + bottom) / 2;
            double start = 0;
            double end = width;
            if (arrow != Arrow.NONE) {
                double size = content * 0.68;
                if (arrow.onRight()) {
                    drawArrow(g, arrow, width - pad - size / 2, middle, size);
                    end = width - pad - size;
                } else {
                    drawArrow(g, arrow, pad + size / 2, middle, size);
                    start = pad + size;
                }
            }
            int half = (int) Math.round((end - start) / 2);
            AffineTransform saved = g.getTransform();
            g.translate(start, 0);
            strip(g, Arrow.NONE, left, pad, top, bottom, half);
            g.setTransform(saved);
            g.translate(start + half, 0);
            strip(g, Arrow.NONE, right, pad, top, bottom, (int) Math.round(end - start - half));
            g.setTransform(saved);
            g.setColor(new Color(0x5A5A5A));
            g.fill(new Rectangle2D.Double(start + half - Math.max(1, u * 0.012), top + content * 0.12, Math.max(2, u * 0.024), content * 0.76));
            return image;
        } finally {
            g.dispose();
        }
    }

    /**
     * A narrow row (a pylon): a modest arrow on its side and the number as large as fits, or, with no
     * number (a subway platform), the line's bullet.
     */
    private static void narrowRow(Graphics2D g, boolean leftArrow, List<Mark> marks, String text, double pad, double top, double bottom,
                                  int width) {
        double content = bottom - top;
        double middle = (top + bottom) / 2;
        double size = Math.min(content * 0.5, width * 0.34);
        double textRoom = width - 2 * pad - size - pad * 0.6;
        if (text.isBlank() && !marks.isEmpty()) {
            double d = Math.min(content * 0.62, textRoom);
            double gap = d * 0.2;
            double bullets = bulletsWidth(g, marks, d, gap);
            if (bullets > textRoom) {
                d *= textRoom / bullets;
                gap = d * 0.2;
                bullets = bulletsWidth(g, marks, d, gap);
            }
            if (leftArrow) {
                drawArrow(g, Arrow.LEFT, pad + size / 2, middle, size);
                bulletRow(g, marks, width - pad - bullets, middle, d, gap);
            } else {
                bulletRow(g, marks, pad, middle, d, gap);
                drawArrow(g, Arrow.RIGHT, width - pad - size / 2, middle, size);
            }
            return;
        }
        Font font = Draw.of(Fonts.DISPLAY, Draw.fit(g, Fonts.DISPLAY, text, textRoom, sizeForCap(g, Fonts.DISPLAY, content * 0.42)));
        double tw = Draw.width(g, font, text);
        if (leftArrow) {
            drawArrow(g, Arrow.LEFT, pad + size / 2, middle, size);
            Draw.textMiddle(g, text, width - pad - tw, middle, font, Color.WHITE);
        } else {
            Draw.textMiddle(g, text, pad, middle, font, Color.WHITE);
            drawArrow(g, Arrow.RIGHT, width - pad - size / 2, middle, size);
        }
    }

    /** A row whose arrow points right and stands at the right end, its text running up to it. */
    private static void stripRight(Graphics2D g, Side side, double pad, double top, double bottom, int width) {
        List<Mark> marks = side.marks();
        String text = side.text();
        String note = side.note();
        double content = bottom - top;
        double middle = (top + bottom) / 2;
        double size = content * 0.68;
        drawArrow(g, Arrow.RIGHT, width - pad - size / 2, middle, size);
        double right = width - pad - size - pad;
        if (side.track()) {
            track(g, side, pad, right, top, bottom, true);
            return;
        }
        double d = content * 0.62;
        double gap = d * 0.2;
        double bullets = bulletsWidth(g, marks, d, gap);
        double left = pad;
        double room = Math.max(10, right - left - (marks.isEmpty() ? 0 : bullets + pad * 0.8));
        double mainCap = content * (note == null ? 0.42 : 0.34);
        double fs = Draw.fit(g, Fonts.DISPLAY, text, room, sizeForCap(g, Fonts.DISPLAY, mainCap));
        Font font = Draw.of(Fonts.DISPLAY, fs);
        double textWidth = Draw.width(g, font, text);
        double x = Math.max(left, right - textWidth - (marks.isEmpty() ? 0 : bullets + pad * 0.8));
        if (!marks.isEmpty()) {
            bulletRow(g, marks, x, middle, d, gap);
            x += bullets + pad * 0.8;
        }
        if (note == null) {
            Draw.textMiddle(g, text, x, middle, font, Color.WHITE);
        } else {
            double cap = Draw.cap(g, font);
            Font small = Draw.of(Fonts.SEMIBOLD, Draw.fit(g, Fonts.SEMIBOLD, note, room, sizeForCap(g, Fonts.SEMIBOLD, content * 0.17)));
            double smallCap = Draw.cap(g, small);
            double baseline = middle - (cap + smallCap * 2.0) / 2 + cap;
            Draw.text(g, text, x, baseline, font, Color.WHITE);
            Draw.text(g, note, x, baseline + smallCap * 2.0, small, SOFT);
        }
    }

    // ---------------------------------------------------------------- panel

    public static BufferedImage panel(String title, @Nullable String subtitle, List<Row> rows, int width, int height) {
        BufferedImage image = Draw.canvas(width, height, BLACK);
        Graphics2D g = Draw.graphics(image);
        try {
            double u = Math.min(height, width * 0.6);
            double top = stripe(g, Math.min(DisplayRenderer.TILE * 1.25, height * 0.3), width);
            double pad = Draw.clamp(Math.min(width, height) * 0.06, 6, 36);
            double inner = width - 2 * pad;
            // Heading: the station name large, the subtitle small beside or under it.
            double titleCap = Draw.clamp(height * 0.075, 7, 60);
            Font titleFont = Draw.of(Fonts.DISPLAY, Draw.fit(g, Fonts.DISPLAY, title, inner * (subtitle == null ? 1 : 0.62), sizeForCap(g, Fonts.DISPLAY, titleCap)));
            double cap = Draw.cap(g, titleFont);
            double y = top + pad * 0.6 + cap;
            Draw.text(g, title, pad, y, titleFont, Color.WHITE);
            if (subtitle != null) {
                Font sub = Draw.of(Fonts.SEMIBOLD, Draw.fit(g, Fonts.SEMIBOLD, subtitle, inner * 0.36, sizeForCap(g, Fonts.SEMIBOLD, cap * 0.5)));
                Draw.text(g, subtitle, width - pad - Draw.width(g, sub, subtitle), y, sub, SOFT);
            }
            y += cap * 0.75;
            g.setColor(new Color(0x5A5A5A));
            g.fill(new Rectangle2D.Double(pad, y, inner, Math.max(1, Math.round(u * 0.008))));
            y += pad * 0.5;
            if (rows.isEmpty()) {
                return image;
            }
            double bottom = height - pad * 0.7;
            double weight = 0;
            for (Row row : rows) {
                weight += row.heading() ? 0.7 : 1.0;
            }
            double unit = Math.min((bottom - y) / weight, Math.max(18, u * 0.2));
            double d = unit * 0.7;
            double gap = d * 0.18;
            // Each section (rows between headings) has one bullet column, so its texts start together.
            double[] column = new double[rows.size()];
            for (int from = 0; from < rows.size(); ) {
                int to = from;
                int most = 0;
                while (to < rows.size() && !rows.get(to).heading()) {
                    most = Math.max(most, rows.get(to).marks().size());
                    to++;
                }
                double width0 = most == 0 ? 0 : Math.min(inner * 0.4, most * (d + gap) - gap) + pad * 0.6;
                for (int k = from; k < to; k++) column[k] = width0;
                from = Math.max(to, from + 1);
            }
            // One text size for every row, the largest at which all of them fit; notes a step smaller.
            double textSize = sizeForCap(g, Fonts.BOLD, unit * 0.3);
            while (textSize > 6) {
                boolean fits = true;
                for (int k = 0; k < rows.size() && fits; k++) {
                    Row row = rows.get(k);
                    if (row.heading()) continue;
                    double nw = row.note() == null ? 0 : Draw.width(g, Draw.of(Fonts.SEMIBOLD, textSize * 0.8), row.note()) + pad;
                    fits = Draw.width(g, Draw.of(Fonts.BOLD, textSize), row.text()) <= inner - column[k] - nw;
                }
                if (fits) break;
                textSize *= 0.96;
            }
            Font font = Draw.of(Fonts.BOLD, textSize);
            Font noteFont = Draw.of(Fonts.SEMIBOLD, textSize * 0.8);
            for (int k = 0; k < rows.size(); k++) {
                Row row = rows.get(k);
                if (row.heading()) {
                    double h = unit * 0.7;
                    Font hf = Draw.of(Fonts.BOLD, sizeForCap(g, Fonts.BOLD, h * 0.34));
                    Draw.textMiddle(g, row.text(), pad, y + h * 0.62, hf, SOFT);
                    double tw = Draw.width(g, hf, row.text());
                    g.setColor(new Color(0x3A3A3A));
                    g.draw(new Line2D.Double(pad + tw + pad * 0.5, y + h * 0.62, width - pad, y + h * 0.62));
                    y += h;
                    continue;
                }
                double middle = y + unit / 2;
                bulletRow(g, row.marks(), pad, middle, d, gap);
                if (row.note() != null) {
                    Draw.textMiddle(g, row.note(), width - pad - Draw.width(g, noteFont, row.note()), middle, noteFont, SOFT);
                }
                Draw.textMiddle(g, row.text(), pad + column[k], middle, font, Color.WHITE);
                y += unit;
            }
            return image;
        } finally {
            g.dispose();
        }
    }

    // ---------------------------------------------------------------- service status

    /** A line on the status panel: its bullet and name, and a notice when it does not run normally. */
    public record Status(Mark mark, String name, @Nullable String notice) {
    }

    static final Color GOOD = new Color(0x6CBE45);
    static final Color NOTICE = new Color(0xFCCC0A);

    /** Every line and whether it runs: the sign's black panel, bullets, names, a green or amber state. */
    public static BufferedImage status(String title, List<Status> rows, int width, int height) {
        BufferedImage image = Draw.canvas(width, height, BLACK);
        Graphics2D g = Draw.graphics(image);
        try {
            double top = stripe(g, Math.min(DisplayRenderer.TILE * 1.25, height * 0.3), width);
            double pad = Draw.clamp(Math.min(width, height) * 0.06, 6, 36);
            double inner = width - 2 * pad;
            double titleCap = Draw.clamp(height * 0.075, 7, 60);
            Font titleFont = Draw.of(Fonts.DISPLAY, Draw.fit(g, Fonts.DISPLAY, title, inner, sizeForCap(g, Fonts.DISPLAY, titleCap)));
            double cap = Draw.cap(g, titleFont);
            double y = top + pad * 0.6 + cap;
            Draw.text(g, title, pad, y, titleFont, Color.WHITE);
            y += cap * 0.75;
            g.setColor(new Color(0x5A5A5A));
            g.fill(new Rectangle2D.Double(pad, y, inner, Math.max(1, Math.round(Math.min(width, height) * 0.006))));
            y += pad * 0.5;
            if (rows.isEmpty()) {
                return image;
            }
            double bottom = height - pad * 0.7;
            double unit = Math.min((bottom - y) / rows.size(), Math.max(18, Math.min(height, width * 0.6) * 0.2));
            double d = unit * 0.66;
            double textSize = sizeForCap(g, Fonts.BOLD, unit * 0.3);
            double stateSize = textSize * 0.82;
            for (Status row : rows) {
                String state = row.notice() == null ? "Good service" : row.notice();
                while (textSize > 6 && Draw.width(g, Draw.of(Fonts.BOLD, textSize), row.name()) + Draw.width(g, Draw.of(Fonts.SEMIBOLD, textSize * 0.82),
                        state) + d + pad * 2.2 > inner) {
                    textSize *= 0.96;
                }
            }
            stateSize = textSize * 0.82;
            Font font = Draw.of(Fonts.BOLD, textSize);
            Font stateFont = Draw.of(Fonts.SEMIBOLD, stateSize);
            for (Status row : rows) {
                double middle = y + unit / 2;
                double w = Draw.bullet(g, row.mark().badge(), row.mark().color(), pad, middle, d);
                Draw.textMiddle(g, row.name(), pad + w + pad * 0.6, middle, font, Color.WHITE);
                String state = row.notice() == null ? "Good service" : row.notice();
                double sw = Draw.width(g, stateFont, state);
                double dot = stateSize * 0.42;
                Color colour = row.notice() == null ? GOOD : NOTICE;
                Draw.textMiddle(g, state, width - pad - sw, middle, stateFont, colour);
                g.setColor(colour);
                g.fill(new java.awt.geom.Ellipse2D.Double(width - pad - sw - dot * 2.2, middle - dot / 2, dot, dot));
                y += unit;
            }
            return image;
        } finally {
            g.dispose();
        }
    }

    // ---------------------------------------------------------------- countdown clock

    /**
     * One coming train on a countdown clock: its line's bullet, where it goes, the platform it
     * leaves from ("Track 4") and when ("3 min").
     *
     * @param platform the platform to show, or null on a clock of one platform, which hangs over it,
     *                 and for a train that has not been given one yet
     */
    public record Countdown(Mark mark, String destination, @Nullable String platform, String due, boolean alert) {
    }

    private static final Color ALERT = new Color(0xF5A623);
    private static final double COUNTDOWN_ROW = 52;

    /** How many trains a countdown clock of this size lists: two on a clock one frame high. */
    public static int countdownRows(int width, int height) {
        return Math.max(1, Math.min(4, (int) Math.floor((height - 18) / COUNTDOWN_ROW)));
    }

    /**
     * A platform countdown clock in the manner of New York's: the next trains one under the other,
     * each with its line's bullet, its destination and the minutes until it comes on the right,
     * the platform in small letters before them where the clock is for several.
     */
    public static BufferedImage countdown(List<Countdown> trains, String empty, int width, int height) {
        BufferedImage image = Draw.canvas(width, height, BLACK);
        Graphics2D g = Draw.graphics(image);
        try {
            double u = Math.min(Math.min(height, width * 0.9), 128);
            double top = stripe(g, u, width);
            double bottom = height - u * 0.06;
            double pad = Draw.clamp(u * 0.13, 6, 40);
            int rows = countdownRows(width, height);
            double rowHeight = (bottom - top) / rows;
            if (trains.isEmpty()) {
                Font font = Draw.of(Fonts.SEMIBOLD, Draw.fit(g, Fonts.SEMIBOLD, empty, width - 2 * pad,
                        sizeForCap(g, Fonts.SEMIBOLD, rowHeight * 0.34)));
                Draw.textMiddle(g, empty, pad, (top + bottom) / 2, font, SOFT);
                return image;
            }
            for (int index = 0; index < Math.min(rows, trains.size()); index++) {
                Countdown train = trains.get(index);
                double rowTop = top + index * rowHeight;
                double middle = rowTop + rowHeight / 2;
                if (index > 0) {
                    g.setColor(new Color(0x3A3A3A));
                    g.fill(new Rectangle2D.Double(pad, rowTop - 1, width - 2 * pad, 2));
                }
                double x = pad + Draw.bullet(g, train.mark().badge(), train.mark().color(), pad, middle, rowHeight * 0.68,
                        train.mark().express()) + pad * 0.7;
                Font dueFont = Draw.of(Fonts.DISPLAY, sizeForCap(g, Fonts.DISPLAY, rowHeight * 0.34));
                double dueWidth = Draw.width(g, dueFont, train.due());
                Draw.textMiddle(g, train.due(), width - pad - dueWidth, middle, dueFont, train.alert() ? ALERT : Color.WHITE);
                double right = width - pad - dueWidth - pad * 0.8;
                if (train.platform() != null && !train.platform().isEmpty()) {
                    // The platforms of all rows start in one column, as wide as the widest time leaves.
                    Font small = Draw.of(Fonts.SEMIBOLD, sizeForCap(g, Fonts.SEMIBOLD, rowHeight * 0.23));
                    double column = width - pad - pad * 0.8;
                    for (Countdown other : trains.subList(0, Math.min(rows, trains.size()))) {
                        double platformWidth = other.platform() == null ? 0 : Draw.width(g, small, other.platform());
                        column = Math.min(column, width - pad - Draw.width(g, dueFont, other.due()) - pad * 1.1 - platformWidth);
                    }
                    Draw.textMiddle(g, train.platform(), column, middle, small, SOFT);
                    right = column - pad * 0.8;
                }
                double room = Math.max(10, right - x);
                Font font = Draw.of(Fonts.DISPLAY, Draw.fit(g, Fonts.DISPLAY, train.destination(), room,
                        sizeForCap(g, Fonts.DISPLAY, rowHeight * 0.34)));
                Draw.textMiddle(g, train.destination(), x, middle, font, Color.WHITE);
            }
            return image;
        } finally {
            g.dispose();
        }
    }

    // ---------------------------------------------------------------- parts

    /** The white pinstripe near the top that every New York sign carries; answers where content starts. */
    private static double stripe(Graphics2D g, double u, int width) {
        double stripeY = u * 0.1;
        double stripe = Math.max(2, Math.round(u * 0.035));
        g.setColor(Color.WHITE);
        g.fill(new Rectangle2D.Double(0, Math.round(stripeY), width, stripe));
        return stripeY + stripe + u * 0.06;
    }

    /** A plain solid arrow of {@code size} pixels centred on (cx, cy), turned to the direction. */
    static void drawArrow(Graphics2D g, Arrow arrow, double cx, double cy, double size) {
        if (arrow == Arrow.NONE) {
            return;
        }
        double length = size * (arrow.degrees % 90 == 0 ? 0.95 : 0.85);
        double height = length * 0.86;
        double shaft = height * 0.34;
        double head = length * 0.52;
        Path2D.Double path = new Path2D.Double();
        double tip = length / 2;
        path.moveTo(tip, 0);
        path.lineTo(tip - head, -height / 2);
        path.lineTo(tip - head, -shaft / 2);
        path.lineTo(-length / 2, -shaft / 2);
        path.lineTo(-length / 2, shaft / 2);
        path.lineTo(tip - head, shaft / 2);
        path.lineTo(tip - head, height / 2);
        path.closePath();
        AffineTransform turn = new AffineTransform();
        turn.translate(cx, cy);
        turn.rotate(Math.toRadians(arrow.degrees));
        g.setColor(Color.WHITE);
        g.fill(turn.createTransformedShape(path));
    }

    private static double bulletsWidth(Graphics2D g, List<Mark> marks, double d, double gap) {
        double total = 0;
        for (Mark mark : marks) {
            total += Draw.bulletWidth(g, mark.badge(), d) + gap;
        }
        return Math.max(0, total - gap);
    }

    private static void bulletRow(Graphics2D g, List<Mark> marks, double x, double middle, double d, double gap) {
        bulletRow(g, marks, x, middle, d, gap, false);
    }

    /** @param large true for the small bullets under the name of a track, whose letters fill more of them */
    private static void bulletRow(Graphics2D g, List<Mark> marks, double x, double middle, double d, double gap, boolean large) {
        for (Mark mark : marks) {
            x += Draw.bullet(g, mark.badge(), mark.color(), x, middle, d, mark.express(), large) + gap;
        }
    }

    private static double sizeForCap(Graphics2D g, Font font, double cap) {
        double at100 = Draw.cap(g, Draw.of(font, 100));
        return Math.max(4, cap * 100 / at100);
    }
}
