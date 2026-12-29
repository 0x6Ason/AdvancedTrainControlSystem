package dev.advancedtrains.atcs.board;

import dev.advancedtrains.atcs.config.Messages;
import dev.advancedtrains.atcs.network.Board;
import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.operation.Departures;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Writes departures onto board signs. A sign is only touched when its text changes, its chunk is
 * loaded and somebody is near enough to read it; signs are never loaded or created by ATCS.
 */
public final class BoardService {
    /** Clients draw the text of signs up to 64 blocks away; the rest is for somebody on their way there. */
    private static final double READABLE = 96;
    private final Logger logger;
    private final Map<BlockPos, List<Component>> written = new HashMap<>();
    private final Set<BlockPos> warned = new HashSet<>();

    public BoardService(Logger logger) {
        this.logger = logger;
    }

    /**
     * @param stations   the stations whose boards are written this time
     * @param departures departures for a board, soonest first
     */
    public void update(Network network, Messages messages, Predicate<String> stations,
                       BiFunction<Board, Integer, List<Departures.Departure>> departures) {
        for (Board board : network.boards().values()) {
            if (!stations.test(board.stationId()) || network.station(board.stationId()).isEmpty()
                    || board.allSigns().stream().noneMatch(BoardService::readable)) {
                continue;
            }
            List<Departures.Departure> upcoming = departures.apply(board, board.lines());
            Map<Integer, List<Component>> rendered = new HashMap<>();
            for (int index = 0; index < board.signs().size(); index++) {
                BlockPos position = board.signs().get(index);
                if (network.platformAt(position).isPresent()) {
                    continue;
                }
                write(position, line(rendered, upcoming, index, network, messages));
            }
            for (Map.Entry<BlockPos, Integer> mirror : board.mirrors().entrySet()) {
                if (network.platformAt(mirror.getKey()).isPresent()) {
                    continue;
                }
                write(mirror.getKey(), line(rendered, upcoming, mirror.getValue() - 1, network, messages));
            }
        }
    }

    /** The four lines for the n-th departure (0-based), rendered once per update. */
    private static List<Component> line(Map<Integer, List<Component>> rendered, List<Departures.Departure> upcoming, int index,
                                        Network network, Messages messages) {
        return rendered.computeIfAbsent(index, i -> i < upcoming.size()
                ? BoardRenderer.departure(upcoming.get(i), network, messages)
                : BoardRenderer.empty(messages));
    }

    /** Whether the sign's chunk is loaded and a player is near enough to read it. */
    private static boolean readable(BlockPos position) {
        World world = Bukkit.getWorld(position.world());
        if (world == null || !world.isChunkLoaded(position.chunkX(), position.chunkZ())) {
            return false;
        }
        for (Player player : world.getPlayers()) {
            Location at = player.getLocation();
            if (position.distanceSquared(at.getX(), at.getY(), at.getZ()) <= READABLE * READABLE) {
                return true;
            }
        }
        return false;
    }

    /** Forgets what was written so every sign is rewritten on the next update. */
    public void invalidate() {
        written.clear();
        warned.clear();
    }

    private void write(BlockPos position, List<Component> lines) {
        if (lines.equals(written.get(position))) {
            return;
        }
        if (!readable(position)) {
            return;
        }
        World world = Objects.requireNonNull(Bukkit.getWorld(position.world()));
        Block block = world.getBlockAt(position.x(), position.y(), position.z());
        // Without a copy of the block entity: making and applying one costs far more than the text itself.
        if (!(block.getState(false) instanceof Sign sign)) {
            if (warned.add(position)) {
                logger.warning("Departure board sign at " + position + " is missing; edit network.yml or /atcs board");
            }
            return;
        }
        // Both sides, so free-standing signs read the same from either direction.
        for (Side side : Side.values()) {
            SignSide signSide = sign.getSide(side);
            for (int index = 0; index < 4; index++) {
                signSide.line(index, lines.get(index));
            }
        }
        sign.setWaxed(true);
        sign.update(false, false);
        written.put(position, lines);
        warned.remove(position);
    }
}
