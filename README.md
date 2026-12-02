# Telekinesis Amethyst (Paper 26.2 or newer plugin)

Plugin version of the Telekinesis datapack.

## Build
Needs JDK 25 and Maven.

    mvn package

The jar is `target/TelekinesisAmethyst-1.0.0.jar`. Put it in your server's `plugins/` folder
(Paper 26.2 or newer, Java 25) and restart. Remove the datapack first so the two don't both run.

No Java? Push this folder to a GitHub repo; the included workflow builds the jar
(Actions tab -> Build plugin -> download the artifact).

If Maven can't find `paper-api`, edit `paper.api.version` in `pom.xml` to the latest 26.2 build.

## Use
- `/telekinesis give` gives the Telekinesis Amethyst (only players listed in `owner-names`).
- Hit a mob or player within 5 blocks holding it to grab them.
- Look around to move them. They are frozen and blinded.
- Hit the held target with the amethyst: each hit fires ONE sonic shriek (10 damage + Wither 5s). 1 hit = 1 shriek.
- Right click: launch them away from you (no automatic shrieks; the launch itself deals no damage).
- Sneak: release without launching.
- Cooldown: 10 seconds from the moment you grab. You have 10 seconds to hit the held target
  (one shriek per hit); after that it launches automatically.
- Targets are never moved into or through blocks (no dragging underground or through walls).

Settings are in `plugins/TelekinesisAmethyst/config.yml`; `/telekinesis reload` reloads them.
