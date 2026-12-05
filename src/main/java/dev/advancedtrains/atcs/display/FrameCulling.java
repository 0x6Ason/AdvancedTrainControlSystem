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
import java.util.function.IntPredicate;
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
 * for landmarks. Only changes go to the client, but a display coming into view is sent with its
 * pictures. Whether a player is sent a frame is read from the server each time ({@code canSee}), so
 * hides left by an earlier copy of the plugin are found and undone.
 */
public final class FrameCulling {
    /** Game ticks between checks. */
    static final long PERIOD = 10;
    /** How long a display stays after it was last seen, in game ticks. */
    static final long LINGER_TICKS = 200;

    private final Plugin plugin;
    private final Supplier<Collection<Display>> displays;
    /** Whether a map has its picture drawn, so it is worth sending. */
    private final IntPredicate drawn;
    /** The displays each player has been sent the pictures of since they last came into view. */
    private final Map<UUID, Set<String>> delivered = new HashMap<>();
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

    public FrameCulling(Plugin plugin, Supplier<Collection<Display>> displays, IntPredicate drawn) {
        this.plugin = plugin;
        this.displays = displays;
        this.drawn = drawn;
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
            Set<String> sent = delivered.computeIfAbsent(player.getUniqueId(), id -> new HashSet<>());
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
                } else if (!lineOfSight || seen(eye, display)) {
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
                if (!show) {
                    sent.remove(display.id());
                } else if (!sent.contains(display.id()) && pictures(player, display, entities)) {
                    sent.add(display.id());
                }
            }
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
        delivered.keySet().retainAll(online);
        frameIds.keySet().retainAll(current);
    }

    /**
     * Sends a display's pictures to a player as it comes into view. The game sends a map's picture only
     * when it changes, and a client that lost it (or never got it, after a reload or a frame shown again)
     * shows an empty frame until the next change. False while a picture is not drawn yet.
     */
    private boolean pictures(Player player, Display display, Map<BlockPos, ItemFrame> entities) {
        for (Display.Frame frame : display.frames()) {
            if (!drawn.test(frame.map())) {
                return false;
            }
        }
        for (Display.Frame frame : display.frames()) {
            if (!entities.containsKey(frame.at())) {
                continue;
            }
            @SuppressWarnings("deprecation")
            MapView view = Bukkit.getMap(frame.map());
            if (view != null) {
                player.sendMap(view);
            }
        }
        return true;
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
        delivered.clear();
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
