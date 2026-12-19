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

## Developing integrations

The [Villagers API 6.9](docs/consumer-api.md) is packaged separately in
`build/libs/epicai-villagers-api-0.2.0-SNAPSHOT.jar`. Use it as a compile-only
dependency. See [the innkeeper example](examples/innkeeper) for a consumer.

## License

[GNU General Public License version 3 only](LICENSE) (`GPL-3.0-only`).
