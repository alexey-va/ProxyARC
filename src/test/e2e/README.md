# Real Velocity acceptance

The `velocity-e2e` CI job builds the actual ProxyARC distribution, starts
Velocity 4.3.1 build 45 with a pinned SHA-256, and exercises its loopback HTTP
listener against disposable MySQL 8.4. Runtime metadata comes from the official
[PaperMC downloads service](https://docs.papermc.io/misc/downloads-service/).

Before and after restart, a Minecraft 26.3 STATUS handshake to `e2e.local`
checks protocol 777, Velocity's advertised version range and the fixture MOTD.
The proxy must update a single PlayerTelemetry heartbeat in MySQL on each boot
without recording any player events for a server-list query. Module startup
errors and abnormal shutdowns fail the run.

The suite verifies a signed MinecraftRating callback, both durable pending
reward components (1,000 Vault coins and 3 tokens), eight concurrent replays,
rejection of an invalid signature, and replay after restarting the disposable
Velocity process. The original vote ID, receipt time and components must already
exist before the replay. A native HotMC multipart callback proves that a second source
produces its own event. Exact SQL counts and component amounts accompany HTTP
assertions. ArcVotes owns and tests delivery to Paper players. RTP, chat and
Limbo sessions require separate client journeys.

Run `./gradlew shadowJar`, then `python3 -u src/test/e2e/run_velocity.py` in the
CI integration environment with `E2E_MYSQL_CONTAINER` pointing at the configured
disposable service. The suite binds Velocity to loopback port 25577 and callbacks
to 25876. Synthetic credentials match only the disposable workflow service;
production configs and environment files are never copied. Logs stay under
`build/velocity-e2e-*`; both test processes are shut down even after failure.

## Limbo forks

The shared `.github/actions/limbo-velocity` action runs from a LimboAuth or
LimboFilter checkout after its shadow JAR is built. It pins LimboAPI 1.2.0,
uses the same Velocity build and STATUS checks, and verifies that the plugin
uses a custom prefix in its reload response after restart. LimboAuth must also initialize its local
H2 database. This checks plugin startup and the server list, without logging
a player in. Only the two proxy logs should be archived from this directory.
