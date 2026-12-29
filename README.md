# AdvancedTrainControlSystem (ATCS)

[![Build](https://github.com/0x6Ason/AdvancedTrainControlSystem/actions/workflows/build.yml/badge.svg)](https://github.com/0x6Ason/AdvancedTrainControlSystem/actions/workflows/build.yml)
[![Licence: MIT](https://img.shields.io/badge/licence-MIT-blue.svg)](LICENSE)

Passenger information, departure boards, maps and station control for
[TrainCarts](https://github.com/bergerhealer/TrainCarts) railways on Paper servers.

<p align="center">
  <img src="docs/images/displays/sign-10x1.png" alt="A New York style station sign for Main St. with the bullets of lines A and 1" width="640"><br>
  <img src="docs/images/displays/roadmap-6x1.png" alt="Line 1's diagram on a strip of item frames, You are here at Golden Islands St." width="640"><br>
  <img src="docs/images/displays/board-4x2.png" alt="A split-flap departure board at Main St." width="420"><br>
  <em>A station sign, a line diagram and a departure board, drawn by ATCS on item frames.</em>
</p>

TrainCarts drives the trains. ATCS knows your network (stations, platforms, lines and the services
trains run), follows every train through it, and tells passengers where they are.

**For riders**

- A **boss bar** in the line colour: line, service, destination, next stop and an arrival estimate.
- **Arrival titles** with a chime, **next station** and **interchange** announcements, end-of-line
  notices.
- **Departure boards** on signs, **split-flap boards**, **line diagrams** and **station signs** on
  item frames, and floating **hologram boards**, with arrival times learned from your real trains.
- A **website**: a metro-style map of the network, live trains, departures and a realtime trip
  planner with fares.

**For operators**

- **Set-up from what you already have**: stations are drafted from your TrainCarts station signs and
  `Arrived: ...` announcements, and lines and services are suggested from the trips your trains make.
- **Station control where you want it**: `atcs station` signs stop the trains that call and let the
  others run through (an express on a local track), with headways, even spacing, timetables, block
  signals and junction priority; `atcs switch` signs set junctions by service.
- **Fleets** that keep a loop line running with a set number of trains, with service hours.
- **Dispatching**: hold, skip, short-turn or send a train to the depot, by command or from the
  **web editor**; stuck trains are restarted or cleared on their own.
- **BlueMap**, **SignLink** and **PlaceholderAPI** integrations, and a fare system other plugins
  can ask.

ATCS observes TrainCarts and adds information on top; your existing signs keep working exactly as
before. It only drives trains where you put its signs.

<!-- --8<-- [start:install] -->
## Requirements

| | |
|---|---|
| Server | Paper (or a fork) 1.21.4 or newer; built and tested against 1.21.4, 1.21.11 and 26.3 |
| Java | 21 or newer (Paper 26 needs 25) |
| Required | TrainCarts 2.0.0 or newer and BKCommonLib 2.0.1 or newer; tested with 2.0.0/2.0.1 and 2.0.2/2.0.4 |
| Optional | BlueMap 5.x (network map), SignLink (sign variables), WorldEdit 7.3.x (the wand's selection), PlaceholderAPI 2.11.x |

Every build in CI compiles and tests against the oldest and the newest of those, so a new
server or TrainCarts release that breaks something is caught before it reaches you.

## Installing

1. Download `AdvancedTrainControlSystem-<version>.jar` from the
   [releases](https://github.com/0x6Ason/AdvancedTrainControlSystem/releases) and put it in `plugins/`.
2. Restart the server (do not hot-load it with PlugMan).
3. Follow one of the set-up guides below.

**Updating.** Replace the jar, removing the old one (the file name carries the version), and
restart. `config.yml` and `messages.yml` gain any new options with their defaults and comments; the
old files are kept beside them as `.bak`. Trains standing at stations or blocks when the plugin
stops stay where they are and are taken over when it starts again.

<!-- --8<-- [end:install] -->
<!-- --8<-- [start:setup] -->
## Set-up for an existing TrainCarts network

This is the fastest way: ATCS drafts everything from your world, you review it, then apply it.

**1. Stations.** Stand near your railway and run

```
/atcs import scan
```

Only chunks that are already loaded are read (ATCS never loads chunks, so it cannot wake up spawners),
so fly along the network and scan again in other areas; results accumulate. Then

```
/atcs import stations     (look at the draft in chat)
/atcs import write        (write plugins/AdvancedTrainControlSystem/import-proposal.yml)
```

Every TrainCarts `station` sign becomes a platform. Its station name comes from the nearest arrival
announcement (`[+train] announce` with text such as `Arrived: Main St.`) or a station name board (an
ordinary sign ending in `St.`, `Station`, ...). Open the file, fix names and ids, delete anything that
is not a passenger platform, then

```
/atcs import apply
```

**2. Lines and services.** Let your trains run for 10–20 minutes. ATCS records the stations every train
visits and which spawn sign created it. Then

```
/atcs import services     (look at the suggestions in chat)
/atcs import write
```

The proposal now contains suggested lines (`line-1`, `line-2`, ...) with one service per direction,
`Local` and `Express` variants, which service a train becomes after turning around, and the spawn
signs whose trains run each service. Rename the lines and pick colours, then `/atcs import apply`.

From now on every new train is assigned automatically by the spawn sign that created it, and
passengers get information on every journey.

## Set-up by hand

```
/atcs station create main Main St.
/atcs station bind main 1            (look at the TrainCarts station sign of platform 1)
/atcs line create a #E53935 Line A Upperground
/atcs line badge a A
/atcs service create a/north Local
/atcs service stops a/north main:1 nerdy ~golden-beach new-village
/atcs service reverse a/north south
/atcs service continues a/north a/south
/atcs service continues a/south a/north
/atcs service spawn a/north          (look at the spawn sign whose trains run it)
```

Instead of typing stops, ride a train and let ATCS record them:

```
/atcs service record a/north         (while riding)
/atcs service record stop            (at the end of the route)
```

## How it works

**Stations and platforms.** A platform has one or more *triggers*: TrainCarts signs (normally the
`station` sign trains stop at) whose position tells ATCS that a train is at that platform. A train
*arrives* when it enters the trigger's rail and *departs* when it has left it. You can also mark a
platform with an ATCS sign instead of binding one (see below).

**Lines and services.** A line (`a`, "Line A Upperground", red) groups services. A service is one
stopping pattern in one direction (`a/north`: Main St. → Nerdy St. → New Village St.). In stop lists,
`station:platform` plans a platform and `~station` marks a station the service runs through without
stopping. A service can be circular, and can *continue as* another service when its trains turn
around at the end.

**Subways and trains.** A line is a subway unless `/atcs line kind <line> train` makes it a train
line. Both share everything else: several lines on one track, locals and expresses, switches, holds.
Train lines differ in two ways, as a mainline does from a subway:

- Their trains stand longer at stations: `control.train-dwell-seconds` (20) instead of
  `control.dwell-seconds` (10), where the station sign gives no time of its own.
- A stop may name several tracks, `gc:11-18` or `gc:11/12/14`, and each train is given one as it
  sets off for the station: any that is free (no train standing there, none given it or sent
  there), at random as at a real terminus, else the one the fewest other trains stand at or are coming to, taking turns when that is
  a tie, so trains running close together use the tracks alternately. The train keeps it until it
  has called there.
  Its TrainCarts destination becomes that track (with `control.set-destinations`, so TrainCarts'
  `switcher` signs find the way), switch signs can send it by track (`left gc:13`), and boards show
  the track as soon as it is given. A subway's stop can name several tracks too (a terminus filling
  its platforms in turn), but a subway normally keeps to its platforms. Where the choice comes later
  on its trip, or on the next trip of a train waiting at the end of the line, the train is given a
  track ahead of time if one is free, so the boards there have it minutes before.

A station is called the way its platforms are named: a platform with a name of its own
(`/atcs station platform gc 13 Track 13`) is called by it on boards and signs; one known only by
its number, as at a subway station, is called by its lines.

**Which service a train runs**, in this order:

1. an explicit assignment, stored on the train as the TrainCarts tag `atcs:service=line/service` —
   written by an ATCS service sign, a spawn sign listed by a service, or `/atcs train assign`;
2. the first service whose `match` rules fit the train: its TrainCarts destination or route, a tag,
   or its name (useful with TrainCarts path finding);
3. **its route**: once a train with no service has been seen at two stations in an order that only
   one service explains, it gets that service (stored on the train, so it survives restarts). A
   train that later strays onto another line is re-inferred. This is how loop lines work, where the
   same trains run all day and no spawn sign ever creates them;
4. otherwise the train has no service; riders still see station names on arrival.

`/atcs train unassign` takes a train out of service *and* out of automatic assignment (for a
maintenance run, say); `/atcs train auto` puts it back.

**Fleets: trains without spawn signs.** A timed spawn sign would keep adding trains to a loop.
Instead give the service a fleet: stand on the rail where trains should appear, facing the way
they go, and run `/atcs service fleet 5/cw 3 00:35 4m`. ATCS then keeps 3 trains in service,
spawning one (four minecarts) at most every 35 seconds while there are fewer, which also spaces
them out. Trains are counted even in unloaded chunks. `/atcs service fleet 5/cw off` stops it.
`/atcs service hours 5/cw 06:00-23:00` gives the service hours by the server's clock, and
`/atcs service offpeak 5/cw 2 22:00-06:00` fewer trains for part of the day: a train that ends
its trip (or completes a lap) while more are running than the hour asks for is stabled, that is
taken out of the world, with nobody aboard, and the fleet comes back out when the hours do.

**Train names.** With `trains.rename` on (the default), every train ATCS assigns is renamed after
its service, `A-to-main-2` or `5-cw-1` instead of `train17`, spawn-sign trains included. Trains
you named yourself are never renamed. The format is in `config.yml`.

**Chunks and memory.** Set `trains.keep-chunks-loaded: true` and ATCS switches TrainCarts'
keep-chunks-loaded on for every train, so trains keep running with nobody around while each
holds only the chunks around itself. Fleet trains always do this, whatever the setting, so a
fleet never counts a train that froze where nobody was. With
`spawning.keep-spawn-chunks-loaded` (default on) ATCS also holds the chunk of every spawn sign
and fleet spawn point. Together these replace
force-loading the railway: `/forceload remove all` and the trains keep running.

**A lighter railway.** With many trains, two settings save the most time per tick. With
`trains.block-collisions: false` trains on a service stop looking for blocks in the way of every
cart; a train that leaves its rails looks for them again at once, so it lands on the ground. With
`trains.chunk-simulation: redstone` no mobs, crops or random ticks run in the chunks trains keep
loaded where nobody is; near players everything runs as always. On a railway of 40 trains the two,
with the other changes of 0.2.28, took the average tick from 39 to 24 ms.

**Stuck trains.** A train on a service that stands for a minute with nothing to move it (no wait
or launch queued in TrainCarts, no train ahead or switch it waits for), as a plugin reload, a stop
that never launched it or a derailment can leave it, is launched onwards. If it still stands there
a minute later it is taken out of the world, unless someone is aboard, and a fleet sends a new one.
`trains.stuck-trains: restart` only launches such trains, `report` only names them in the console.

**A loop line.** Put an `atcs station` sign at every platform (or bind or import the TrainCarts
`station` signs you have), create the service with `/atcs service stops ...` and
`/atcs service circular <service> true`, and give it a fleet, or put trains on the track however
you like: every train is recognised after its first two stops. Every station of the loop needs a
trigger, because inference follows the stop order exactly. `control.even-spacing: true` keeps the
trains from bunching.

**Following a train.** ATCS searches forward along the service from the last stop reached, so
stations without triggers and trains that were unloaded for part of the trip are handled. Travel and
stop times are learned per service and stop (smoothed, so a train held at a signal does not ruin the
estimate) and drive the boss-bar and board arrival times.

<!-- --8<-- [end:setup] -->
<!-- --8<-- [start:signs] -->
## Signs

ATCS adds nine TrainCarts sign types. Building them needs `atcs.sign.build`.

```
[+train]        [+train]          [+train]      [+train]         [+train]        [+train]
atcs stop       atcs service      atcs clear    atcs indicator   atcs station    atcs switch
main            a/north                         main:2           main:2          left a/express
2                                               approach a       10s continue    right *

[+train]        [+train]          [+train]
atcs block      atcs speed        atcs depot
tunnel-east     0.6
enter           a/express
```

- `atcs stop` marks platform 2 of `main` (platform defaults to 1) without binding a sign in network.yml.
  It only watches; a TrainCarts `station` sign does the stopping.
- `atcs station` is a platform that runs itself: trains whose service calls there stop, wait and go
  on; trains whose service runs through keep going. See [Station signs](#station-signs).
- `atcs switch` sets the junction it sits on for each train, by service, line or next station. See
  [Switch signs](#switch-signs).
- `atcs service` assigns passing trains to the service.
- `atcs clear` removes the assignment.
- `atcs indicator` turns the levers on the block behind the sign on and off with the trains, for
  platform lamps, track diagrams or barriers, anywhere in the world and without any track wiring.
  The same without a sign: look at a redstone lamp or a lever and run `/atcs output add main:2
  approach` (the modes of the indicator sign: `at`, `approach`, `after`, `to <station>`,
  `between <station>`, `block <id>`, and a line or service to filter by). ATCS lights the lamp or
  throws the lever itself whenever the chunk is loaded, so a wall of lamps showing where every
  train is needs no signs and no wiring to the track; `/atcs output list` shows them and
  `/atcs output remove` unbinds the one you look at. They are kept in `network.yml` under
  `outputs:`.
- `atcs block` signs come in pairs, `enter` and `exit`, and let one train at a time through the
  track between them. See [Block signs](#block-signs).
- `atcs speed` sets the speed limit of the trains that pass it, all of them or one line's or
  service's, so an express runs faster than a local on shared track. A service can also carry a
  `speed` in `network.yml`, set on its trains when they take it up.
- `atcs depot` is where a train sent to the depot ends: a train a dispatcher sent there
  (`/atcs train depot`) is taken out of the world when it arrives with nobody aboard. Any other
  train passes it.

### Station signs

An `atcs station` sign takes the place of the TrainCarts `station` sign at a platform (keep one or
the other on a rail, not both). Line 3 names the station and platform, `main:2` (platform 1 when
left out). Line 4 says how a stopping train is handled; every part is optional, in any order:

| On line 4 | Meaning |
|---|---|
| `10s` or `10` | dwell time; without one, `control.dwell-seconds` from config.yml |
| `continue`, `reverse`, `left`, `right`, `north` ... | where the train goes afterwards; `continue` when left out, `reverse` at a terminus |
| `route` | TrainCarts path-finding picks the direction from the train's destination |
| `2.5m` | centre the train 2.5 blocks past the sign (`-2.5m`: before it) |
| `30b` | launch the train over 30 blocks |
| `gap 60s` | headway: do not leave until 60 s after the last train of the same line left this platform |
| `block` / `noblock` | wait until the train that left before has reached its next station, or never |
| `even` / `noeven` | hold a train that is catching up the one in front, so the trains of a service spread out evenly |
| `at :00 :30`, `at /15` | leave at these minutes past the hour (or every 15 minutes), by the server's clock |

Which trains stop is decided per train, from the service ATCS knows it runs:

- The service calls at the station: the train stops.
- The service runs through (`~firework` in its stop list) or does not list the station at all: the
  train keeps going at speed. That is an express: give its service only the stops it makes, and it
  passes every local station on the shared track while the local trains stop.
- The train has no service: `control.unknown-trains` decides (stop, by default). A train whose
  service does not list the station follows `control.off-route-trains` (pass, by default).

The stop itself is TrainCarts' station behaviour (the train is centred on the sign, the levers on
the sign's block go up while it waits, it is launched the way the line says), so doors and lever
wiring work as with a `station` sign. Use `[+train]` on line 1; with `[train]` the sign acts only
while it is powered by redstone, which makes a lever an on/off switch for the platform.

To change a railway over, `/atcs station convert` lists every TrainCarts station sign that is a
platform trigger in network.yml with the `atcs station` text it would get (the delay, direction,
`route`, offset, launch distance and launch speed are carried over) and anything it cannot keep;
`/atcs station convert confirm` rewrites them. Station signs that are not platforms in network.yml,
such as a stop where trains refill on a long run or a station still being built, are never touched.

`gap` and `block` keep trains apart on a shared track: with `block`, a train waits at the platform
until the train that left before it has arrived at its next station (ATCS sees that from the next
platform sign), and with `gap` until the headway has passed. `control.headway-seconds` and
`control.hold-for-clear-section` set these for every station sign; a sign's own `gap 0` or
`noblock` switches them off there. A held train is released after `control.max-hold-seconds` in any
case, with a warning in the console, so a train ATCS lost sight of can never block a platform for
good. `/train status` on a held train shows why it waits.

**Even spacing.** `even` is for loop lines and any service with several trains: a train that
arrives soon after the one in front left, with the next one far behind, waits at the platform for
up to half the difference (never more than `control.even-max-hold-seconds`), so the gaps come out
equal instead of the trains bunching. `control.even-spacing: true` turns it on for every station
sign.

**Timetables.** `at` makes a timetable: the train leaves at the next listed minute after its
dwell, and boards count down to it. A service's `timetable: [':00', ':30']` in `network.yml` does
the same at its first stop.

**Junction priority.** With `control.junction-priority: true` a train about to leave a platform
whose next stretch of track runs into a junction waits for a train that is approaching it, unless
it goes first: the late train first, then the line listed earlier in `control.priority`, then the
nearer one. This needs recorded track, so that ATCS knows where the junctions are.

**Dispatching.** By hand, for when something goes wrong:

- `/atcs train hold <train>` and `release` keep a train at its next station sign.
- `/atcs train skip <train> <station>` makes it run through a station once; riders are told.
- `/atcs train shortturn <train> <station>` turns it back there as the service of its line running
  the other way: riders are told, the train leaves backwards and boards show its new destination.
- `/atcs train depot <train>` takes it out of service and sends it to the depot: no service,
  through every station except one whose sign turns trains back, routed by the TrainCarts
  destination `control.depot-destination`.
- `/atcs switch set` sends every train at a switch sign one way for a while.

The web editor's *Dispatch* section does all of this from a browser, with every train live and the
recent events. Holds, blocks and dispatcher orders survive a plugin reload.

### Switch signs

An `atcs switch` sign sits at a junction like a TrainCarts `switcher` sign. Lines 3 and 4, and the
lines of any signs placed under it, are rules: a direction followed by the trains it is for.

```
[+train]
atcs switch
left 1/express
right 1 5
```

Trains are named by service (`1/express`), by line (`1`), by the station they reach next on their
service (`golden-beach`), by the track they are to use there (`gc:13`: planned, or given where the
stop names several tracks), or `*` for every train; a direction on its own means every train too.
`free main:2` names the trains for `main` while platform 2 is free (nothing standing there and no
train sent there in the last few minutes), so a terminus with several platforms fills them in
turn: `left free main:1`, `right free main:2`, then `left main` for when both are taken. `depot`
names the trains a dispatcher sent to the depot. The first rule that fits wins; a train no rule
fits leaves the junction as it is. Directions are the
ones TrainCarts' own signs understand: `continue` and `reverse` follow the train, `left` and `right`
are as seen by a train driving towards the front of the sign (so face the sign towards the trains
it switches, as you would a TrainCarts switcher), and `north`, `east`, `south`, `west` are absolute.
The levers on the sign's block go up while a train it switched is on it.

Several lines on one track need nothing more: each train stops where its service calls, is switched
where its service goes, and waits for the train in front where you ask for it. For larger
networks, `control.set-destinations: true` keeps every train's TrainCarts destination at its next
calling stop (every station sign registers itself as the destination `station:platform`), so
TrainCarts' own `switcher` signs and `route` stations find the way by path-finding.

### Block signs

Two signs protect any stretch of track, not only platform to platform: trains pass the `enter`
sign one at a time and free the block at the `exit` sign.

```
[+train]        [+train]
atcs block      atcs block
tunnel-east     tunnel-east
enter           exit
```

A train that reaches the entry while another is inside stops on the sign and waits; the moment the
train inside passes the exit it sets off again. A block a train never left (it was destroyed in
the block, say) is believed for fifteen minutes and a waiting train is let in after
`control.max-hold-seconds` with a warning, so nothing can close a line for good. Put the exit sign
where the next train may safely enter: at the far end of a single-track section, a tunnel or a
level crossing. An indicator with `block tunnel-east` on line 3 lights while the block is taken.

### Indicator signs

Line 3 names what to watch: a station (`main`) or one platform (`main:2`). Line 4 says when the
levers go on, and optionally for which trains:

| Line 4 | On while |
|---|---|
| empty or `at` | a train stands at (or runs through) the station or platform |
| `approach` | a train has been announced as approaching it (`passenger.approach-distance`) |
| `after` | a train has left it and has not reached its next stop |
| `to <station>` | a train has left it and the other station is its next stop |
| `between <station>` | a train runs between the two stations, in either direction |
| line 3 `block <id>` | a train is inside the virtual block (see [Block signs](#block-signs)) |

Add a line or service to count only its trains: `at 5`, `approach a/north`, `after 5/cw`. For a
track diagram, give every station an `at` sign and every stretch of track a `to` sign (one per
direction) or a `between` sign (one for both), for example `liberty` / `to ysysign`.

The levers switch the moment ATCS sees the train arrive, leave or come within approach distance, and
are checked every second. Signs work in loaded chunks; when a chunk unloads its levers keep their
last state until it loads again.

<!-- --8<-- [end:signs] -->
<!-- --8<-- [start:boards] -->
## Departure boards

Any ordinary sign can be a board. Each sign shows one departure; add more signs for more departures.

```
/atcs board create main-east main 1 2   (look at a sign; platforms are optional)
/atcs board add main-east               (look at the next sign: the departure after)
/atcs board mirror main-east            (look at a sign elsewhere: the same first departure again)
```

Boards show the line badge, service, destination, a countdown (or *Arriving* / *Boarding*) and the
platform. The layout is in `messages.yml`. A service name too wide for a sign line, such as
*Counter-clockwise*, is replaced by its short name: set one with `/atcs service short 5/ccw CCW`,
or let ATCS abbreviate (*Clockwise* becomes CW, *Counter-clockwise* CCW, other long names their
initials).

<!-- --8<-- [end:boards] -->
<!-- --8<-- [start:displays] -->
## Displays and the wand

Pictures on map items in item frames, and floating hologram boards, placed where you select.

```
/atcs wand                                     (a wand: left click one corner, right click the other)
/atcs display roadmap 1/north main left        (line 1's diagram, "You are here" at Main St., trains leaving to the left)
/atcs display roadmap 1/north main column      (the same as a column of stops, for a pillar)
/atcs display logo main                        (the station's name sign with its lines)
/atcs display logo main Platform 2 · to Park   (with a smaller line under the name)
/atcs display board main 1                     (a split-flap departure board that keeps updating)
/atcs display map main                         (the network map, marking Main St.)
/atcs display status                           (every line and whether it runs)
/atcs display sign main 1 2 left               (wayfinding: the lines that stop at platforms 1 and 2 and where they go, arrow left)
/atcs display sign main 2 1 pair               (two platforms each way, as over an island: platform 2 to the left, 1 to the right)
/atcs display sign main lines                  (a panel of every line at Main St. with its destinations, then the transfers)
/atcs display sign main exit up 86 St Plaza    (an exit sign)
/atcs display sign main down {6} {7} Lower Level | Tracks 21-34   (your own words: {line} is a bullet, | starts a smaller line)
/atcs display hologram main 1                  (a floating departure board facing you, at the selection's centre or where you look)
/atcs display face <id> | export <id> | list | remove <id> | redraw
/atcs map                                      (a hand-held map of the railway that shows where you are)
```

Hang the item frames first, as many as you like in a rectangle on one wall. ATCS fills them as one
picture, fixes the frames so players cannot turn or empty them (`displays.fix-frames`), records
the display under `displays:` in `network.yml` and draws it again after a restart. When WorldEdit
is installed its selection is used instead of the wand's whenever you have one. From the console
or a script, name the frames instead with a last word `box=world,x1,y1,z1,x2,y2,z2`.

- **Wayfinding signs** follow New York's subway signs, like the station name sign: white on black
  under a white pinstripe, route bullets, a plain arrow on the side it points to. A platform sign
  reads the network, so it changes by itself as lines and services change: the bullets of the
  lines whose services stop at those platforms, "to" where they go from here and what the
  platforms are called. A platform given a name of its own (`/atcs station platform gc 13 Track 13`,
  as at a mainline terminal) is called by it; one known only by its number, as at a
  subway station, is called by the lines that stop there, never "Platform 1" (before any service
  stops there, its number is all there is). The `lines` panel lists every line at the station with
  its destinations and named platforms, then each transfer with its lines and walking time. A long
  row of frames keeps a sign on one line; a squarer one stacks the words under the arrow and
  bullets. A `pair` sign names two platforms, the left one first, each with its arrow; on a narrow
  pylon it shows their track numbers, or a subway platform's bullet, one above the other.
- **Network map** on a wall is a diagram in the manner of the New York and Hong Kong maps: stations
  keep their compass order on an even grid, links run straight or at 45 degrees with rounded bends,
  lines sharing a link run side by side, an express is drawn on its local line, interchanges are
  white rings, names stand clear of the lines, the line bullets close the map. A hand-held copy
  (`/atcs map`) keeps the true geography so it can show where you are; add `geographic` to a wall
  map for the same.

- **Departure board**: an airport's split-flap board, one flap per letter. The columns follow the
  width (the platform from three frames, BOARDING and DELAYED from five; a narrower board colours
  the time instead), and a taller board gets larger flaps, up to seven departures. When the
  departures change, the flaps turn through the alphabet to the new ones
  (`displays.board-animation`).
- **Roadmap**: the line in its colour with every stop, the stations already passed in grey, a red
  "You are here", the other lines at each interchange, chevrons the way the train goes. `left` or
  `right` is the way trains leave the platform, so the diagram matches it. The shape follows the
  frames: one strip on a long row (1 × 10, 1 × 4), the line folded into rows on a wall (4 × 3), a
  column on a pillar or a square; `strip`, `rows` or `column` sets it.
- **Station sign** (`logo`): New York style, white lettering on black under a white stripe with the
  route bullets, or Hong Kong style, dark on white over a band of the line colours
  (`displays.sign-style`, or `new-york` / `hong-kong` after the station). A long sign puts the lines
  at the end, a square one under the name; one frame becomes an emblem. A `<station>.png` in the
  plugin's `logos/` folder is shown instead.
- **Hologram board**: faces the way you look when you place it and stays so; `/atcs display face`
  turns it to you again. One placed by an older version turns to each player until then.

Displays cost little. Each map keeps its picture as map colours, a tile is sent to players only
when it changes, signs and roadmaps are drawn once (and again when the network changes), and a
departure board is put together from flaps drawn once and shared by every board, only when what
it shows changes and only while a player is within 96 blocks. `/atcs status` says how much memory
the displays hold. `/atcs display export <id>` saves what a display shows as a picture in the
plugin's `exports/` folder.

The wand also gives a station a footprint and binds signs in bulk:

```
/atcs station footprint main    (players inside are at Main St. for /atcs station here; BlueMap draws the box)
/atcs station bindall main      (every TrainCarts station sign in the selection becomes a platform trigger)
```

<!-- --8<-- [end:displays] -->
<!-- --8<-- [start:commands] -->
## Commands

The most used commands; [the command reference](docs/reference/commands.md) has every one with
its arguments, and `/atcs help` lists what you may use.

| Command | Permission | |
|---|---|---|
| `/atcs departures <station> [platform]` | atcs.use | Next departures |
| `/atcs station list\|info\|here` | atcs.use | Stations; `here` names the platform you stand on |
| `/atcs station create\|rename\|remove\|bind\|unbind\|bindall\|footprint\|platform\|locate\|code\|map\|convert` | atcs.manage | Edit stations; `bindall` and `footprint` use the wand selection; `map` pins, hides or labels a station on the website's diagram; `convert` rewrites TrainCarts station signs as `atcs station` signs |
| `/atcs line list\|info` | atcs.use | Lines |
| `/atcs line create\|rename\|color\|mapcolor\|badge\|addstop\|suspend\|resume\|remove` | atcs.manage | Edit lines; `addstop` adds a stop to every service running between two stations; `mapcolor` recolours a line on the diagram only |
| `/atcs service info` | atcs.use | A service and what has been learned about it |
| `/atcs service create\|stops\|addstop\|removestop\|record\|spawn\|unspawn\|fleet\|hours\|offpeak\|reverse\|rename\|short\|circular\|continues\|match\|remove\|resetpaths` | atcs.manage | Edit services; `fleet` keeps trains running, `hours` and `offpeak` stable them by the time of day, `short` is the name boards use when the full one does not fit |
| `/atcs train info [train]` | atcs.use | The train you ride or look at, and how long it has stood |
| `/atcs train assign\|unassign\|auto\|hold\|release\|skip\|shortturn\|depot`, `/atcs trains` | atcs.manage | Assignments and dispatching (see [Station signs](#station-signs)) |
| `/atcs switch list\|set\|clear` | atcs.manage | Switch signs in loaded chunks, and a direction set by hand for a while |
| `/atcs output add\|list\|remove` | atcs.manage | Redstone lamps and levers that follow the trains, without signs |
| `/atcs transfer list` | atcs.use | Walking transfers |
| `/atcs transfer add\|remove` | atcs.manage | Edit walking transfers |
| `/atcs board create\|add\|mirror\|unbind\|remove\|list` | atcs.manage | Departure boards |
| `/atcs wand [pos1\|pos2\|clear\|info]` | atcs.manage | The selection wand |
| `/atcs display roadmap\|logo\|board\|map\|status\|hologram\|face\|export\|list\|remove\|redraw` | atcs.manage | Pictures in the selected item frames and hologram boards |
| `/atcs map` | atcs.use | A hand-held map of the railway |
| `/atcs import scan\|stations\|services\|write\|apply\|reset` | atcs.manage | Set-up from the world |
| `/atcs fare check\|info\|receipts\|receipt` | atcs.use | The fare between two stations and how it was worked out; your recent fares and what one was made of |
| `/atcs fare generate\|apply\|set\|zone\|zonefare\|formula\|currency\|pricing\|calculation` | atcs.manage | Edit fares and how they are combined |
| `/atcs fare billing\|free\|minimum\|transfer\|resolve` | atcs.manage | Automatic fares, charged on the ride (see [Automatic fares](#automatic-fares)) |
| `/atcs timing report\|reset` | atcs.manage | How good the arrival estimates are, measured against real arrivals |
| `/atcs editor` | atcs.manage | A one-time link to the web editor (`integrations.editor`) |
| `/atcs lint` | atcs.manage | Check the network for what will not work or not show, with what to do about it |
| `/atcs undo`, `/atcs history` | atcs.manage | Restore network.yml as it was before the last command edit; the last 25 versions are kept |
| `/atcs status`, `/atcs reload`, `/atcs debug` | atcs.manage | Administration |

`/atcs line suspend a Signal failure at Main St.` shows the notice on the boss bar of Line A trains
and marks the line's departures as *Suspended* on boards until `/atcs line resume a`.

### Adding a station to a line

```
/atcs station create riverside Riverside St.
/atcs line addstop 1 riverside between frostpeak golden-islands
```

The second command puts Riverside into every service of line 1 on which Frostpeak and Golden
Islands follow each other, in either direction, and names the services it left alone (an express
that skips that stretch, say). `/atcs service addstop 1/to-main riverside after frostpeak` and
`/atcs service removestop 1/to-main riverside` edit one service. What ATCS has learned about the
other stops (travel times, stop times, platforms, recorded track) is kept; only the segments next
to the new stop are learned afresh. Then give the platforms their signs: an `atcs station` sign
(or a TrainCarts station sign bound with `/atcs station bind`) per platform.

<!-- --8<-- [end:commands] -->
## Permissions

| Permission | Default | |
|---|---|---|
| `atcs.passenger` | everyone | See passenger information while riding |
| `atcs.use` | everyone | Look up stations, lines, trains and departures |
| `atcs.manage` | op | Edit the network, boards and assignments; import, reload, status |
| `atcs.sign.build` | op | Build ATCS signs |
| `atcs.admin` | op | All of the above |

<!-- --8<-- [start:files] -->
## Files

All in `plugins/AdvancedTrainControlSystem/`:

| File | |
|---|---|
| `config.yml` | Behaviour: what passengers see, sounds, boards, displays, BlueMap, SignLink, website, importer |
| `messages.yml` | Every passenger text and the board and hologram layouts, in [MiniMessage](https://docs.advntr.dev/minimessage/format.html) |
| `network.yml` | Stations, lines, services, boards, displays and diagram adjustments. Edit in game or by hand, then `/atcs reload` |
| `fares.yml` | Fares: pairs, zones, the formula and automatic fares. Edit in game or by hand, then `/atcs reload` |
| `fare-matrix.yml` | The draft `/atcs fare generate` writes and `/atcs fare apply` loads |
| `fare-ledger.json` | Journeys in progress and the receipts of automatic fares. Account data: back it up, never delete it |
| `import-proposal.yml` | Written by `/atcs import write` for review |
| `data/timings.yml`, `data/track-paths.yml`, `data/trips.yml`, `data/eta-samples.yml` | Learned travel times, recorded track, observed trips and scored estimates; safe to delete |
| `data/map-layout.yml` | The website diagram's saved cells, so the layout stays put; safe to delete |
| `data/events.log` | Every arrival, departure, hold and service change, one JSON line each, rotated at `logging.max-megabytes` |
| `data/dispatch-state.yml` | Which train is in each block, the dispatcher's holds and the trips of trains between two stops, written when ATCS stops and read once when it starts |
| `history/` | The last 25 versions of `network.yml`, for `/atcs undo` |
| `logos/` | Your own pictures for stations and lines (`<station>.png`, `line-<id>.png`) |
| `exports/` | Pictures saved by `/atcs display export` |

`network.yml` is never overwritten behind your back: if it has an error ATCS keeps using the valid
parts but refuses edits until it is fixed, and if you edited it without `/atcs reload`, in-game edits
are refused instead of replacing your changes.

A small example (a complete one, with a loop line, a fleet, a timetable, a board with a mirror
and a walking transfer, is in `docs/examples/network.yml`; ATCS
reads it as it is, so it is a safe starting point):

```yaml
version: 1
stations:
  main:
    name: Main St.
    platforms:
      '1':
        triggers:
        - world,-322,63,-802
lines:
  a:
    name: Line A Upperground
    short-name: A
    color: '#E53935'
    services:
      north:
        name: Local
        stops: [main:1, nerdy, ~golden-beach, new-village]
        continues-as: south
        spawn-signs:
        - world,-212,63,-781
        match:
          destinations: [NewVil2Main]
boards:
  main-east:
    station: main
    platforms: ['1']
    signs:
    - world,-320,65,-802
```

<!-- --8<-- [end:files] -->
<!-- --8<-- [start:integrations] -->
## Integrations

**BlueMap** — adds a marker set per line, drawn in its colour along the track recorded from real
trains (a thinner straight line until a segment has been recorded; lines sharing a stretch run side
by side; a suspended line turns grey), a *Stations* set, *Walking transfers* and *Trains*, so
BlueMap's own menu toggles each. Stations are their logos: a ring in the colours of the lines
calling there with the station's name made short, generated from the network, and stations served by
one line fade out when the map is far out so interchanges and ends stand out. A station's popup
lists its next departures and links to the website; a train's shows where it is going and when it
is due, and trains are drawn as their line's badge. A station with a footprint (`/atcs station
footprint`) is also drawn as a translucent box. A *Track* set, off until switched on in BlueMap's
menu, shows the railway itself: every stretch of recorded track once, in grey, with a marker at
each junction. Your own pictures replace any logo: put `<station>.png` or `line-<id>.png` into the
plugin's `logos/` folder.

**SignLink** — publishes the next departures of every station and every platform as variables
short enough to type on a sign line. Each station has a short code: the initials of a multi-word
id (`golden-beach` is `gb`, `nerdy-estate-blk-1` is `neb1`), a short single word as it is (`main`),
a longer one cut to three letters (`liberty` is `lib`). `/atcs station info` shows it and
`/atcs station code <station> <code>` changes it.

| Variable | Shows |
|---|---|
| `%gb.1d%` | destination of the next train from any platform of Golden Beach |
| `%gb.1t%` | its time: `0:05`, `45s` or `Boarding` |
| `%gb.1l%`, `%gb.1s%`, `%gb.1p%` | its line badge, service and platform |
| `%gb.1%` | all of it in one line (too long for most signs) |
| `%gb.p3.1d%`, `%gb.p3.1t%` ... | the same for platform 3 only |
| `%gb.2d%`, `%gb.p3.2t%` ... | the train after (`integrations.signlink.departures-per-station` sets how many) |

Standing on a platform, `/atcs station here` says which station and platform it is, which trains
use it, and the variables for it (click one to copy it). Building signs with variables needs
SignLink's `signlink.addsign` permission.

### PlaceholderAPI

With PlaceholderAPI installed, ATCS registers placeholders for scoreboards, holograms and chat
plugins. About the player's train: `%atcs_line%`, `%atcs_line_short%`, `%atcs_service%`,
`%atcs_destination%`, `%atcs_next%`, `%atcs_eta%`, `%atcs_train%`, `%atcs_status%` and
`%atcs_station%` (the station the train is at; off a train, the nearest station). About a station's
next departure: `%atcs_next_dest_main%`, `%atcs_next_time_main%`, `%atcs_next_line_main%`,
`%atcs_next_service_main%`, `%atcs_next_platform_main%`; add `:2` for one platform
(`%atcs_next_time_main:2%`) and `_2` or `_3` for the second or third departure. `%atcs_fare_main:golden-beach%`
gives the configured fare and `%atcs_station_name_main%` a station's name.

## Walking transfers

Two stations a short walk apart can be linked, so passengers change between them on foot:

```
/atcs transfer add 1st-street main            walking time estimated from the distance
/atcs transfer add 1st-street main 0:45       or given (m:ss or seconds)
/atcs transfer add depot-east depot-west inside
```

`outside` (the default) means passengers leave one station through the gates and enter the other;
`inside` is a passage that stays within the stations. In `network.yml`:

```yaml
transfers:
- between: [1st-street, main]
  walk: 45          # seconds; leave it out to estimate it from the distance
  outside: true
```

The website map draws the link as a dotted line (a solid connector for `inside`), as the Hong Kong
MTR map does, and the trip planner walks it when that is quicker. Arrival announcements mention
the lines at the other end: *Change here for Line A, Line 1 (walk to Main St.).*

<!-- --8<-- [end:integrations] -->

<!-- --8<-- [start:fares] -->
## Fares

ATCS knows the network, so it can say what a journey should cost: the route between two stations,
its stops and changes, and the track distance from the recorded paths. Fares live in `fares.yml`,
built from three kinds of price:

- **Pairs**: an explicit fare between two stations, in either direction (`main|golden-beach: 12`).
- **Zones**: each station in a zone (`zones: {main: 1, golden-beach: 2}`) and a fare per pair of
  zones (`zone-fares: {1-2: 8, 1-1: 4}`).
- **Formula**: `flat` + `per-stop` for each stop travelled past + `per-change` for each change of
  train + a `distance-bands` part over the track distance + `per-100-blocks` of track, rounded to
  `round-to` and never under `minimum`.

Two settings are for railways where trains of a different kind share the work:

- **Dearer lines** (`line-fares: {b: {boarding: 10, per-100-blocks: 1}}`): what a line costs on top,
  once per ride on it and for every 100 blocks. A long-distance line stops so seldom that the price
  per stop alone makes it the cheapest way to go far.
- **Expresses** (`count-passed-stops: true` in the formula): an express costs as many stops as the
  trains of its line that call everywhere, so the faster train is not the cheaper one. It works for
  stops a service lists as passed and for those it leaves out.

`/atcs fare pricing <rule>` decides how they make a fare:

| Rule | Fare |
|---|---|
| `legacy` | The first that applies: the pair, else the zones, else the formula (the default for files from 0.2.2 and before) |
| `cumulative` | Everything added up along the route actually ridden: the flat part once, every stop, every change between paid lines, the distance, and the zone and pair price of every hop |
| `highest` | The highest of the formula, the zone prices along the route and the pair prices along it |
| `lowest` | The lowest of those; one not set for the route does not count, a price of zero does |
| `custom` | Your own calculation, set with `/atcs fare calculation <expression>` |

A calculation names the parts of a fare, `base`, `stops`, `changes`, `distance`, `zones`, `pairs`
and `formula` (the first four added up), and combines them with `+ - * /`, numbers, brackets,
`sum(...)`, `min(...)` and `max(...)`. `base + max(stops, zones) + changes` charges the flat part,
the dearer of stops or zones, and changes; `min(10, formula + zones)` caps a fare at 10. A part with
no price for the route is left out of `min` and `max` instead of counting as free. The minimum and
rounding of the formula still apply to the result. The web editor builds a calculation from rows
and groups and previews a journey of one or more rides, laps of a circle line included, against the
draft before it is saved.

Outside `legacy`, a journey that comes back past where it began (A → B → C → A) stays one journey,
and every hop of it is priced. The fare a passenger is told when they get off lists what it is made
of; `/atcs fare receipt <receipt>` shows the whole calculation and route.

```
/atcs fare formula flat 2
/atcs fare formula per-stop 0.5
/atcs fare formula count-passed-stops on
/atcs fare line b 10 1
/atcs fare zone main 1
/atcs fare zonefare 1 2 8
/atcs fare set main golden-beach 12
/atcs fare check main golden-beach
```

`check` prints the fare and the reasoning: which price answered or how they were combined, the
route it assumed, the stops, changes and distance. That is how a wrong price is understood instead
of guessed at.

With `legacy` pricing, for a whole network, `/atcs fare generate` writes every pair of stations with its fare to
`fare-matrix.yml`; correct the ones that are wrong by hand and run `/atcs fare apply`. Every pair
then becomes explicit, and the ones you changed are marked `keep: true` so a later `generate`
never touches them, while the rest follow the formula and zones again.

The website's trip planner shows the fare on each route. Other plugins (a card or gate plugin, a
shop) get fares from Bukkit's services manager:

```java
FareApi fares = Bukkit.getServicesManager().load(FareApi.class);
fares.quote("main", "golden-beach").ifPresent(quote -> charge(player, quote.fare()));
```

Every quote through the API passes a `FareQuoteEvent`, in which another plugin may change the fare
(a discount, a daily cap) and say why.

`TrainApi`, from the same place, tells where a train calls next and on which track. A plugin that
shares track with ATCS trains and sets its own junctions uses it to send them the right way.

### Automatic fares

ATCS can charge passengers itself, on the ride, without gates or cards. It needs
[Vault](https://www.spigotmc.org/resources/vault.34315/) and an economy plugin such as EssentialsX.

```
/atcs fare billing on
/atcs fare free nerdy on
/atcs fare minimum 2
/atcs fare transfer 180 50%
/atcs fare billing
```

A journey begins when a player sits down on a train running a service and follows the stops that
train really reaches, so a detour or a missed stop is priced as ridden. Getting off starts the
transfer window (180 seconds by default): boarding another train within it, at the same station
or one a walking transfer away, continues the same journey. Once the window closes, the journey is
priced with the layers above and the money is taken. The passenger is told the fare so far when
they get off, and what they paid at the end. Passengers who are not changing trains click
**[End trip]** in that message (or run `/atcs fare endtrip`) to pay at once; their next train
then starts a new journey.

- **Free lines** cost nothing on any journey (`/atcs fare free <line> on`), and nobody is ever kept
  off them, not even someone who owes a fare.
- **Transfers**: getting back on the same line is one ride. Changing to another paid line takes the
  transfer discount off that ride: a percentage (`50%`), a fixed amount (`0.5`) or `none`. A free
  line in between does not lose it.
- **Minimum**: the least a paid journey costs, even boarding and leaving at the same station. With
  `legacy` pricing, coming back to the station the journey began from starts a new journey, so a
  return trip is two; with the other rules it is one journey priced over the whole route.
- **Getting off between stops** (jumping off, teleporting away, leaving the server) costs the track
  ridden since the last stop and the stop the train was on its way to.
- **Paying**: a player who cannot afford the minimum, or the ride to the next stop, is kept off paid
  trains, and so is one who still owes a fare that could not be taken; it is collected when they next
  board with the money.
- **Prices** are fixed when a journey begins; a change to `fares.yml` applies to journeys that begin
  after it.

Every journey gets a receipt number. `/atcs fare receipts` shows a player their recent fares and
the journey in progress; staff add a player's name, and see every unpaid receipt from the console.
If the economy did not say whether a payment went through (a crash at the wrong moment, an
economy error), ATCS never tries it again by itself: the receipt is marked *to check*, the
passenger is kept off paid trains, and the server log says so. Look at their balance, then
`/atcs fare resolve <receipt> paid` if the money was taken, `retry` if it was not, or `waive` to
forgive it.

Automatic fares are off while `fares.yml` has an error, while there is no economy, and while
`fare-ledger.json` cannot be read or written: nobody is refused then, and journeys in progress end
without a charge. Keep `fare-ledger.json` with your backups; ATCS never replaces one it cannot read.

If gates of another plugin (EssenCard, say) still charge as well, passengers pay twice: turn
automatic fares on when the gates come out. `/atcs fare billing` and the server log warn while
EssenCard is installed.
<!-- --8<-- [end:fares] -->

<!-- --8<-- [start:website] -->
## Website

ATCS writes a small website: a schematic map of the network, the next departures of every
station, the trains in service, and a realtime trip planner. It is plain static files, so any web
server can serve it.

The map is drawn the way the Hong Kong MTR and New York subway maps are: the shape of the
network follows the world (what is north of a station stays north of it, a line heading
south-west is drawn heading south-west), but every line runs straight at 0, 45 or 90 degrees with
rounded bends, the stations along a line are evenly spaced, a crowded centre is spread out and
long stretches without stations are shortened, so distances are not to scale. No line is drawn
through a station it does not serve, lines cross where they cross in the world and nowhere else,
and every name has room beside its station (long names may wrap onto two lines). An express that
leaves out stops runs on the same line as the local trains, as in New York; on such a line the
stations every train calls at are drawn as open rings, *Express trains stop* in the key.

The planner follows the actual trains: it projects every running train over its next stops from
its live position and the travel and stop times learned from your trains, allowing time for each
change. Like a journey planner it offers a few routes, each as a card with its lines, when to
board and a countdown to arrival: the fastest, the best trip starting on each line or service at
the origin (an express and a local, say), fewer changes, or walking or not, tagged *Fastest*,
*Leaves first*, *Fewest changes* or *Less walking*. Routes that are worse in every respect, far
slower, or double back through a station are left out. The picked route is drawn on the map and
stays picked while the plan updates with every refresh. A line with no train running is planned
with an assumed wait and marked as an estimate.

The diagram stays put: each browser keeps the layout it drew and lays the next network out from
it, so adding a station moves that station and its neighbours, not the whole map (open the site
with `?fresh` to lay it out from scratch). A layout kept from an older version of the map is
laid out afresh once. The editor saves a layout to `data/map-layout.yml` for
every browser to start from. Hand adjustments live under `map:` in `network.yml`:
`/atcs station map <station> pin <column> <row>` fixes a station to a cell, `hide` leaves a depot
off the diagram, `label left|right|above|below` chooses the side its name goes, and
`/atcs line mapcolor <line> <colour>` draws a line in a darker colour than its badge. Trains move
along the diagram between refreshes, from their live position and the learned times; the train
button on the map hides them.

On the map, scroll or pinch to zoom, drag to pan, double-click to zoom in; taps find the nearest
station within a finger's reach. On phones the panel is a sheet over the map that can be dragged
between three heights, and the map keeps its place whatever the sheet does. Updates reach browsers straight away even though BlueMap's web server lets them cache files
for a day: the page and the plaque only read a version number and load files stamped with it.

- With BlueMap installed, nothing needs configuring: the files go to BlueMap's web root under
  `atcs/`, the site is at `<your BlueMap address>/atcs/`, and BlueMap's own page gets a plaque
  linking to it.
- Without BlueMap, set `integrations.web.folder` to a folder your web server serves.

The map needs station positions: ATCS takes them from the platform signs trains stop at, or from
`/atcs station locate`. Live data is rewritten every `integrations.web.refresh-seconds`.
Links to a station or a trip can be shared, for example `/atcs/#plan=liberty,main`.

<!-- --8<-- [end:website] -->
<!-- --8<-- [start:editor] -->
## Web editor

Stations, lines and services, boards, walking transfers, fares, the diagram and the configuration
files, edited in a browser instead of in chat. It is off until you turn it on:

```yaml
integrations:
  editor:
    enabled: true      # then /atcs reload
    bind: 127.0.0.1    # localhost only; put a reverse proxy in front to reach it from elsewhere
    port: 8111
```

Run `/atcs editor` in game and click the link; it works once, for ten minutes, and signs that
browser in until the session has gone unused for `session-minutes`.

The diagram from the website sits on the left and redraws as you edit. Tap a station to open it,
or drag it to pin it to another cell. On the right, a rail of sections lists stations, lines,
boards, transfers, fares, diagram adjustments, displays, settings and the network check. Stop
lists are drawn as the line itself: drag the dots to reorder, mark a stop as run through, pick a
platform. "Make the return service" reverses a service and links the two at their termini.

Nothing is written until you save. Every change is checked by the same code that reads
`network.yml`, so a mistake shows at once, with the same message a command would give, next to
the thing it is about; *Review* shows the file exactly as it will be written. Saving goes
through the same store as the commands: if someone edited the network in game or on disk
meanwhile, the editor shows both versions and asks which to keep, and learned travel times and
recorded track are kept for the stops that stay. Ctrl+S saves, Ctrl+Z and Ctrl+Shift+Z undo and
redo everything since the page was opened, and *Restore previous version* in the header is
`/atcs undo`. Saving `config.yml` or `messages.yml` under *Settings* reloads ATCS.

Displays are put up and taken down in game, because they need the world: the editor lists them
with the command that removes each.

<!-- --8<-- [end:editor] -->
<!-- --8<-- [start:troubleshooting] -->
## Troubleshooting

- **Nothing happens when a train arrives.** Check that the platform's trigger is the sign trains
  actually pass (`/atcs station info <station>`), then turn on `/atcs debug` and watch the console.
- **A train shows no line.** `/atcs train info` shows its tags and TrainCarts destination; assign it with
  a spawn sign, an ATCS service sign, match rules or `/atcs train assign`.
- **Arrival estimates show "Expected" or "~1:05".** Times are learned from trains running the
  service; give it a few trips (`/atcs service info` shows how many segments have been learned).
  Until then a stretch with recorded track is estimated from its length at the railway's usual
  speed and shown with a `~`; a stretch another service runs uses that service's times.
- **A board says "Delayed".** The train has been on its way longer than trains usually take on
  that stretch, by more than the usual spread. It is on its way; the countdown would mislead.
- **A train stands still and never leaves.** `/atcs train info <train>` says how long it has stood
  and what TrainCarts has queued for it. A train on a service with nothing queued is launched after
  `trains.stuck-seconds`, and taken away if that does not get it moving (`trains.stuck-trains`);
  the console names each one.
- **Old announce signs.** Once ATCS announces your stations you can remove TrainCarts `announce` signs
  that say the same thing.

<!-- --8<-- [end:troubleshooting] -->
<!-- --8<-- [start:building] -->
## Building

```
./gradlew build
```

The plugin is `build/libs/AdvancedTrainControlSystem-<version>.jar`. JDK 21 is needed; the tests
run without a server.
<!-- --8<-- [end:building] -->

## More

- [Architecture](docs/ARCHITECTURE.md): how the code is organised.
- [Building and testing](docs/developers/building.md): CI, the compatibility matrix, the
  generated reference pages and the docs site.
- [Roadmap](docs/ROADMAP.md): ideas for what comes next.
- [Contributing](CONTRIBUTING.md): reporting a bug, suggesting a feature, sending a change.
- [Changelog](CHANGELOG.md).

## Licence

ATCS is released under the [MIT licence](LICENSE). The bundled Inter and Barlow Condensed fonts are
under the SIL Open Font License; their licences are next to them in `src/main/resources/fonts/`.
