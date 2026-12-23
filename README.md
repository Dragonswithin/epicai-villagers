# EpicAI Villagers

EpicAI Villagers gives villages residents with professions, schedules, trade,
patrols and relationships. Villages form around beds. [EpicAI-Core](https://github.com/Dragonswithin/epicai_core)
handles bodies, navigation, inventory and physical actions.

## Build and test

Use JDK 25, Bash and `flock`. From a common parent directory:

```bash
git clone https://github.com/Dragonswithin/epicai_core.git
git clone https://github.com/Dragonswithin/epicai-villagers.git
(cd epicai_core && ./gradlew jar apiJar)
cd epicai-villagers
scripts/run_gradle_serial.sh build
```

Set `EPIC_AI_CORE_ROOT` for a different Core checkout. The script uses Core's
Paper version and expects one Core API jar under `build/libs/`. Set
`EPIC_AI_API_JAR` to an absolute path to select a specific API jar.

## Install

On Paper 26.3 build 277, install the Core runtime and
`build/libs/epicai-villagers-0.2.0-SNAPSHOT.jar` in `plugins/` and restart.
Villagers requires Core API 3.52 or a later 3.x minor. Review the
[configuration](src/main/resources/config.yml) and run `/epicaivillagers status`.

Residents keep their default appearances. To build with custom skins, supply
`src/main/resources/skins/villager-skins.yml` before building. The `skins` list
accepts entries with `id`, `family`, `gender`, `model`, `mineskin`, `texture`,
`value` and `signature`. See the [catalog parser](src/main/java/ai/epic/villagers/population/VillagerSkinCatalog.java)
for the supported profile format.

## Park and unpark residents

`/epicaivillagers park` takes every resident out of the world, for example for
maintenance. The villages stand empty, also over a restart, until
`/epicaivillagers unpark` puts the same residents back where they stood.

**What a `park` loses.** Residents get their goods back as EpicAI-Core records
them: kind, amount, wear, enchantments, name, potion type, dye and armor trim.
Every other detail of an item is lost for good. An enchanted book comes back
without its enchantments, a container such as a shulker box comes back empty,
and a written book has no text. What players had asked of residents ends, such
as an order or a hire.

A resident can stay missing after an `unpark`, for example because there is no
safe spot where it stood. Its bed and goods are kept, and while a player is
online it is tried again, at least every 10 minutes. After about an hour of
failed tries it can also come back at its own bed. `/epicaivillagers park status`
names it and the place it returns to, so you can make room there.

## AI tools

While the server runs, an AI assistant on the same computer can ask the plugin
who lives in a village, what a resident is doing and why it waits. If you allow
it, the assistant can also switch the residents' activity log, give up a village
and pardon a player.

**The tools are off until you switch them on.** Set `ai-tools.access` in
`plugins/EpicAI-Villagers/config.yml` and restart the server:

| `ai-tools.access` | What an assistant may do |
| --- | --- |
| `"off"` | Nothing. This is the default, also when the word is missing or unknown. |
| `"read"` | Use the reads below. |
| `"full"` | Use the reads and the changes below. **Two of the three changes cannot be undone.** |

A `config.yml` from an earlier version lacks this setting, and updating the
plugin does not add it. Put these lines at the end of the file:

```yaml
ai-tools:
  access: "read"
```

**What an assistant learns about your players.** Answers say where villages,
beds and residents are. A village's ID is itself the world and block of one of
its beds. The saved records of a village hold player IDs: whom its residents
have met, whom they like or dislike and whom they owe something. The plans of
`forget_village` and `pardon_player` name players, with what they are owed or
what a village holds against them. No answer says where a player is. Nobody in
the game is told that an assistant asked. An assistant whose model runs on
somebody else's computers sends the answers there, so switch the tools on only
if that is all right for you and your players.

### Reads

| Read | What it answers |
| --- | --- |
| `status` | The plugin version, the Core API found and required, the database, whether residents are directed now or why not, how many villages, residents, alarms and replacements owed there are, and which residents could not come back yet after `/epicaivillagers unpark`. |
| `villages` | Every village: ID, name, world, position, population, replacements owed, alarm, and whether it is awake or why not. |
| `village` | One village: residents by role, beds that are gone, what its loaded chests hold, food and fields, alarm, and open work on buildings, ground, farm plots, pits, wall and tools. |
| `residents` | Residents, also of one village or role: role, village, what each does now, which task has it, and who is dead or missing. |
| `resident` | One resident: bed, body, activity, plans, food, wants, what it carries, and why it waits: each rule, the value it saw and what would satisfy it. |
| `replacements` | The residents who died or whose body was lost: who will come, where, and the rule that holds each. |
| `village_records` | What the plugin's database holds for one village: how many rows in each table, or the rows of one table. `/epicaivillagers dump` writes the same rows to a file. |

No read changes anything or loads a chunk. An answer names what it could not
read, such as chests in unloaded chunks.

### Changes

| Change | What it does | How to undo it |
| --- | --- | --- |
| `set_activity_log` | Switches the lines in the server log that say what each resident starts, finishes and waits for, also for the next starts, like `/epicaivillagers activity-log`. | The same with the other value. |
| `forget_village` | Gives up a village, like `/epicaivillagers forget`. Its residents leave for the nearest other village, its beds take nobody any more, and its saved records are deleted at the next start. No block changes. | **Not at all.** Residents who cannot travel are removed for good with what they carry, and what they owe players is dropped: those with nowhere to go, the dead, those without a body, as after `/epicaivillagers park`, and a trader on a trip. `/epicaivillagers forget restore` only frees the beds. |
| `pardon_player` | Clears every warning and hostility that the villages hold against a player, like `/epicaivillagers hostility pardon`. | **Not at all.** |

Calling one of them changes nothing yet. The assistant gets a plan that says what
will be different, what that replaces and how to undo it, and applying the plan
is a second step. It is refused if anything the plan shows has changed since.
The plan of `forget_village` counts everyone and lists up to 50 residents, 50
replacements and 50 debts, first those who are removed for good.

If nothing can undo a change, its plan says `permanent`, and applying it does
nothing until the assistant confirms that too. The plugin cannot see whether you
agreed, so have your assistant's program ask you before each `plugin_apply`. Each
change that was made is a line in the server log, with the state it replaced.

No tool gives a resident items or puts it somewhere. The other commands stay
commands: an assistant can read what they change and propose one, but it cannot
run them.

### Connect an assistant

The plugin's jar is also the program that an assistant starts to reach the
running plugin: an MCP
([Model Context Protocol](https://modelcontextprotocol.io)) server on standard
input and output. It opens no port. With Claude Code, for example:

```bash
claude mcp add epicai-villagers -- java -jar /path/to/server/plugins/epicai-villagers-0.2.0-SNAPSHOT.jar mcp
```

Other assistants take the same command in their MCP settings. It needs Linux or
macOS, the Java version that runs the server, and the system account that runs
the server. The assistant gets three tools: `plugin_tools` lists the operations,
`plugin_call` reads or plans a change, and `plugin_apply` makes a planned
change. So you can allow the first two for good and be asked each time for the
third. To test the connection, run the `java` command with `check` in place of
`mcp`.

The file name holds the version, so the command changes with an update unless
you rename the file. The running plugin decides what is allowed, and no tool can
change `ai-tools.access`. The program reaches it through `ai-tools.sock`, a
private file in the plugin's folder that is there while the server runs with the
tools on.

## Developing integrations

The [Villagers API 6.9](docs/consumer-api.md) is packaged separately in
`build/libs/epicai-villagers-api-0.2.0-SNAPSHOT.jar`. Use it as a compile-only
dependency. See [the innkeeper example](examples/innkeeper) for a consumer.

## License

[GNU General Public License version 3 only](LICENSE) (`GPL-3.0-only`).
