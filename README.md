# Balloons Manager

## Requirements

* Java 21

## Setup

Use the same configs as in [ICPC Live Overlay v3](https://github.com/icpc/live-v3). That's all!

Examples:
- [CLICS format (ICPC WF)](https://github.com/icpc/live-v3/blob/main/config/_examples/clics/settings.json)
- [Codeforces](https://github.com/icpc/live-v3/blob/main/config/_examples/codeforces/settings.json)

Also you can customize data received from test system. We support
[all options](https://github.com/icpc/live-v3/blob/main/docs/advanced.json.md) from ICPC Live, but you most likely
need to:
* [set balloon colors for each problem](https://github.com/icpc/live-v3/blob/main/docs/advanced.json.md#change-problem-info)
* put `custom-fields.csv` in the config directory with columns `team_id,hall,place`
  * place will be displayed near the team name so you'll be able to find the team at the contest floor
  * if you run distributed contest (or just have many rooms in the same building),
    you’ll be able to filter teams by their hall

For a single live HTTP CLICS feed (no emulation or previous days), Balloons checks the contest’s `problems` and `awards` endpoints every five seconds.
The RGB colors apply to both the queue and the FTS section. A first solve reported by the feed becomes available once
CDS publishes the corresponding `first-to-solve-<problem-id>` award. If the winner’s solve is missing from the feed,
Balloons looks up the accepted submission in the same contest. Failed requests are retried. These requests are read-only. Multiple halls in one feed share the same awards.
Other sources (including direct PCMS, multiple feeds and the demo replay) use the data from the feed alone.

### Reconnecting to a live CLICS feed

With a single live HTTP(S) CLICS source, Balloons opens the full event history on each connection.
CDS can reuse event tokens after a restart. Balloons deduplicates tokens within each connection and compares
the replayed submissions by submission ID, so a shorter history can reuse numbers for new solutions.
Existing deliveries, reservations and inflation stock stay in place. The same contest must keep stable submission IDs.
Missing entries alone do not cancel a delivery. Explicit withdrawals and changed verdicts still update the queue.

If the connection closes or goes silent for 150 seconds (including heartbeats), Balloons waits five seconds before reconnecting.
Look for `Opening CLICS event feed` and then `CLICS replay complete` in the server log.
The server reads CDS over HTTP GET. No CDS change, new flag or database migration is required.
Use the existing configuration and H2 database for the same contest. Do not run `reset-contest` during recovery.

## Launch

When using ZIP release, you can use provided scripts:

```bash
./balloons.sh  # Unix-like systems
balloons.bat   # Windows
```

Also you can just launch it manually:

```bash
java -jar balloons.jar -c path/to/config
```

You can customize a few options:

* By default, port is 8001, but you can set another one via `--port=1234`.

* By default, registration is enabled (but you still need to approve everyone), you can block self-registration using `--disable-registration`.

In Shell/Batch scripts those variables are changed inside the script.

Then navigate in your browser to `http://{ip}:{port}/` (by default and from the same machine, http://localhost:8001/). If this service
is exposed to the internet, it's strictly recommended to use some reverse proxy like nginx. See [config example](release-archive/examples/nginx_site.conf).

Don't forget to add admin user (see below).

> We create H2 database that contains a few files. They are created in config directory and start with `h2`, e.g. `h2.trace.db`.
> [Read more](http://www.h2database.com/html/features.html#database_file_layout) about database files.
>  
> You may want to `.gitignore` them if you're committing configs to some repository.

## CLI

Replace `./balloons.sh` with `balloons.bat` or `java -jar balloons.jar -c path/to/config` depending on your setup.

```bash
# Create a volunteer
./balloons.sh volunteer create login password

# Create an admin
./balloons.sh volunteer create --admin login password

# Make the volunteer an admin
./balloons.sh volunteer update login --manage=true

# Change password
./balloons.sh volunteer update login --new-password=password

# Delete volunteer (only if they did not take any balloons)
./balloons.sh volunteer delete login

# Drop all balloons: useful between practice and main contest. All users remain.
./balloons.sh reset-contest

# Database SQL shell
./balloons.sh h2shell
```

> [!IMPORTANT]
> When specifying flags, make sure that `-c` / `--config-directory` is set **before** the command (`h2shell` / `volunteer`)
> and other options (username, password) are set **after** the command.

## Development

### Frontend

You can launch frontend in development mode:

```bash
cd frontend/
pnpm run dev
```

It will start at port 5173. To avoid CORS-tricks, it proxies `/api/` to `http://localhost:8001`. If backend is located somewhere else,
set `BACKEND_URL` environment variable. See [vite.config.ts](frontend/vite.config.ts) for details.

### Build

This task should do the trick.

```bash
gradle shadowJar
```

ZIP archive is generated using

```bash
gradle release
```

### Translation Guide

1. Add `frontend/src/i18n/<your-lang-code>.ts` file. Use the same structure as other localization files.
2. Add your language in `src/main/kotlin/org/icpclive/balloons/BalloonOptions.kt`.

Voilà! I'm waiting for your pull requests.

## License

You may use this repository code according to [The MIT License](LICENSE) terms.

## Credits

This project is inspired by previous versions — [neerc/balloons](https://github.com/neerc/balloons) and [nikkirche/balloons-reborn](https://github.com/nikkirche/balloons-reborn).

All of this wouldn't work without [ICPC Live tools](https://github.com/icpc/live-v3).

## TODO

- [ ] Store time of run and delivery and show it in interface
- [ ] Tests

## Seating and batch delivery

Put `seating.json` next to `settings.json`. Each entry describes a table. Use the same units on both axes, with X increasing to the right and Y upwards. Leave gaps between groups of tables to represent aisles. Table labels are strings and may be renumbered independently of their coordinates.

```json
[
  {"hall": "spb", "place": "100", "x": 0, "y": 1},
  {"hall": "spb", "place": "101", "x": 1, "y": 1},
  {"hall": "nsk", "place": "003", "x": 0, "y": 0}
]
```

Batch pickup requires an explicit hall. Assign teams using the exact feed IDs in `custom-fields.csv`. Add `hall` and `place` to any existing columns, preserving other metadata. Each pair must match a seat exactly, including case and leading zeros. Verify the place against the current seating plan. A team login prefix may identify the hall, but its number may differ from the table.

```csv
team_id,hall,place
spb100,spb,100
nsk003,nsk,003
```

A table can appear on the map without an assigned team. A hall without coordinates uses individual pickup only.

For Saint Petersburg, copy `release-archive/examples/seating.json` into the contest config directory and use `spb` in the teams’ `hall` column. The layout follows the DAA floor plan, with 196 tables in eight rows. Restart the server after changing coordinates.

On the queue page, available first-to-solve (FTS) balloons have a separate collapsible list. Volunteers claim and deliver them individually. The regular queue and batch picker exclude FTS balloons.

To report extra balloons, press **Duplicate** next to the contest name, enter the table number shown in the queue, select one or more colors and press **Send report**. If several teams share a number, select the team by hall and name. Each new color gets a separate entry in **Duplicates**. Colors already reported for that team are skipped. The list updates live and follows the hall filter. Reports leave deliveries, batch selection and stock unchanged.

Only one report per team and physical color can be open at a time. Managers can press **Resolve** to remove a report from the list. Open reports survive a server restart in a live contest. Resetting the contest or restarting a demo replay clears them.

Admins can press **Done** beside a balloon in **In progress** to confirm delivery on behalf of its carrier. The volunteer keeps credit for the delivery. Other balloons in the same batch stay on the route.

**All halls** shows the individual queue and your existing deliveries. The map and batch picker appear only after you choose a hall with a seating plan. Both availability and automatic pickup require a specific hall on the server. A route can only be extended automatically within its original hall. Switch back to that hall for bulk actions. Individual delivery and return remain available across filters.

Choose a quantity to take a batch of regular balloons. Within that hall, the picker looks for a continuous horizontal segment that can supply the whole batch. Ties go to the segment with the oldest submission. For example, with one balloon per table at 100–104 and 110–119, a request for seven can go to 110–116 even when table 100 has waited longer.

If a batch needs more than one segment, the picker chooses a pair of facing segments that can supply the most of the requested balloons. Ties favor the starting segment that can supply more of them, then the oldest submission. The volunteer finishes one segment and crosses the open horizontal aisle to the tables directly opposite. For example, after 320–329, the next preference is 220–229. Other segments along that aisle come next, and adjacent back-to-back tables such as 510 and 610 come last.

The picker infers segments and aisles from all table coordinates in each hall. An X gap over 1.5 times the smallest horizontal table spacing splits a line. A Y gap over 1.5 times the smallest spacing between lines indicates an open aisle. If all Y gaps fall within that threshold, adjacent lines are treated as equally accessible.

Adding to a batch continues from its oldest undelivered mapped stop in the target hall. In halls without an inflation counter, the server minimizes the largest straight-line distance to the tables already selected within each route preference. Ties favor the most frequent matching balloon color, then the oldest submission. Teams without coordinates still appear in the manual queue.

When an inflation operator is configured, the St Petersburg (`spb`) picker counts ready balloons by physical color. Ready stock is the opening stock plus confirmed production, less recorded losses and balloons volunteers are carrying or have delivered. Taking a balloon manually also uses one unit. Returning it frees that unit. A partial inflation batch contributes the quantity confirmed by the operator.

The picker chooses rows using the number of requests their ready stock can fill. Within a row it takes the color with the largest remaining stock first. Ties favor colors being inflated, followed by the earliest eligible color in any running station's queue, then distance and submission time. When a color runs out, the picker skips it and continues along the route. If three balloons are ready for a request of five, the volunteer receives three and can add more after the next inflation batch.

The volunteer sees stops in visiting order, starting at the oldest submission and visiting the nearest remaining stop in the current row before switching rows. Each stop shows the problem letters and colors to deliver. Tapping a stop zooms the map. With multiple stops left, **Done** beside a table marks its balloons delivered and removes that stop from the route. Use the batch delivery button for the last table. The batch survives reconnects and can be marked delivered together. Use **Return batch** to put all its undelivered balloons back in the queue in submission order. Taking a regular balloon from the available queue adds its table and color to the same route. Use **Add more balloons** to extend the route by quantity. The web client sends the displayed reservations with batch actions so a stale tab cannot confirm a changed set of balloons.

### Delivery map

Managers can open **Delivery map** (`/delivery-map`) to check deliveries by hall and table. Each dot represents one confirmed delivery, including first-to-solve balloons. Select a table to see counts by physical color and the corresponding problem letters. Striped dots mark balloons without a color. Deliveries to tables without coordinates appear below the plan. The map updates live and has no delivery controls.

## Inflation station

List the operators in `inflation.json` in the config directory passed to `-c`, then restart the server. The demo allows two logins.

```json
{ "operatorLogins": ["operator", "operator2"] }
```

Only approved accounts with an exact, case-sensitive login match can see the **Inflation** tab, open `/inflation`, and use the station API. The server reads the legacy `operatorLogin` field when `operatorLogins` is absent. A missing file, an empty list or a list of blank logins disables station access.

Sign in on separate devices or browser profiles. Each profile remembers its own numbered station across reloads. New stations start paused. In **Settings**, enter the shared St Petersburg opening stock by color once. Count only balloons already inflated before you began using the counter. Confirmed batches add to this stock automatically.

### Preparing balloons on demand

1. Open **Inflation → Preparation** on either station. Operators can start, edit or end a plan at any time, including while the contest feed is loading and after the contest starts. No extra configuration is needed.
2. Set the target for each color, leave unused colors blank and click **Start preparation**. If you want 50 red balloons and 10 are available, the stations will share 40. The first station starts automatically. Press **Resume** on the second station if it is paused.
3. **Preparation** shows the shared plan. Each color starts with the stock available when that color joins the plan. Confirmed batches add to the count and losses can reopen a completed target. A pickup reduces the free stock shown in **Queue** but keeps the progress already made. Edits preserve this progress. Ending a plan and starting a new one counts the current free stock again.
4. Each free station takes unassigned team requests first, then continues preparation. Team batches count toward a matching target. If three red balloons are needed for teams and ten are still needed for the plan, the next assignments are three for the teams and seven for preparation. A larger plan for another color cannot delay those three. Assignments already in hand stay with their operators. If a team needs that color, use **Partial batch** to make the first balloons available immediately.
5. Click **End preparation** to stop planned assignments for everyone. The contest start event and the first solve leave the plan in place. On the original station, confirm the full or partial batch in hand, or choose **Release batch** if nothing was inflated. Unfinished batches remain reserved until resolved. Live requests continue after preparation ends.

Restarting the server preserves the plan, progress and current batches. A fresh database or a contest reset clears the plan. A replay restart also clears the plan.

### Live assignments

The server assigns one color at a time. It compares ordinary solves still waiting for a balloon with ready stock and active reservations for that color. Only teams whose `hall` is `spb` in `custom-fields.csv` enter this queue and the count awaiting color. The delivery page has its own hall selector. First-to-solve balloons are excluded. Solves awaiting a color enter demand when the contest feed supplies it. The queue view shows unassigned demand and reservations across stations.

**Space** confirms the current batch. **Right Shift + minus** releases it and defers the color on this station for the configured number of completed batches. Skipping a preparation batch never delays a team request. Use **Restore now** to end a deferral early. **Partial batch** records the actual count. **Undo** reverses the last confirmed quantity only if the free stock covers the correction. Undoing a live batch releases its automatically assigned successor. Undoing preparation preserves subsequent assignments and recalculates the remaining demand. **Pause** takes effect after the current batch. A reload restores the current reservation, and a settings change applies to subsequent assignments.

**Loss before pickup.** Open **Queue → Available balloons** on either station. Confirm **Write off 1** next to the correct color. The free count drops by one across both stations. The loss is recorded separately from the opening stock. If the remaining supply already covers demand, no extra work is assigned.

**Loss in transit.** The carrier confirms **Lost** on the specific regular SPB balloon in their personal list. This writes off the original color and reopens the request in a single transaction. The other balloons stay with the carrier. Use **Return** only for intact balloons. A loss already reported by the carrier must not be entered again at the station. FTS and other halls have no SPB stock deduction.

The bundled [physical palette](src/main/resources/inflation-colors.json) names the camera colors and maps contest RGB aliases to the same stock. The bundle includes all 15 physical colors and the corresponding contest HEX aliases. An optional `inflation-colors.json` next to `settings.json` replaces this list on restart. If you have an older override, merge its custom entries with the new aliases before starting the contest. A valid unlisted RGB value keeps separate stock, appears as **Not in palette** with its HEX, and produces one warning per problem and shade. Missing and invalid colors wait for assignment. The opening stock should reflect balloons physically available for ordinary deliveries before the contest starts.

For future CV integration, each batch has a stable ID, station, color, UTC start/end times and planned/confirmed counts. The station has an optional camera station ID. The separate observation table accepts the camera's event UUID, station ID, observation time, nullable color and an optional batch reference. A future adapter can deduplicate by UUID and resolve the station, capture interval and palette before associating an observation. Production totals come exclusively from confirmed batches. Camera ingestion is outside this release. The existing `reset-contest` command also clears inflation data.

### Timed demo replay

The [included demo](release-archive/examples/inflation-replay/replay.json) replays 6,064 solves at 728 tables in four halls. Inflation follows the 196 tables in `spb`. Delivery covers all four halls. Use its directory as `PATH` in the commands below. In a release ZIP, the directory is `examples/inflation-replay`.

Run `java -jar balloons.jar -c PATH --demo-replay` to replay the timestamped solves from `PATH/replay.json`. The file uses the same JSON shape as the initial authenticated `/api/balloons` WebSocket snapshot, including contest problems, teams, seats and balloons. Each team's `displayName` and `hall` locate its table. The server scales the original contest times so the last solution arrives at 10:00. All connected delivery and inflation stations share the same clock.

The demo bar shows elapsed time and the number of released solves. **Restart replay** starts the clock at zero for everyone and clears assignments, delivery marks, losses and confirmed inflation from the prior run. Station identities, settings, pause state, opening stock and volunteer accounts persist. Each new server launch also starts a fresh run. Replay uses a separate `h2-replay` database. For a new demo, run `java -jar balloons.jar -c PATH --demo-replay volunteer create LOGIN PASSWORD` once for each login you need (`operator` and `operator2`).
