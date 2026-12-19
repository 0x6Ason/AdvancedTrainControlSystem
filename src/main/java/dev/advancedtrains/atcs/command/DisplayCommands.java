package dev.advancedtrains.atcs.command;

import dev.advancedtrains.atcs.display.DisplayService;
import dev.advancedtrains.atcs.network.BlockPos;
import dev.advancedtrains.atcs.network.Box;
import dev.advancedtrains.atcs.network.Display;
import dev.advancedtrains.atcs.network.Line;
import dev.advancedtrains.atcs.network.Network;
import dev.advancedtrains.atcs.network.Service;
import dev.advancedtrains.atcs.network.ServiceKey;
import dev.advancedtrains.atcs.network.Station;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static dev.advancedtrains.atcs.command.Node.group;
import static dev.advancedtrains.atcs.command.Node.leaf;
import static dev.advancedtrains.atcs.command.Support.MANAGE;
import static dev.advancedtrains.atcs.command.Support.USE;

/** {@code /atcs display ...}, {@code /atcs wand} and {@code /atcs map}. */
final class DisplayCommands {
    private DisplayCommands() {
    }

    /** The frames named on the command line with {@code box=world,x1,y1,z1,x2,y2,z2}, for the console. */
    private static final ThreadLocal<Box> BOX = new ThreadLocal<>();
    /** The word {@code far}: the display is always sent to players, however far (landmarks). */
    private static final ThreadLocal<Boolean> FAR = new ThreadLocal<>();

    /**
     * Lets a frame command name its frames with a {@code box=world,x1,y1,z1,x2,y2,z2} word instead
     * of a wand selection, so it can be run from the console or a script.
     */
    private static Node.Action boxed(Node.Action action) {
        return context -> {
            List<String> kept = new ArrayList<>();
            Box box = null;
            boolean far = false;
            for (String word : context.args()) {
                if (word.equalsIgnoreCase("far")) {
                    far = true;
                } else if (word.toLowerCase(Locale.ROOT).startsWith("box=")) {
                    try {
                        box = Box.parse(word.substring(4));
                    } catch (IllegalArgumentException exception) {
                        throw new CommandError(exception.getMessage());
                    }
                } else {
                    kept.add(word);
                }
            }
            BOX.set(box);
            FAR.set(far);
            try {
                action.run(new CommandContext(context.sender(), context.path(), kept.toArray(String[]::new)));
            } finally {
                BOX.remove();
                FAR.remove();
            }
        };
    }

    static Node wand(Support support) {
        return leaf("wand", MANAGE, "[pos1|pos2|clear|info]",
                "Get the selection wand: left click and right click two corners, then place displays or footprints",
                context -> wand(support, context),
                (context, index) -> index == 0 ? List.of("pos1", "pos2", "clear", "info") : List.of());
    }

    static Node map(Support support) {
        return leaf("map", USE, "", "Get a hand-held map of the railway that shows where you are",
                context -> handheld(support, context));
    }

    static Node build(Support support) {
        Node.Completer stationThenPlatforms = (context, index) -> index == 0 ? support.stationIds()
                : support.platformIds(context.argOr(0, ""));
        Node.Completer displays = (context, index) -> index == 0 ? List.copyOf(support.network().displays().keySet()) : List.of();
        return group("display", MANAGE, "Pictures in item frames and hologram boards, placed with the wand",
                leaf("roadmap", MANAGE, "<line[/service]> <station> [platform] [left|right] [strip|rows|column]",
                        "Fill the selected item frames with the line's diagram and 'you are here'; left or right is the way trains leave",
                        boxed(context -> roadmap(support, context)), (context, index) -> switch (index) {
                            case 0 -> {
                                List<String> keys = new ArrayList<>(support.lineIds());
                                keys.addAll(support.serviceKeys());
                                yield keys;
                            }
                            case 1 -> support.stationIds();
                            default -> {
                                List<String> words = new ArrayList<>(support.platformIds(context.argOr(1, "")));
                                words.addAll(List.of("left", "right", "strip", "rows", "column"));
                                yield words;
                            }
                        }),
                leaf("logo", MANAGE, "<station> [new-york|hong-kong] [note...]",
                        "Fill the selected item frames with the station's name sign; text after it goes on a smaller line under the name",
                        boxed(context -> logo(support, context)), (context, index) -> switch (index) {
                            case 0 -> support.stationIds();
                            case 1 -> List.of("new-york", "hong-kong");
                            default -> List.of();
                        }),
                leaf("board", MANAGE, "<station> [platform...] [countdown]",
                        "Fill the selected item frames with a departure board picture that keeps updating; countdown draws it as a platform countdown clock (the next trains, where they go, minutes to come)",
                        boxed(context -> board(support, context)), stationThenPlatforms),
                leaf("map", MANAGE, "[station]", "Fill the selected item frames with the network map, marking the station",
                        boxed(context -> networkMap(support, context)), (context, index) -> index == 0 ? support.stationIds() : List.of()),
                leaf("status", MANAGE, "", "Fill the selected item frames with a service status panel of every line",
                        boxed(context -> status(support, context))),
                leaf("sign", MANAGE, "<station> [platform...] [pair|lines|exit|text] [left|right|up|down|up-left|up-right|down-left|down-right] [words...]",
                        "Fill the selected item frames with a New York style wayfinding sign: platforms with the lines that stop and where they go, two platforms each way (pair), the station's lines and transfers, an exit, or your own words ({line} for a bullet, | for a smaller second line)",
                        boxed(context -> sign(support, context)), (context, index) -> {
                            if (index == 0) {
                                return support.stationIds();
                            }
                            List<String> words = new ArrayList<>(support.platformIds(context.argOr(0, "")));
                            words.addAll(List.of("lines", "pair", "exit", "text", "left", "right", "up", "down", "up-left", "up-right", "down-left", "down-right"));
                            return words;
                        }),
                leaf("hologram", MANAGE, "<station> [platform...]",
                        "Put a floating departure board at the selection's centre, or where you look",
                        context -> hologram(support, context), stationThenPlatforms),
                leaf("face", MANAGE, "<display>", "Turn a hologram board to face you, and keep it so",
                        context -> face(support, context), displays),
                leaf("export", MANAGE, "<display>", "Save what a display shows as a picture in the plugin's exports folder",
                        context -> export(support, context), displays),
                leaf("list", MANAGE, "", "List displays", context -> list(support, context)),
                leaf("remove", MANAGE, "<display>", "Take a display down: empty its frames or remove its hologram",
                        context -> remove(support, context), displays),
                leaf("redraw", MANAGE, "", "Draw every display again, for example after changing a logo file",
                        context -> {
                            support.displays().redrawAll();
                            Chat.success(context.sender(), "Displays are drawn again on the next refresh");
                        }));
    }

    // ---------------------------------------------------------------- wand

    private static void wand(Support support, CommandContext context) throws CommandError {
        Player player = context.player();
        String mode = context.argOr(0, "").toLowerCase(Locale.ROOT);
        switch (mode) {
            case "" -> {
                player.getInventory().addItem(support.selections().wand()).forEach((slot, left) ->
                        player.getWorld().dropItem(player.getLocation(), left));
                Chat.success(player, "You have the ATCS wand. Left click the first corner, right click the second"
                        + (support.selections().worldEditActive() ? "; a WorldEdit selection is used when you have one" : "")
                        + ". Then /atcs display ..., /atcs station footprint or /atcs station bindall.");
            }
            case "pos1", "pos2" -> {
                Location at = player.getLocation();
                BlockPos position = new BlockPos(at.getWorld().getName(), at.getBlockX(), at.getBlockY(), at.getBlockZ());
                support.selections().setCorner(player, mode.equals("pos1") ? 1 : 2, position);
                Chat.success(player, (mode.equals("pos1") ? "First" : "Second") + " corner set to where you stand, "
                        + position.coordinates() + describeSelection(support, player));
            }
            case "clear" -> {
                support.selections().clear(player);
                Chat.success(player, "Wand selection cleared");
            }
            case "info" -> {
                Optional<Box> selection = support.selections().selection(player);
                if (selection.isEmpty()) {
                    Chat.info(player, "No selection. Click two corners with the wand, or use /atcs wand pos1 and pos2.");
                } else {
                    Chat.info(player, "Selection from " + support.selections().source(player) + ": " + selection.get().describe());
                }
            }
            default -> throw new CommandError("Use /atcs wand, or /atcs wand pos1|pos2|clear|info");
        }
    }

    private static String describeSelection(Support support, Player player) {
        return support.selections().wandSelection(player).map(box -> " (" + box.volume() + " blocks selected)").orElse("");
    }

    static Box selection(Support support, Player player) throws CommandError {
        return support.selections().selection(player).orElseThrow(() -> new CommandError(
                "Select the area first: /atcs wand, then left click and right click two corners"
                        + (support.selections().worldEditActive() ? " (or make a WorldEdit selection)" : "")));
    }

    // ---------------------------------------------------------------- frames

    private static void roadmap(Support support, CommandContext context) throws CommandError {
        Network network = support.network();
        String target = context.arg(0);
        Service service;
        if (target.contains("/")) {
            service = support.service(target);
        } else {
            Line line = support.line(target);
            service = line.services().values().stream().max((a, b) -> Integer.compare(a.size(), b.size()))
                    .orElseThrow(() -> new CommandError("Line " + line.name() + " has no services yet"));
        }
        Station station = support.station(context.arg(1));
        if (!service.callsAt(station.id())) {
            throw new CommandError(service.key() + " does not call at " + station.name());
        }
        // After the station, in any order: a platform, the way trains leave, the shape.
        List<String> platforms = new ArrayList<>();
        List<String> options = new ArrayList<>();
        for (int index = 2; index < context.size(); index++) {
            String word = context.arg(index).toLowerCase(Locale.ROOT);
            switch (word) {
                case "left", "right" -> {
                    options.removeIf(option -> option.equals("left") || option.equals("right"));
                    options.add(word);
                }
                case "strip", "rows", "column", "auto" -> {
                    options.removeIf(option -> option.equals("strip") || option.equals("rows") || option.equals("column"));
                    if (!word.equals("auto")) {
                        options.add(word);
                    }
                }
                default -> {
                    String platform = Support.id("platform", word);
                    if (!station.platforms().containsKey(platform)) {
                        throw new CommandError("'" + context.arg(index) + "' is not a platform of " + station.name()
                                + ", left or right, or strip, rows or column");
                    }
                    platforms.clear();
                    platforms.add(platform);
                }
            }
        }
        Line line = network.line(service.key().lineId()).orElseThrow();
        String label = line.shortName() + " " + service.name() + " roadmap";
        fill(support, context, Display.Kind.ROADMAP, station.id(), platforms, service.key(), label,
                "Roadmap of " + service.key() + " at " + station.name()
                        + (options.contains("left") ? ", trains leaving to the left" : ""), options, null);
    }

    private static void logo(Support support, CommandContext context) throws CommandError {
        Station station = support.station(context.arg(0));
        List<String> options = new ArrayList<>();
        int noteFrom = 1;
        if (context.size() > 1) {
            String style = context.arg(1).toLowerCase(Locale.ROOT);
            switch (style) {
                case "new-york", "newyork", "nyc", "mta" -> {
                    options.add("new-york");
                    noteFrom = 2;
                }
                case "hong-kong", "hongkong", "hk", "mtr" -> {
                    options.add("hong-kong");
                    noteFrom = 2;
                }
                default -> {
                    // No style: everything after the station is the note.
                }
            }
        }
        String note = context.size() > noteFrom ? context.restOr(noteFrom, "") : null;
        fill(support, context, Display.Kind.LOGO, station.id(), List.of(), null, station.name() + " sign",
                "Station sign of " + station.name(), options, note);
    }

    private static void board(Support support, CommandContext context) throws CommandError {
        Station station = support.station(context.arg(0));
        boolean countdown = false;
        List<String> platforms = new ArrayList<>();
        for (int index = 1; index < context.size(); index++) {
            if (context.arg(index).equalsIgnoreCase("countdown")) {
                countdown = true;
                continue;
            }
            String platform = Support.id("platform", context.arg(index));
            if (!station.platforms().containsKey(platform)) {
                throw new CommandError("Unknown platform '" + platform + "' at " + station.name());
            }
            platforms.add(platform);
        }
        fill(support, context, Display.Kind.BOARD, station.id(), platforms, null, station.name() + (countdown ? " countdown" : " departures"),
                (countdown ? "Countdown clock of " : "Departure board of ") + station.name()
                        + (platforms.isEmpty() ? "" : " platform " + String.join(", ", platforms)),
                countdown ? List.of("countdown") : List.of(), null);
    }

    private static void networkMap(Support support, CommandContext context) throws CommandError {
        Station station = context.size() > 0 ? support.station(context.arg(0)) : null;
        fill(support, context, Display.Kind.MAP, station == null ? null : station.id(), List.of(), null, "Railway map",
                "Network map" + (station == null ? "" : " marking " + station.name()), List.of(), null);
    }

    private static void status(Support support, CommandContext context) throws CommandError {
        fill(support, context, Display.Kind.STATUS, null, List.of(), null, "Service status", "Service status panel", List.of(), null);
    }

    private static final List<String> ARROWS = List.of("left", "right", "up", "down", "up-left", "up-right", "down-left", "down-right");

    /**
     * {@code sign <station> [platform...] [lines|exit|text] [arrow] [words...]}: platforms and the
     * mode and arrow words may come in any order; everything from the first other word on is the
     * sign's own text.
     */
    private static void sign(Support support, CommandContext context) throws CommandError {
        Station station = support.station(context.arg(0));
        List<String> platforms = new ArrayList<>();
        List<String> options = new ArrayList<>();
        String mode = null;
        int index = 1;
        for (; index < context.size(); index++) {
            String word = context.arg(index).toLowerCase(Locale.ROOT);
            // Only a word that could be a platform id is looked up as one: "{7}" starts the sign's words.
            String platform = word.matches("[a-z0-9_-]{1,32}") ? Support.id("platform", word) : null;
            if (platform != null && station.platforms().containsKey(platform) && mode == null) {
                platforms.add(platform);
            } else if (List.of("lines", "exit", "text", "platform", "pair").contains(word) && mode == null) {
                mode = word;
            } else if (ARROWS.contains(word) || (word.startsWith("arrow-") && ARROWS.contains(word.substring(6)))) {
                options.removeIf(option -> option.startsWith("arrow-"));
                options.add(word.startsWith("arrow-") ? word : "arrow-" + word);
            } else {
                break;
            }
        }
        String words = context.size() > index ? context.restOr(index, "") : null;
        if (mode == null) {
            mode = words != null ? "text" : platforms.isEmpty() ? "lines" : "platform";
        }
        if (mode.equals("pair") && platforms.size() != 2) {
            throw new CommandError("A pair sign names two platforms, the left one first: /atcs display sign "
                    + station.id() + " 14 13 pair");
        }
        if (mode.equals("platform") && platforms.isEmpty()) {
            throw new CommandError("Name the platforms the sign points to, for example /atcs display sign "
                    + station.id() + " 1 2 left");
        }
        options.add(mode);
        String what = switch (mode) {
            case "lines" -> "Lines and transfers panel of " + station.name();
            case "exit" -> "Exit sign at " + station.name();
            case "text" -> "Sign '" + words + "' at " + station.name();
            case "pair" -> "Pair sign of " + station.name() + " " + String.join(" and ", platforms);
            default -> "Platform sign of " + station.name() + " " + String.join(", ", platforms);
        };
        fill(support, context, Display.Kind.SIGN, station.id(), mode.equals("platform") || mode.equals("pair") ? platforms : List.of(), null,
                station.name() + " sign", what, options, words);
    }

    private static List<String> platforms(Station station, CommandContext context, int from) throws CommandError {
        List<String> platforms = new ArrayList<>();
        for (int index = from; index < context.size(); index++) {
            String platform = Support.id("platform", context.arg(index));
            if (!station.platforms().containsKey(platform)) {
                throw new CommandError("Unknown platform '" + platform + "' at " + station.name());
            }
            platforms.add(platform);
        }
        return platforms;
    }

    private static void fill(Support support, CommandContext context, Display.Kind kind, @Nullable String stationId,
                             List<String> platforms, @Nullable ServiceKey service, String label, String what,
                             List<String> options, @Nullable String note) throws CommandError {
        Box given = BOX.get();
        org.bukkit.World world;
        Box selection;
        if (given != null) {
            world = org.bukkit.Bukkit.getWorld(given.world());
            if (world == null) {
                throw new CommandError("No world named '" + given.world() + "'");
            }
            selection = given;
        } else {
            Player player = context.player();
            selection = selection(support, player);
            world = player.getWorld();
        }
        Network network = support.network();
        if (!support.store.writable()) {
            throw new CommandError("network.yml has errors; fix them and /atcs reload before adding displays");
        }
        DisplayService.FrameGrid grid;
        try {
            grid = support.displays().frames(world, selection, network);
        } catch (DisplayService.DisplayException exception) {
            throw new CommandError(exception.getMessage());
        }
        String id = freeId(network, (stationId == null ? "" : stationId + "-") + kind.key());
        if (Boolean.TRUE.equals(FAR.get()) && !options.contains("far")) {
            options = new ArrayList<>(options);
            options.add("far");
        }
        Display display = support.displays().createFrames(id, kind, stationId, platforms, service, grid, label, options, note);
        support.edit(current -> current.toBuilder().display(display).build());
        Chat.success(context.sender(), what + " is now display " + id + " on " + grid.columns() + " x " + grid.rows()
                + " frames. /atcs display remove " + id + " takes it down.");
    }

    // ---------------------------------------------------------------- hologram

    private static void hologram(Support support, CommandContext context) throws CommandError {
        Player player = context.player();
        Station station = support.station(context.arg(0));
        List<String> platforms = platforms(station, context, 1);
        if (!support.store.writable()) {
            throw new CommandError("network.yml has errors; fix them and /atcs reload before adding displays");
        }
        Location at;
        Optional<Box> selection = support.selections().selection(player);
        if (selection.isPresent() && selection.get().world().equals(player.getWorld().getName())) {
            Box box = selection.get();
            at = new Location(player.getWorld(), box.centreX(), box.centreY(), box.centreZ());
        } else {
            Block looked = player.getTargetBlockExact(8);
            if (looked != null && !looked.getType().isAir()) {
                at = looked.getLocation().add(0.5, 1.2, 0.5);
            } else {
                at = player.getEyeLocation().add(player.getEyeLocation().getDirection().multiply(2));
            }
        }
        Network network = support.network();
        String id = freeId(network, station.id() + "-hologram");
        Display display = support.displays().createHologram(id, station.id(), platforms, at,
                DisplayService.facing(player.getLocation().getYaw()));
        support.edit(current -> current.toBuilder().display(display).build());
        Chat.success(context.sender(), "Hologram board " + id + " for " + station.name()
                + (platforms.isEmpty() ? "" : " platform " + String.join(", ", platforms)) + " placed at "
                + display.hologram().formatPosition() + ", facing you. /atcs display face " + id
                + " turns it to face you again; /atcs display remove " + id + " takes it down.");
    }

    private static void face(Support support, CommandContext context) throws CommandError {
        Player player = context.player();
        String name = context.arg(0);
        Display display = support.network().display(name.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new CommandError("Unknown display '" + name + "'"));
        if (display.hologram() == null) {
            throw new CommandError("Only a hologram board turns; " + display.id() + " is a picture in item frames");
        }
        float yaw = DisplayService.facing(player.getLocation().getYaw());
        Display turned = display.withHologram(display.hologram().withFacing(yaw));
        support.edit(current -> current.toBuilder().display(turned).build());
        support.displays().face(turned, yaw);
        Chat.success(context.sender(), "Hologram board " + display.id() + " faces you now and stays that way");
    }

    private static void export(Support support, CommandContext context) throws CommandError {
        String name = context.arg(0);
        Display display = support.network().display(name.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new CommandError("Unknown display '" + name + "'"));
        java.awt.image.BufferedImage picture = support.displays().picture(display);
        if (picture == null) {
            throw new CommandError("Display " + display.id() + " has nothing drawn yet; its frames have to be loaded once");
        }
        java.nio.file.Path folder = support.dataFolder().resolve("exports");
        java.nio.file.Path file = folder.resolve(display.id() + ".png");
        try {
            java.nio.file.Files.createDirectories(folder);
            javax.imageio.ImageIO.write(picture, "png", file.toFile());
        } catch (java.io.IOException exception) {
            throw new CommandError("Could not write " + file + ": " + exception.getMessage());
        }
        Chat.success(context.sender(), "Saved " + display.id() + " as " + support.dataFolder().getFileName() + "/exports/" + display.id() + ".png");
    }

    // ---------------------------------------------------------------- hand-held map

    private static void handheld(Support support, CommandContext context) throws CommandError {
        Player player = context.player();
        Network network = support.network();
        if (network.stations().isEmpty()) {
            throw new CommandError("There are no stations to draw yet");
        }
        Display display = support.displays().handheld(network, player.getWorld());
        if (network.display(DisplayService.HANDHELD_ID).map(existing -> !existing.equals(display)).orElse(true)) {
            if (!support.store.writable()) {
                throw new CommandError("network.yml has errors; fix them and /atcs reload first");
            }
            support.edit(current -> current.toBuilder().display(display).build());
        }
        ItemStack item = support.displays().handheldItem(display, "Railway map");
        player.getInventory().addItem(item).forEach((slot, left) -> player.getWorld().dropItem(player.getLocation(), left));
        Chat.success(player, "Here is the railway map; the arrow is you");
    }

    // ---------------------------------------------------------------- list and remove

    private static void list(Support support, CommandContext context) {
        Network network = support.network();
        if (network.displays().isEmpty()) {
            Chat.info(context.sender(), "No displays. Hang item frames, select them with /atcs wand, then /atcs display roadmap, logo, board, map or status; or /atcs display hologram.");
            return;
        }
        context.sender().sendMessage(Chat.header(network.displays().size() + " display(s)"));
        for (Display display : network.displays().values()) {
            List<String> problems = support.displays().check(display);
            Component line = Component.text()
                    .append(Component.text(display.id(), NamedTextColor.WHITE))
                    .append(Component.text(": " + display.describe(network), NamedTextColor.GRAY))
                    .append(problems.isEmpty() ? Component.empty()
                            : Component.text(" - " + String.join("; ", problems), NamedTextColor.RED))
                    .append(Component.text(" "))
                    .append(Chat.run("[remove]", "/atcs display remove " + display.id()))
                    .build();
            context.sender().sendMessage(line);
        }
    }

    private static void remove(Support support, CommandContext context) throws CommandError {
        Network network = support.network();
        String id = context.arg(0).toLowerCase(Locale.ROOT);
        Display display = network.display(id).orElseThrow(() -> new CommandError("Unknown display '" + id + "'. See /atcs display list"));
        List<String> notes = support.displays().remove(display);
        support.edit(current -> current.toBuilder().removeDisplay(display.id()).build());
        Chat.success(context.sender(), "Removed display " + display.id()
                + (notes.isEmpty() ? "" : " (" + String.join("; ", notes) + ")"));
    }

    private static String freeId(Network network, String base) {
        String candidate = base;
        int number = 2;
        while (network.displays().containsKey(candidate)) {
            candidate = base + "-" + number++;
        }
        return candidate;
    }
}
