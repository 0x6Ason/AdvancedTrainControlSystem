package dev.advancedtrains.atcs.display;

import org.jspecify.annotations.Nullable;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Shape;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The railway as a diagram, in the manner of the New York subway map and the Hong Kong MTR map that
 * the website follows: stations keep their compass order but sit on a grid, long empty stretches are
 * shortened, every link runs straight or at 45 degrees with rounded bends, lines that share a link
 * run side by side, interchanges and ends are white capsules ringed in black, ordinary stops white
 * dots, names are set in Inter with a white halo where they clash with nothing. A black band with
 * the white pinstripe of the signs carries the title; the lines' bullets and names close the map.
 */
public final class SchematicMapRenderer {
    /** A line: its bullet, name, colour and its runs of stations (one per service). */
    public record MapLine(String id, String badge, String name, int color, List<List<String>> runs, boolean suspended) {
    }

    /** A station and where it is in the world. */
    public record MapStation(String id, String name, double x, double z) {
    }

    static final Color PAPER = Color.WHITE;
    static final Color INK = new Color(0x111111);
    static final Color HERE = new Color(0xD7263D);

    private SchematicMapRenderer() {
    }

    public static BufferedImage draw(String title, List<MapLine> lines, List<MapStation> stations, @Nullable String hereId,
                                     int width, int height) {
        BufferedImage image = Draw.canvas(width, height, PAPER);
        Graphics2D g = Draw.graphics(image);
        try {
            Map<String, MapStation> byId = new LinkedHashMap<>();
            stations.forEach(s -> byId.put(s.id(), s));
            // ---- header: black band, white pinstripe, the title
            double u = Math.min(height, width * 0.9);
            double band = Draw.clamp(Math.min(width, height) * 0.11, 16, 96);
            g.setColor(StationSignRenderer.BLACK);
            g.fill(new Rectangle2D.Double(0, 0, width, band));
            g.setColor(Color.WHITE);
            g.fill(new Rectangle2D.Double(0, Math.round(band * 0.12), width, Math.max(1, Math.round(band * 0.05))));
            double pad = Draw.clamp(Math.min(width, height) * 0.04, 4, 30);
            Font titleFont = Draw.of(Fonts.DISPLAY, Draw.fit(g, Fonts.DISPLAY, title, width - 2 * pad, band * 0.48));
            Draw.textMiddle(g, title, pad, band * 0.6, titleFont, Color.WHITE);
            // ---- which lines and stations take part
            List<MapLine> shown = new ArrayList<>();
            Set<String> used = new LinkedHashSet<>();
            for (MapLine line : lines) {
                List<List<String>> runs = new ArrayList<>();
                for (List<String> run : line.runs()) {
                    List<String> kept = run.stream().filter(byId::containsKey).toList();
                    if (kept.size() >= 2) {
                        runs.add(kept);
                        used.addAll(kept);
                    }
                }
                if (!runs.isEmpty()) {
                    shown.add(new MapLine(line.id(), line.badge(), line.name(), line.color(), runs, line.suspended()));
                }
            }
            if (hereId != null && byId.containsKey(hereId)) {
                used.add(hereId);
            }
            // ---- legend at the foot
            double legendH = shown.isEmpty() ? 0 : legend(g, shown, pad, width, height, true);
            double top = band + pad * 1.5;
            double bottom = height - legendH - pad;
            if (used.isEmpty()) {
                Font f = Draw.of(Fonts.BOLD, band * 0.3);
                Draw.textMiddle(g, "No lines yet", pad, (top + bottom) / 2, f, new Color(0x6E7781));
                return image;
            }
            // ---- layout on a grid
            Map<String, int[]> grid = layout(used, byId);
            Map<String, Set<String>> linesAt = new HashMap<>();
            Map<String, List<String>> edgeLines = new LinkedHashMap<>();
            Map<String, Integer> degree = new HashMap<>();
            for (MapLine line : shown) {
                for (List<String> run : line.runs()) {
                    for (int i = 0; i < run.size(); i++) {
                        linesAt.computeIfAbsent(run.get(i), k -> new LinkedHashSet<>()).add(line.id());
                        if (i == 0) continue;
                        String a = run.get(i - 1), b = run.get(i);
                        if (a.equals(b)) continue;
                        String key = a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
                        List<String> on = edgeLines.computeIfAbsent(key, k -> new ArrayList<>());
                        if (!on.contains(line.id())) {
                            on.add(line.id());
                            degree.merge(a, 1, Integer::sum);
                            degree.merge(b, 1, Integer::sum);
                        }
                    }
                }
            }
            dropExpressLinks(edgeLines, shown);
            int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            for (int[] p : grid.values()) {
                minX = Math.min(minX, p[0]); maxX = Math.max(maxX, p[0]);
                minZ = Math.min(minZ, p[1]); maxZ = Math.max(maxZ, p[1]);
            }
            double fs = Draw.clamp(Math.min(width, height) / 34.0, 10, 28);
            double longest = 0;
            for (String id : used) longest = Math.max(longest, Draw.width(g, Draw.of(Fonts.BOLD, fs), byId.get(id).name()));
            double labelRoom = Math.min(width * 0.2, longest * 0.55 + pad);
            double areaW = width - 2 * pad - labelRoom * 2;
            double areaH = bottom - top;
            double scale = Math.min(areaW / Math.max(1, maxX - minX), areaH / Math.max(1, maxZ - minZ));
            scale = Math.min(scale, Math.min(width, height) / 4.0);
            double ox = (width - (maxX - minX) * scale) / 2 - minX * scale;
            double oy = top + (areaH - (maxZ - minZ) * scale) / 2 - minZ * scale;
            final double s = scale;
            java.util.function.Function<String, Point2D> at = id -> {
                int[] p = grid.get(id);
                return new Point2D.Double(ox + p[0] * s, oy + p[1] * s);
            };
            double t = Draw.clamp(Math.min(width, height) / 85.0, 3, 14);
            t = Math.min(t, scale * 0.3);
            double spacing = t * 1.12;
            List<Rectangle2D> obstacles = new ArrayList<>();
            Map<String, Integer> order = new HashMap<>();
            for (int i = 0; i < shown.size(); i++) order.put(shown.get(i).id(), i);
            Map<String, MapLine> lineById = new HashMap<>();
            shown.forEach(l -> lineById.put(l.id(), l));
            // ---- lines, side by side where they share a link
            for (Map.Entry<String, List<String>> entry : edgeLines.entrySet()) {
                String[] ab = entry.getKey().split("\\|");
                List<String> on = new ArrayList<>(entry.getValue());
                on.sort(Comparator.comparingInt(order::get));
                Point2D a = at.apply(ab[0]), b = at.apply(ab[1]);
                Point2D bend = bend(grid.get(ab[0]), grid.get(ab[1]), grid, ab, ox, oy, s);
                for (int i = 0; i < on.size(); i++) {
                    double off = (i - (on.size() - 1) / 2.0) * spacing;
                    Path2D path = offsetPath(a, bend, b, off, Math.max(t * 1.5, s * 0.55));
                    MapLine line = lineById.get(on.get(i));
                    g.setStroke(new BasicStroke((float) t, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g.setColor(line.suspended() ? new Color(0xB0B0B0) : new Color(line.color()));
                    g.draw(path);
                    sample(path, t, obstacles);
                }
            }
            // ---- stations
            Map<String, Double> radius = new HashMap<>();
            for (String id : used) {
                Point2D p = at.apply(id);
                int k = linesAt.getOrDefault(id, Set.of()).size();
                int widest = 1;
                for (Map.Entry<String, List<String>> entry : edgeLines.entrySet()) {
                    String[] ab = entry.getKey().split("\\|");
                    if (ab[0].equals(id) || ab[1].equals(id)) widest = Math.max(widest, entry.getValue().size());
                }
                boolean big = k >= 2 || degree.getOrDefault(id, 0) <= 1 || widest >= 2;
                double r = big ? Math.max(t * 0.95, widest * spacing / 2 + t * 0.35) : t * 0.42;
                radius.put(id, r);
                if (big) {
                    g.setColor(PAPER);
                    g.fill(new Ellipse2D.Double(p.getX() - r, p.getY() - r, 2 * r, 2 * r));
                    g.setColor(INK);
                    g.setStroke(new BasicStroke((float) Math.max(1.2, t * 0.38)));
                    g.draw(new Ellipse2D.Double(p.getX() - r, p.getY() - r, 2 * r, 2 * r));
                } else {
                    g.setColor(PAPER);
                    g.fill(new Ellipse2D.Double(p.getX() - r, p.getY() - r, 2 * r, 2 * r));
                }
                if (id.equals(hereId)) {
                    double rr = r + t * 0.9;
                    g.setColor(HERE);
                    g.setStroke(new BasicStroke((float) Math.max(1.5, t * 0.55)));
                    g.draw(new Ellipse2D.Double(p.getX() - rr, p.getY() - rr, 2 * rr, 2 * rr));
                }
                obstacles.add(new Rectangle2D.Double(p.getX() - r, p.getY() - r, 2 * r, 2 * r));
            }
            // ---- names, placed where they clash with nothing
            List<Rectangle2D> labels = new ArrayList<>();
            List<String> byImportance = new ArrayList<>(used);
            byImportance.sort(Comparator.comparingInt((String id) -> -(linesAt.getOrDefault(id, Set.of()).size() * 10 + (id.equals(hereId) ? 100 : 0))));
            for (String id : byImportance) {
                MapStation st = byId.get(id);
                boolean major = linesAt.getOrDefault(id, Set.of()).size() >= 2 || id.equals(hereId);
                Font font = Draw.of(major ? Fonts.BOLD : Fonts.SEMIBOLD, fs);
                String name = st.name();
                boolean here = id.equals(hereId);
                Font hereFont = Draw.of(Fonts.BOLD, fs * 0.78);
                double w = Math.max(Draw.width(g, font, name), here ? Draw.width(g, hereFont, "You are here") : 0);
                double cap = Draw.cap(g, font) * (here ? 2.4 : 1);
                Point2D p = at.apply(id);
                double r = radius.get(id) + t * 0.5;
                double[][] cands = {{r, 0, 0}, {-r, 0, 1}, {0, r + cap, 2}, {0, -r - cap, 3}, {r * 0.8, r * 0.8 + cap * 0.6, 0},
                        {r * 0.8, -r * 0.8 - cap * 0.6, 0}, {-r * 0.8, r * 0.8 + cap * 0.6, 1}, {-r * 0.8, -r * 0.8 - cap * 0.6, 1}};
                Rectangle2D best = null;
                double bestScore = Double.MAX_VALUE;
                for (int c = 0; c < cands.length; c++) {
                    double[] cand = cands[c];
                    double lx = cand[2] == 0 ? p.getX() + cand[0] : cand[2] == 1 ? p.getX() + cand[0] - w : p.getX() - w / 2;
                    double ly = p.getY() + cand[1] - cap / 2;
                    Rectangle2D box = new Rectangle2D.Double(lx - 2, ly - 2, w + 4, cap + 4);
                    double score = c * 0.5;
                    int hits = 0;
                    for (Rectangle2D o : obstacles) if (o.intersects(box)) hits++;
                    score += Math.min(hits, 4) * 6;
                    for (Rectangle2D o : labels) if (o.intersects(box)) score += 40;
                    if (box.getMinX() < 2 || box.getMaxX() > width - 2 || box.getMinY() < band + 2 || box.getMaxY() > bottom + pad * 0.5) score += 60;
                    if (score < bestScore) {
                        bestScore = score;
                        best = box;
                    }
                }
                if (best == null || (bestScore >= 40 && !major)) continue;
                labels.add(best);
                if (here) {
                    double c1 = Draw.cap(g, font);
                    halo(g, name, best.getX() + 2, best.getY() + 2 + c1, font, HERE);
                    halo(g, "You are here", best.getX() + 2, best.getY() + 2 + c1 * 2.3, hereFont, HERE);
                } else {
                    halo(g, name, best.getX() + 2, best.getY() + 2 + cap, font, INK);
                }
            }
            if (!shown.isEmpty()) {
                legend(g, shown, pad, width, height, false);
            }
            return image;
        } finally {
            g.dispose();
        }
    }

    /**
     * An express that skips stations its line's locals call at is drawn on the locals' line, as the
     * New York map does: a line's direct link a-c goes when the same line also links a to c through
     * up to four stations.
     */
    static void dropExpressLinks(Map<String, List<String>> edgeLines, List<MapLine> lines) {
        for (MapLine line : lines) {
            for (List<String> run : line.runs()) {
                for (int i = 1; i < run.size(); i++) {
                    String a = run.get(i - 1), c = run.get(i);
                    if (skippedByAnother(line, run, a, c)) {
                        String key = a.compareTo(c) < 0 ? a + "|" + c : c + "|" + a;
                        List<String> on = edgeLines.get(key);
                        if (on != null) on.remove(line.id());
                    }
                }
            }
        }
        edgeLines.values().removeIf(List::isEmpty);
    }

    /** Whether another run of the line calls between a and c (an express skipping a local's stops). */
    private static boolean skippedByAnother(MapLine line, List<String> self, String a, String c) {
        for (List<String> other : line.runs()) {
            if (other == self) continue;
            int ia = other.indexOf(a), ic = other.indexOf(c);
            if (ia < 0 || ic < 0) continue;
            int gap = Math.abs(ic - ia);
            if (gap < 2 || gap > 5) continue;
            // An express: every station between them on the other run is one this run does not call at.
            Set<String> mine = new HashSet<>(self);
            boolean skips = true;
            for (String between : other.subList(Math.min(ia, ic) + 1, Math.max(ia, ic))) {
                if (mine.contains(between)) {
                    skips = false;
                    break;
                }
            }
            if (skips) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- layout

    /** Grid cells for the stations: compass order kept, collisions moved aside, long empty gaps shortened. */
    static Map<String, int[]> layout(Set<String> ids, Map<String, MapStation> byId) {
        List<String> list = new ArrayList<>(ids);
        Map<String, int[]> grid = new LinkedHashMap<>();
        if (list.size() == 1) {
            grid.put(list.get(0), new int[] {0, 0});
            return grid;
        }
        List<Double> nearest = new ArrayList<>();
        for (String a : list) {
            double best = Double.MAX_VALUE;
            for (String b : list) {
                if (a.equals(b)) continue;
                MapStation sa = byId.get(a), sb = byId.get(b);
                best = Math.min(best, Math.hypot(sa.x() - sb.x(), sa.z() - sb.z()));
            }
            nearest.add(best);
        }
        nearest.sort(Double::compare);
        double cell = Math.max(1, nearest.get(nearest.size() / 2) * 0.55);
        double minX = list.stream().mapToDouble(id -> byId.get(id).x()).min().orElse(0);
        double minZ = list.stream().mapToDouble(id -> byId.get(id).z()).min().orElse(0);
        Set<Long> taken = new HashSet<>();
        for (String id : list) {
            MapStation st = byId.get(id);
            int gx = (int) Math.round((st.x() - minX) / cell);
            int gz = (int) Math.round((st.z() - minZ) / cell);
            int[] spot = free(gx, gz, taken);
            taken.add(key(spot[0], spot[1]));
            grid.put(id, spot);
        }
        squeeze(grid, 0);
        squeeze(grid, 1);
        return grid;
    }

    private static int[] free(int gx, int gz, Set<Long> taken) {
        for (int r = 0; r < 12; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    if (!taken.contains(key(gx + dx, gz + dz))) return new int[] {gx + dx, gz + dz};
                }
            }
        }
        return new int[] {gx, gz};
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    /** Long stretches without a station shrink to at most three cells, as on the website's map. */
    private static void squeeze(Map<String, int[]> grid, int axis) {
        List<Integer> values = new ArrayList<>(new java.util.TreeSet<>(grid.values().stream().map(p -> p[axis]).toList()));
        Map<Integer, Integer> to = new HashMap<>();
        int at = 0;
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) at += 1;
            to.put(values.get(i), at);
        }
        grid.values().forEach(p -> p[axis] = to.get(p[axis]));
    }

    /** Where a link turns: a straight run and a 45 degree run, the turn put where it passes no station. */
    private static Point2D bend(int[] a, int[] b, Map<String, int[]> grid, String[] ends, double ox, double oy, double s) {
        int dx = b[0] - a[0], dz = b[1] - a[1];
        if (dx == 0 || dz == 0 || Math.abs(dx) == Math.abs(dz)) {
            return null;
        }
        int m = Math.min(Math.abs(dx), Math.abs(dz));
        int sx = Integer.signum(dx), sz = Integer.signum(dz);
        double[] diagFirst = {a[0] + sx * m, a[1] + sz * m};
        double[] straightFirst = {b[0] - sx * m, b[1] - sz * m};
        double d1 = clearance(diagFirst, grid, ends), d2 = clearance(straightFirst, grid, ends);
        double[] c = d2 >= d1 ? straightFirst : diagFirst;
        return new Point2D.Double(ox + c[0] * s, oy + c[1] * s);
    }

    private static double clearance(double[] p, Map<String, int[]> grid, String[] ends) {
        double best = Double.MAX_VALUE;
        for (Map.Entry<String, int[]> e : grid.entrySet()) {
            if (e.getKey().equals(ends[0]) || e.getKey().equals(ends[1])) continue;
            best = Math.min(best, Math.hypot(e.getValue()[0] - p[0], e.getValue()[1] - p[1]));
        }
        return best;
    }

    /** The link a -> (bend) -> b moved sideways by {@code off} pixels, the turn rounded. */
    static Path2D offsetPath(Point2D a, @Nullable Point2D bend, Point2D b, double off, double radius) {
        Path2D.Double path = new Path2D.Double();
        if (bend == null) {
            double[] n = normal(a, b);
            path.moveTo(a.getX() + n[0] * off, a.getY() + n[1] * off);
            path.lineTo(b.getX() + n[0] * off, b.getY() + n[1] * off);
            return path;
        }
        double[] n1 = normal(a, bend), n2 = normal(bend, b);
        Point2D a1 = new Point2D.Double(a.getX() + n1[0] * off, a.getY() + n1[1] * off);
        Point2D c1 = new Point2D.Double(bend.getX() + n1[0] * off, bend.getY() + n1[1] * off);
        Point2D c2 = new Point2D.Double(bend.getX() + n2[0] * off, bend.getY() + n2[1] * off);
        Point2D b2 = new Point2D.Double(b.getX() + n2[0] * off, b.getY() + n2[1] * off);
        Point2D corner = intersect(a1, c1, c2, b2);
        if (corner == null) corner = c1;
        double l1 = a1.distance(corner), l2 = corner.distance(b2);
        double r = Math.min(radius, Math.min(l1, l2) * 0.5);
        double[] u1 = unit(a1, corner), u2 = unit(corner, b2);
        path.moveTo(a1.getX(), a1.getY());
        path.lineTo(corner.getX() - u1[0] * r, corner.getY() - u1[1] * r);
        path.quadTo(corner.getX(), corner.getY(), corner.getX() + u2[0] * r, corner.getY() + u2[1] * r);
        path.lineTo(b2.getX(), b2.getY());
        return path;
    }

    private static double[] unit(Point2D a, Point2D b) {
        double dx = b.getX() - a.getX(), dy = b.getY() - a.getY();
        double l = Math.max(1e-9, Math.hypot(dx, dy));
        return new double[] {dx / l, dy / l};
    }

    private static double[] normal(Point2D a, Point2D b) {
        double[] u = unit(a, b);
        return new double[] {-u[1], u[0]};
    }

    private static @Nullable Point2D intersect(Point2D p1, Point2D p2, Point2D p3, Point2D p4) {
        double d = (p1.getX() - p2.getX()) * (p3.getY() - p4.getY()) - (p1.getY() - p2.getY()) * (p3.getX() - p4.getX());
        if (Math.abs(d) < 1e-9) return null;
        double t = ((p1.getX() - p3.getX()) * (p3.getY() - p4.getY()) - (p1.getY() - p3.getY()) * (p3.getX() - p4.getX())) / d;
        return new Point2D.Double(p1.getX() + t * (p2.getX() - p1.getX()), p1.getY() + t * (p2.getY() - p1.getY()));
    }

    private static void sample(Path2D path, double t, List<Rectangle2D> out) {
        java.awt.geom.PathIterator it = path.getPathIterator(null, 1.0);
        double[] c = new double[6];
        double px = 0, py = 0;
        while (!it.isDone()) {
            int type = it.currentSegment(c);
            if (type == java.awt.geom.PathIterator.SEG_LINETO) {
                double l = Math.hypot(c[0] - px, c[1] - py);
                int n = (int) Math.max(1, l / Math.max(2, t));
                for (int i = 0; i <= n; i++) {
                    double x = px + (c[0] - px) * i / n, y = py + (c[1] - py) * i / n;
                    out.add(new Rectangle2D.Double(x - t / 2, y - t / 2, t, t));
                }
            }
            px = c[0];
            py = c[1];
            it.next();
        }
    }

    // ---------------------------------------------------------------- text and legend

    private static void halo(Graphics2D g, String text, double x, double baseline, Font font, Color color) {
        TextLayout layout = new TextLayout(text, font, g.getFontRenderContext());
        Shape outline = layout.getOutline(AffineTransform.getTranslateInstance(x, baseline));
        g.setColor(PAPER);
        g.setStroke(new BasicStroke((float) Math.max(2, font.getSize2D() * 0.28), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(outline);
        g.setColor(color);
        g.fill(outline);
    }

    /** The lines' bullets and names along the foot; answers its height. */
    private static double legend(Graphics2D g, List<MapLine> lines, double pad, int width, int height, boolean measureOnly) {
        double d = Draw.clamp(Math.min(width, height) * 0.045, 9, 34);
        double gap = d * 0.5;
        Font font = Draw.of(Fonts.SEMIBOLD, d * 0.52);
        double x = pad, rows = 1;
        List<double[]> places = new ArrayList<>();
        for (MapLine line : lines) {
            double w = Draw.bulletWidth(g, line.badge(), d) + d * 0.3 + Draw.width(g, font, line.name());
            if (x + w > width - pad && x > pad) {
                x = pad;
                rows++;
            }
            places.add(new double[] {x, rows});
            x += w + gap * 2;
        }
        double h = rows * (d + gap) + pad * 0.6;
        if (measureOnly) return h;
        double top = height - h;
        g.setColor(new Color(0xD0D0D0));
        g.fill(new Rectangle2D.Double(pad, top, width - 2 * pad, 1));
        for (int i = 0; i < lines.size(); i++) {
            MapLine line = lines.get(i);
            double[] pl = places.get(i);
            double middle = top + pad * 0.4 + (pl[1] - 1) * (d + gap) + d / 2 + gap / 2;
            double bw = Draw.bullet(g, line.badge(), line.color(), pl[0], middle, d);
            Draw.textMiddle(g, line.name(), pl[0] + bw + d * 0.3, middle, font, INK);
        }
        return h;
    }

    @SuppressWarnings("unused")
    private static RoundRectangle2D capsule(double cx, double cy, double w, double h) {
        return new RoundRectangle2D.Double(cx - w / 2, cy - h / 2, w, h, h, h);
    }
}
