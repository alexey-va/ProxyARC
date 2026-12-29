# Portal bridge

`PortalBridgeModule` is a bounded bridge between Velocity and the RusCrafting
portal. Existing Minecraft, Discord and Telegram ingress never waits for portal
HTTP. The reverse path polls a durable portal outbox asynchronously.

It publishes:

- normalized game and community chat messages as they enter their existing
  bridges;
- online-player snapshots used for cabinet presence and playtime;
- complete Discord and Telegram identity snapshots sourced from the existing
  `/verify discord` and `/verify telegram` stores.

An authenticated portal session whose account has a Minecraft UUID may enqueue
one-line messages. ProxyARC validates every pulled record again, routes the game
channel to Minecraft plus Discord and Telegram, and routes the community
channel only to Discord and Telegram. It acknowledges an outbox row after all
required local sinks accepted it. A lost acknowledgement can cause an
at-least-once duplicate after recovery; it cannot silently mark an undelivered
message complete.

Existing players link Discord or Telegram through the usual in-game `/verify`
flow. For a new LimboAuth account created with OAuth/OIDC on the website, the
same authenticated `POST /api/v1/integrations/identities` can also import the
verified pair into the corresponding bot store. An active handler sends
`acceptSignups: true`. An applied response may contain up to 32 `signups` in
the identity row format. Older responses containing just `applied` still work.

ProxyARC checks the provider ID and the offline UUID of the exact registration
name, then commits new pairs under the same lock as verification and unlink.
Existing provider IDs, Minecraft UUIDs and names are never reassigned. The next
ordinary snapshot confirms the stored pair. Each bot keeps up to 32 unconfirmed
receipts in its existing identity file. Older files start with no receipts.
Unlink or recovery before confirmation marks that receipt for delivery as
`signupRevocations` with `providerUserId`, `minecraftUuid` and `unlinkedAt`.
The same rule applies if a matching in-game verification raced the first offer.
A prior unlink found in the audit supplies its original time. A conflicting
local account or name cancels only the proposed pair at the time of detection.
Receipts survive audit rotation. Only an applied snapshot with a `signups`
array can retire the receipts it sent. At 10,000 links, further signups wait for
room in a complete snapshot. Import sends no message and leaves Discord roles
to the usual reconciliation process.

Configure `modules/portal-bridge.yml` with the public portal base URL and the
same secret as `PORTAL_BRIDGE_TOKEN`. Prefer the `PORTAL_BRIDGE_TOKEN`
environment variable on Velocity and keep the production token outside tracked
configuration. Identity snapshots run every 30 seconds and outbound chat polls
every 2 seconds by default; stale
snapshots are rejected by the portal using their `capturedAt` timestamp.

The publisher has a strict in-flight limit and request timeout. Saturation or a
portal outage drops only the inbound portal copy and logs a bounded warning; it
never interrupts chat, verification, or player connections. Outbound pulls do
not overlap and leave rejected or unavailable deliveries pending for retry.

## Skin selections

Enable `skins.enabled` together with SkinsRestorer. A verified wardrobe save
marks the UUID for a fresh read on the five-second skin worker. This includes
presets, nicknames, URL uploads and clears. No gameplay thread waits for the
website. The worker coalesces changes and reads up to 12 dirty profiles, 16
profiles requested by the site and four cabinet jobs per poll. The first
poll also asks for recent previews, with bounded retries when SR is starting.

The same authenticated bridge sends the current Mojang texture ID and model
or an explicit empty selection to `POST /api/v1/integrations/skins/current`.
Do not forward links or signed properties. Treat a missing property as
unavailable. The site requests reconciliation on each open panel, so a missed
notification heals even after a proxy restart. The worker checks the earlier
texture and any more recent in-game save before committing a queued upload.
Only a cabinet-owned selection can be reset from the website.

Deploy the portal with migration 015 first. Check the proxy's startup summary
for the recent profile count, then verify the current selection on the
account page. The portal and proxy must keep synchronized clocks.
