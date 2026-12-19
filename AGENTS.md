# AGENTS.md — ProxyARC (Velocity plugin)

**Architecture canon:** [arc-core/AGENTS.md](https://github.com/alexey-va/arc-core/blob/main/AGENTS.md) — read before structural changes.

## Velocity-only

- **Bootstrap:** `VelocityArcRuntime.installScheduling(server, this)` before `ModuleRegistry.initAll()` in `Velocity.kt`
- **Modules:** Logging, Redis, Config, Network, JoinMessages, PlayerList, Discord, Telegram, Assistant, … — see `InfrastructureModules.kt`
- **Scheduling:** `Tasks.*` only — never import `VelocityTaskScheduler` in feature code
- **Signed chat:** chat mode may derive a logical `!`-prefixed message for
  proxy routing and Discord/Telegram bridges, but must not replace or deny the
  Velocity `PlayerChatEvent`; ARC applies the real CMI prefix on Paper.

## Build & deploy

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home
./gradlew copyShadowJar  # incremental artifact in ztarget/ProxyARC.jar
cd ~/RusCrafting/ruscrafting-ops && ./scripts/mc proxyarc --no-build
```

Run a focused unit test with `./gradlew test --tests '<fully-qualified-test-pattern>' copyShadowJar`
when the change needs it. The full test/check lane is opt-in: `./gradlew build`.

## Runtime configs

`~/RusCrafting/ruscrafting-ops/velocity/plugins/proxyarc/` — `modules/*.yml`, `prompts/chat.txt`

See [`~/RusCrafting/ruscrafting-ops/velocity/AGENTS.md`](https://github.com/alexey-va/ruscrafting-ops/blob/main/velocity/AGENTS.md).

## Dependencies

Use the public `ru.ruscrafting.arc` release pinned by `arcCoreVersion` in
[`build.gradle.kts`](build.gradle.kts). Keep the Velocity `@Plugin` version in
sync with the project version and check `velocity-plugin.json` in the built JAR.
Use `-ParcCoreDir=/absolute/path/to/arc-core` only when a task intentionally
tests coordinated local core changes through explicit composite substitution.
