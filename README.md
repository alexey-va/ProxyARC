# ProxyARC

RusCrafting's Velocity plugin for network routing, join flow, messaging,
Discord/Telegram integration, and assistant behavior. Connection filtering is
owned by the network filter plugin, outside ProxyARC.

## Build

Requirements: Java 25 and the checked-in Gradle 9.2.1 wrapper.

```bash
./gradlew copyShadowJar
```

The default build resolves the immutable `arc-core` version pinned in
[`build.gradle.kts`](build.gradle.kts) anonymously from the public RusCrafting
Maven repository. A neighboring core checkout is optional.

For a focused change, run the relevant unit test explicitly, for example
`./gradlew test --tests '*ChannelSyncServiceTest' copyShadowJar`. The copied
`ztarget/ProxyARC.jar` is ready for `./scripts/mc proxyarc --no-build`. To build
and deploy in one command, run `./scripts/mc proxyarc` from the ops repository. Full
test/check is opt-in with `./gradlew build`. For coordinated local core work,
use `./gradlew copyShadowJar -ParcCoreDir=/absolute/path/to/arc-core`.

The production artifact is `ztarget/ProxyARC.jar`.

## Proxy administration

`/proxyarc` and `/proxyarc admin` show the local player count, ambient bot status,
Redis connection, restart state and up to three relevant actions. These summaries
accept the local Velocity console or an active player with `arc.admin`. Existing management
actions retain their previous permissions. The Discord [account commands](docs/discord-identity.md#administration-and-diagnostics)
retain their confirmation and identity checks.

Only Velocity's own console can run or discover `/proxyarc debug`. Its read-only
report shows the running build, ingress role, restart state, roster freshness,
ignore counters, Redis and Discord health, Telegram readiness, portal requests
in flight and telemetry backlog. Redis publication freshness covers 45 seconds
and Discord REST freshness covers 90 seconds. A missing sample is stale.
The report uses existing local state and never sends test traffic.

## Ambient bots

[modules/ambient-bots.yml](src/main/resources/modules/ambient-bots.yml) is
**disabled by default**. When enabled on a proxy, it shows 2–4 fictional
characters to viewers on Spawn and Survival. Set both `min-visible` and
`max-visible` to 6 for six rotating characters. Every 6–13 minutes one
character joins, leaves or swaps with another. The entire cast shares one
9–17 minute chat interval per proxy. Any local player chat or recorded
global chat in the preceding 90 seconds skips that turn.

Each turn has a 50% chance of starting a dialogue instead of a single line.
Each script under `dialogues` contains two or three alternating lines in
`'nickname: text'` format. Only currently visible characters can participate.
The least recently used eligible script takes priority. If none fits, the cast
uses a single line. Set `dialogue-percent` to 0 to disable dialogues. Catalogs
without that key keep their original single-line behavior.

Replies follow 10–20 seconds apart. Player chat, a missing speaker, an empty
audience or a delayed timer can interrupt the exchange. A viewer who missed
a line or switched servers will not receive the rest. No chat is replayed.
Optional interjections listed in `rare-prefixes` share a one-hour cooldown
per running proxy. During the cooldown the rest of the line still appears.

Tab shows `[бот] Ранг Ник`. Chat shows `[бот] Ник › реплика` with the rank
on nickname hover. Display names, rank titles and lines are plain text. The
label is fixed. These entries never create accounts, grant permissions, occupy
server slots or enter server-list counts, presence, player chat history,
Discord or Telegram. The module leaves tab slots to real players first and
suppresses names already in the local roster or the viewer's listed profiles.
A secondary proxy cannot detect a name present only on the primary and absent
from that viewer's list. Event isolation, ignore-all and the client's chat
visibility are respected.

The plugin copies the bundled catalog to `plugins/proxyarc/modules/ambient-bots.yml`
on first start. Apply changes with `/proxyarc reload`. Disabling the feature
stops its timer and removes its own rows. If TAB cleanup still fails after one
retry, debug reports `ambientBots=cleanup`. Run `/proxyarc reload` again after
TAB recovers. No messages are sent while cleanup is pending.

Invalid timing or character data in an enabled catalog stops the feature
until corrected and reloaded. Use
`/proxyarc admin` for the switch state and the local console's `/proxyarc debug`
for the active nicknames, viewer count, deliveries and errors. `fullTabs` counts
viewers with the entire active cast listed in Velocity at the latest refresh.

## Vote callback ingress

`modules/votes.yml` owns a separate loopback-only HTTP listener for four exact
monitoring callback routes. The listener is disabled by default, has bounded
workers, request queues and bodies, authenticates every provider contract, and
persists an idempotent event to shared MySQL before returning success. Provider
and MySQL secrets are read from `plugins/proxyarc/.env`; the tracked YAML never
contains them.

The public TLS proxy may forward only these paths to the dedicated listener:

- `/callbacks/minecraft-rating`
- `/callbacks/hotmc`
- `/callbacks/monitoring-minecraft`
- `/callbacks/gamemonitoring`

The callback module does not expose or register metrics. ProxyARC's older,
explicit metrics module is independent from vote ingress.

## Join and leave announcements

`modules/join-messages.yml` is the network source of truth for default
announcements and the selectable phrase catalog. Each phrase owns its stable
id, MiniMessage text, GUI material/custom model data, optional permission, and
rank label. ProxyARC publishes the validated catalog to Redis; Paper ARC keeps
only GUI chrome locally and fails closed when the catalog is unavailable.
The first accepted join is always announced. Repeated joins and leaves require
`arc.join-message.repeat`, captured when the session starts for both events.
Minecraft announcements exclude backends in
`delivery.minecraft-excluded-servers`. Discord and Telegram
receive the same announcement only when the player has
`arc.join-message.external`; the permission is captured when the session starts
so its matching leave event follows the same delivery policy.

Selected phrases are filtered by their effective catalog permission and
`arc.join.message.custom` for personal templates. These phrase permissions are
captured separately from the actual login and disconnect player connections;
leave selection never resolves an already disconnected player by name. If no
permitted selection remains, the normal network default is used. Paper ARC owns
persisted selection cleanup and keeps the personal library intact when access
is lost; ProxyARC remains a read-only consumer of those preferences.

## Telegram channel

Telegram can bridge Minecraft and Discord chat topics, translate verified mentions and formatting, link the same Minecraft identity to both platforms, and mirror Discord general messages into a public information channel. Channel metadata and posts are managed through deny-by-default ops endpoints with exact chat allowlists and mutation confirmations.

Discord and Telegram game messages share `chat/ExternalChatRenderer.kt`.
It resolves LuckPerms prefixes asynchronously using only the verified linked
Minecraft UUID, including offline players. Unlinked display names never grant
a prefix. `modules/chat-style.yml` owns their global-chat nickname and body
palette and the same nickname-derived hue variation as Paper ARC's
`ChatMessageColorizer`; keep its amplitude aligned with Paper
`modules/chat-mode.yml`. Existing service glyphs and Discord reply/link styling
stay in the channel templates. User names and bodies remain literal text.
Style settings are read on each message through the reloadable config cache.

Regression checks: `./gradlew test --tests ru.arc.chat.ExternalChatRendererTest
--tests ru.arc.discord.DiscordChatConfigTest --tests ru.arc.telegram.TelegramBotTest`.

## Website portal bridge

The optional portal bridge mirrors both fixed chats, online presence, and the
existing Discord/Telegram identity links to the website without creating a
second link command. It also drains authenticated website messages from the
portal outbox into Minecraft, Discord, and Telegram.
See [`docs/portal-bridge.md`](docs/portal-bridge.md).

Setup, permissions, configuration and request contracts are documented in [docs/telegram-channel-ops.md](docs/telegram-channel-ops.md).

Minecraft staff moderation, private Discord spy channels and Telegram direct-message
commands are documented in [docs/staff-bridge.md](docs/staff-bridge.md).
