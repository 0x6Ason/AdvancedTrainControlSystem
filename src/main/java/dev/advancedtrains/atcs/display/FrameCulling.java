package dev.advancedtrains.atcs.display;

import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Display;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.map.MapView;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Sends a display's item frames only to players who can see it. Every map in a frame costs a client
 * a draw each frame, even behind walls and floors; a big station stacks hundreds of them over
 * several levels, which drops frame rates for players without culling mods. Twice a second each
 * display is checked per player: it is sent when it is within reach - a small sign {@code distance}
 * blocks, a bigger one further, ten blocks for each frame along its longer side - and, with line of
 * sight on, when one of up to nine points across it can be seen from the player's eyes; only solid
 * opaque blocks hide it (glass, bars, chains, lamps, slabs and stairs do not). It is hidden again only
 * after it has been out of sight for {@link #LINGER_TICKS} and a fifth beyond its reach, so turning
 * or stepping aside never makes signs blink. A display with the {@code far} option is always sent,
 * for landmarks. Whether a player is sent a frame is read from the server each time ({@code canSee}),
 * so hides left by an earlier copy of the plugin are found and undone.
 *
 * <p>Pictures cost the network far more than frames: sixteen kilobytes a map. A client keeps every
 * map picture it was sent until it changes world, so each player is sent a picture once, and again
 * only when it has changed since; a display coming back into view costs nothing more than its
 * frames. Pictures go out nearest first, at most {@link #PICTURES_PER_CHECK} maps a check, so walking
 * into a station full of signs never floods the connection. Line of sight is worked out again only
 * when the player has moved or turned.
 */
public final class FrameCulling {
    /** Game ticks between checks. */
    static final long PERIOD = 10;
    /** How long a display stays after it was last seen, in game ticks. */
    static final long LINGER_TICKS = 200;
    /** The most map pictures one player is sent in one check; the rest wait for the next. */
    static final int PICTURES_PER_CHECK = 48;
    /** After this many game ticks a picture sent is no longer counted on, should a client have lost it. */
    static final long PICTURE_TRUST_TICKS = 20 * 60 * 10;
    /** How far the eyes may move, in blocks, or turn, in degrees, before line of sight is worked out again. */
    static final double MOVED = 0.35;
    static final double TURNED = 8;

    private final Plugin plugin;
    private final Supplier<Collection<Display>> displays;
    /** The version of a map's picture, changing whenever the picture does; negative while none is drawn. */
    private final java.util.function.IntUnaryOperator revision;
    /** What each player's client holds and where it last looked from. */
    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private long picturesSent;

    /**
     * One player as the culling sees them: the picture versions their client holds by map, the
     * world and entity they were in (a new one starts empty), the eyes line of sight was last
     * worked out from and what it found, and the displays shown at the last check.
     */
    private static final class Viewer {
        final Map<Integer, Integer> pictures = new HashMap<>();
        /** When each picture was last sent or last kept up to date in view, in ticks of this task. */
        final Map<Integer, Long> since = new HashMap<>();

        boolean holds(int map, int version, long now) {
            Long at = since.get(map);
            return Integer.valueOf(version).equals(pictures.get(map)) && at != null && now - at < PICTURE_TRUST_TICKS;
        }

        /** The game kept this picture up to date while the display was in view. */
        void holding(int map, int version, long now) {
            pictures.put(map, version);
            since.put(map, now);
        }
        final Map<String, Boolean> sight = new HashMap<>();
        Set<String> shown = new HashSet<>();
        @Nullable UUID world;
        int entity = -1;
        @Nullable Location eyes;
    }
    private double distance;
    private boolean lineOfSight;
    private boolean enabled;
    /** Frames this copy of the plugin may have hidden from someone. */
    private final Set<BlockPos> managed = new HashSet<>();
    private int culledFrames;
    private final Map<BlockPos, UUID> frameIds = new HashMap<>();
    /** When each player last saw each display, in ticks of this task. */
    private final Map<UUID, Map<String, Long>> lastSeen = new HashMap<>();
    private long now;
    private @Nullable BukkitTask task;

    public FrameCulling(Plugin plugin, Supplier<Collection<Display>> displays, java.util.function.IntUnaryOperator revision) {
        this.plugin = plugin;
        this.displays = displays;
        this.revision = revision;
    }

    /** Whether the eyes moved or turned enough since line of sight was last worked out. */
    static boolean moved(@Nullable Location before, Location now) {
        if (before == null || before.getWorld() != now.getWorld()) {
            return true;
        }
        double yaw = Math.abs(((now.getYaw() - before.getYaw()) % 360 + 540) % 360 - 180);
        return before.distanceSquared(now) > MOVED * MOVED || yaw > TURNED || Math.abs(now.getPitch() - before.getPitch()) > TURNED;
    }

    /** Applies the settings; starts or stops the checks. */
    public void configure(boolean on, double newDistance, boolean newLineOfSight) {
        enabled = on;
        distance = newDistance;
        lineOfSight = newLineOfSight;
        if (enabled && task == null) {
            task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::check, PERIOD, PERIOD);
        } else if (!enabled) {
            close();
        }
    }

    /** How far a display carries: bigger displays are meant to be read from further away. */
    static double reach(Display display, double distance) {
        return Math.max(distance, 10.0 * Math.max(display.columns(), display.rows()));
    }

    /** Whether eyes at (x, y, z) are within reach of a display whose frames are at {@code frames}. */
    static boolean inReach(List<Display.Frame> frames, double x, double y, double z, double reach) {
        for (Display.Frame frame : frames) {
            double dx = frame.at().x() + 0.5 - x, dy = frame.at().y() + 0.5 - y, dz = frame.at().z() + 0.5 - z;
            if (dx * dx + dy * dy + dz * dz <= reach * reach) {
                return true;
            }
        }
        return false;
    }

    void check() {
        now += PERIOD;
        if (Bukkit.getOnlinePlayers().isEmpty()) {
            // Nobody to show or hide anything for; what is managed is looked at again with the first player.
            viewers.clear();
            lastSeen.clear();
            return;
        }
        Set<BlockPos> current = new HashSet<>();
        List<Display> withFrames = new ArrayList<>();
        for (Display display : displays.get()) {
            if (!display.frames().isEmpty()) {
                withFrames.add(display);
                display.frames().forEach(frame -> current.add(frame.at()));
            }
        }
        Map<BlockPos, ItemFrame> entities = new HashMap<>();
        for (BlockPos at : current) {
            ItemFrame entity = frame(at);
            if (entity != null) {
                entities.put(at, entity);
            }
        }
        // Frames of a display taken down are seen by everyone again.
        for (BlockPos at : new ArrayList<>(managed)) {
            if (current.contains(at)) {
                continue;
            }
            ItemFrame entity = frame(at);
            if (entity != null) {
                Bukkit.getOnlinePlayers().forEach(player -> player.showEntity(plugin, entity));
                managed.remove(at);
            } else if (loaded(at)) {
                managed.remove(at);
            }
        }
        managed.addAll(entities.keySet());
        Set<ItemFrame> stale = new HashSet<>();
        Set<UUID> online = new HashSet<>();
        int culled = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            online.add(player.getUniqueId());
            Location eye = player.getEyeLocation();
            String world = eye.getWorld().getName();
            Map<String, Long> seenAt = lastSeen.computeIfAbsent(player.getUniqueId(), id -> new HashMap<>());
            Viewer viewer = viewers.computeIfAbsent(player.getUniqueId(), id -> new Viewer());
            // A new world or a respawn: the client starts with no pictures.
            if (!eye.getWorld().getUID().equals(viewer.world) || player.getEntityId() != viewer.entity) {
                viewer.pictures.clear();
                viewer.since.clear();
                viewer.sight.clear();
                viewer.shown = new HashSet<>();
                viewer.world = eye.getWorld().getUID();
                viewer.entity = player.getEntityId();
                viewer.eyes = null;
            }
            boolean look = moved(viewer.eyes, eye);
            if (look) {
                viewer.eyes = eye.clone();
            }
            Set<String> shownNow = new HashSet<>();
            List<Display> wanting = new ArrayList<>();
            for (Display display : withFrames) {
                if (!display.frames().get(0).at().world().equals(world)) {
                    continue;
                }
                ItemFrame first = entities.get(display.frames().get(0).at());
                boolean shown = first != null && player.canSee(first);
                double reach = reach(display, distance) * (shown ? 1.2 : 1.0);
                boolean show;
                if (display.option("far")) {
                    show = true;
                } else if (!inReach(display.frames(), eye.getX(), eye.getY(), eye.getZ(), reach)) {
                    show = false;
                } else if (!lineOfSight || sees(viewer, look, eye, display)) {
                    seenAt.put(display.id(), now);
                    show = true;
                } else {
                    // Out of sight for a moment: kept a while, so a step aside or a turn never makes it blink.
                    Long last = seenAt.get(display.id());
                    show = shown && last != null && now - last < LINGER_TICKS;
                }
                for (Display.Frame frame : display.frames()) {
                    ItemFrame entity = entities.get(frame.at());
                    if (entity == null) {
                        continue;
                    }
                    // What the player is sent (canSee) is the truth, not a list kept here: a hide this copy
                    // of the plugin does not know of is still found and undone.
                    boolean sees = player.canSee(entity);
                    if (show && !sees) {
                        player.showEntity(plugin, entity);
                        if (!player.canSee(entity)) {
                            stale.add(entity);
                        }
                    } else if (!show && sees) {
                        player.hideEntity(plugin, entity);
                    }
                    if (!show) {
                        culled++;
                    }
                }
                if (show) {
                    shownNow.add(display.id());
                    // Shown since the last check as well: the game has kept its pictures up to date.
                    if (viewer.shown.contains(display.id())) {
                        for (Display.Frame frame : display.frames()) {
                            int version = revision.applyAsInt(frame.map());
                            if (version >= 0 && entities.containsKey(frame.at())) {
                                viewer.holding(frame.map(), version, now);
                            }
                        }
                    }
                    if (lacks(viewer, display, entities)) {
                        wanting.add(display);
                    }
                }
            }
            viewer.shown = shownNow;
            send(player, viewer, wanting, entities, eye);
        }
        // Still hidden after being shown: hidden by an earlier copy of the plugin, before a reload, which
        // only that copy could show again. Turning the frame's default visibility off and back on clears
        // every player's hides of it; players who should not see it lose it again on the next check.
        for (ItemFrame entity : stale) {
            entity.setVisibleByDefault(false);
            entity.setVisibleByDefault(true);
        }
        culledFrames = culled;
        lastSeen.keySet().retainAll(online);
        viewers.keySet().retainAll(online);
        frameIds.keySet().retainAll(current);
    }

    /** Whether the player's client lacks the current picture of one of the display's maps. */
    private boolean lacks(Viewer viewer, Display display, Map<BlockPos, ItemFrame> entities) {
        for (Display.Frame frame : display.frames()) {
            int version = revision.applyAsInt(frame.map());
            if (version >= 0 && entities.containsKey(frame.at()) && !viewer.holds(frame.map(), version, now)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Sends the pictures a player's client lacks, nearest display first and at most
     * {@link #PICTURES_PER_CHECK} maps; the game sends a map's picture only when it changes, so a
     * client that never got one (after a reload, or a frame hidden while it was drawn) would show
     * an empty frame until the next change.
     */
    private void send(Player player, Viewer viewer, List<Display> wanting, Map<BlockPos, ItemFrame> entities, Location eye) {
        wanting.sort(java.util.Comparator.comparingDouble(display -> {
            BlockPos at = display.frames().get(0).at();
            double dx = at.x() + 0.5 - eye.getX(), dy = at.y() + 0.5 - eye.getY(), dz = at.z() + 0.5 - eye.getZ();
            return dx * dx + dy * dy + dz * dz;
        }));
        int budget = PICTURES_PER_CHECK;
        for (Display display : wanting) {
            for (Display.Frame frame : display.frames()) {
                if (budget <= 0) {
                    return;
                }
                int version = revision.applyAsInt(frame.map());
                if (version < 0 || !entities.containsKey(frame.at()) || viewer.holds(frame.map(), version, now)) {
                    continue;
                }
                @SuppressWarnings("deprecation")
                MapView view = Bukkit.getMap(frame.map());
                if (view != null) {
                    player.sendMap(view);
                    picturesSent++;
                    budget--;
                }
                viewer.pictures.put(frame.map(), version);
                viewer.since.put(frame.map(), now);
            }
        }
    }

    /** Line of sight to the display, worked out again only when the eyes moved or turned since. */
    private boolean sees(Viewer viewer, boolean look, Location eye, Display display) {
        Boolean known = viewer.sight.get(display.id());
        if (!look && known != null) {
            return known;
        }
        boolean seen = seen(eye, display);
        viewer.sight.put(display.id(), seen);
        return seen;
    }

    /** How many map pictures culling has sent since it started, for the status line. */
    public long picturesSent() {
        return picturesSent;
    }

    /** Whether any of a few points across the display (corners and middle) can be seen from the eyes. */
    private boolean seen(Location eye, Display display) {
        List<Display.Frame> frames = display.frames();
        List<Display.Frame> samples = new ArrayList<>();
        int n = Math.min(9, frames.size());
        for (int i = 0; i < n; i++) {
            samples.add(frames.get(n == 1 ? 0 : (int) Math.round(i * (frames.size() - 1) / (double) (n - 1))));
        }
        for (Display.Frame frame : samples) {
            ItemFrame entity = frame(frame.at());
            BlockFace facing = entity == null ? BlockFace.SELF : entity.getFacing();
            Vector target = new Vector(frame.at().x() + 0.5 + facing.getModX() * 0.45, frame.at().y() + 0.5 + facing.getModY() * 0.45,
                    frame.at().z() + 0.5 + facing.getModZ() * 0.45);
            Vector from = eye.toVector();
            Vector along = target.clone().subtract(from);
            double length = along.length();
            if (length < 1.5) {
                return true;
            }
            // Frames face the viewer: one seen from behind its wall is not seen.
            if (facing != BlockFace.SELF && along.getX() * facing.getModX() + along.getY() * facing.getModY() + along.getZ() * facing.getModZ() > 0) {
                continue;
            }
            if (clear(eye.getWorld(), from, along.normalize(), length - 0.4)) {
                return true;
            }
        }
        return false;
    }

    /** Whether nothing that hides what is behind it - a solid opaque block - lies on the ray. */
    private static boolean clear(World world, Vector from, Vector direction, double length) {
        if (length <= 0) {
            return true;
        }
        org.bukkit.util.BlockIterator blocks = new org.bukkit.util.BlockIterator(world, from, direction, 0, (int) Math.ceil(length));
        while (blocks.hasNext()) {
            org.bukkit.block.Block block = blocks.next();
            Vector centre = new Vector(block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5);
            if (centre.distance(from) > length) {
                break;
            }
            if (block.getType().isOccluding()) {
                return false;
            }
        }
        return true;
    }

    /** Shows every frame again and stops; on disable or when culling is turned off. */
    public void close() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (BlockPos at : managed) {
            ItemFrame entity = frame(at);
            if (entity != null) {
                Bukkit.getOnlinePlayers().forEach(player -> player.showEntity(plugin, entity));
            }
        }
        managed.clear();
        viewers.clear();
        culledFrames = 0;
    }

    /** How many frames are not sent to players now, for the status line. */
    public int hiddenCount() {
        return culledFrames;
    }

    private static boolean loaded(BlockPos at) {
        World world = Bukkit.getWorld(at.world());
        return world != null && world.isChunkLoaded(at.x() >> 4, at.z() >> 4);
    }

    private @Nullable ItemFrame frame(BlockPos at) {
        UUID id = frameIds.get(at);
        if (id != null && Bukkit.getEntity(id) instanceof ItemFrame frame && frame.isValid()) {
            return frame;
        }
        World world = Bukkit.getWorld(at.world());
        if (world == null || !world.isChunkLoaded(at.x() >> 4, at.z() >> 4)) {
            return null;
        }
        BoundingBox block = new BoundingBox(at.x(), at.y(), at.z(), at.x() + 1, at.y() + 1, at.z() + 1);
        for (Entity entity : world.getNearbyEntities(block, candidate -> candidate instanceof ItemFrame)) {
            Location in = entity.getLocation();
            if (in.getBlockX() == at.x() && in.getBlockY() == at.y() && in.getBlockZ() == at.z()) {
                frameIds.put(at, entity.getUniqueId());
                return (ItemFrame) entity;
            }
        }
        return null;
    }
}
