# Villagers Consumer API

`ai.epic.villagers.api` is the only Villagers surface a consumer such as EpicAI-Minds may compile against. It
ships alone in `build/libs/epicai-villagers-api-<version>.jar`, which never goes in a server's `plugins/`
directory. The current generation is Villagers API 6.9 (`VillagersApiVersion.CURRENT`). A consumer checks the
running generation with `VillagersApiVersion.supports` before using a newer call. At runtime Villagers requires
EpicAI-Core API 3.52 or a later 3.x (`VillagerCoreContract.REQUIRED_API`). The sections below describe each
generation's additions, newest first; Core versions named inside an older section are what was required when
that generation was written.

### Last firsthand home storage observation in API 6.8

`residents().homeStorage(actorId, identityId)` is a server-thread-only read of the current
character's last complete look into its own original home chest. A successful
`VillagerHomeStorageObservation` contains `actorId`, `identityId`, `observedAt` and
`itemCounts` (canonical material keys summed over all 27 slots). A successful empty map
means the owner observed an empty chest; `UNAVAILABLE` means unknown. A partial or
unavailable native read keeps the preceding complete dated observation. The historical
observation survives an ordinary restart, is unavailable after known claim/home loss or
character replacement, and gives no current stock, shared-supply access or trade authority.
The read scans no container and exposes no position, slot, custom item text or component.
Only Core's protected within-reach container read, bracketed by the original-placement
checks, records a new observation. Other residents' and players' containers are excluded.

Personal storage uses Core 3.42's bound single-chest placement and exact keyed transfers;
same-material replacement and double-chest merging fail closed. The operator's read-only
`/epicaivillagers storage <resident name>` reports the internal original claim and active
movement without starting work.

The existing hold status reports `threat_flight` with zero grace on the original held actor
when Core starts a genuine threat-flight episode. The ended status retains the reason for
Minds. New holds return the current emergency refusal while the resident is fleeing or the
village remains alarmed.

### Joining a resident conversation in API 6.5

Minds can call `encounters().join(holder, originalEncounterId, clickedActor, playerId, maxTicks)`
after the player explicitly approaches a resident in an ongoing spoken conversation. The owner
checks the original characters and loaded bodies, the player's hearing distance to each, both
active holds, and current village duty and alarm state. Trade encounters are private. A successful
result gives the player's unique join ID and expiry. Either original resident may be addressed
through this membership. `joinStatus` rechecks eligibility, `renewJoin` extends only that player's
interval, and `leaveJoin` releases that player's original token. All four calls require Minds'
holder and the server thread. Each seat expires at the ordinary configured conversation cap,
measured from the encounter start. The original encounter's `endsTick` retains its resident-only
schedule. Once the last player leaves, the pair resumes that schedule or finishes if it has elapsed.

The operator can read `/epicaivillagers meet status [encounter UUID]` to see both original actor
and hold IDs, their current active flags and the total number of valid participants. Reading
the status leaves the expiry untouched.

### Village store sales in API 6.4

The original merchant receipt exposes `source()` as `RESIDENT_CARRIED` or `VILLAGE_STORE`.
Stored API 6.3 receipts read back as resident-carried. Their original operation, settlement
time, paid bill, returned output and encoded bytes are preserved. A consumer checks the
request offer for actual store-window availability independently of this receipt schema.

An available `SELL_FROM_STORE` on the current buyer/resident offer accepts a
`SellFromStore(storeGives, playerGives)` through `requests().openMerchant(request)`. The
seller first withdraws the proposed result from its village’s eligible chest or chests.
Villagers rechecks village needs before each withdrawal and again before the result take.
All funded units must share the same native item components. An unsold or partial lot returns
to its original chests. A completed sale sends only its paid price to the first chest in that
original plan. Core separately returns the player’s excess. After an interruption Villagers
observes the original physical keys and opens no replacement offer. A conflicting or uncertain
physical record puts that original order into review. Operators can run `storelot <resident>
<online buyer UUID> <item>` to read the scoped `store_service` refusal or availability and the
current purchasable lot before opening a conversation.

### Resident-carried sales in API 6.3

The Minds holder reads the request offer and judges its exact goods proposal through the resident
quote. A listed TRADE accepts proposals. The seller must have the actual goods to spare, and the
appraiser checks the original bill, current hunger and relationship again at the result take.
`requests().openMerchant(request)` completes with SUCCESS and the original session UUID only
after Core installs its one-recipe native menu. Ordinary chat and opening the window move no
items. A result click authorizes the displayed inputs and output once. A hunger-premium food
purchase retains its original uncounted market treatment.

Minds reads `events().replayMerchants(holder, after, maxResults)` on the server thread and saves
the page cursor after recording every original operation. Each deed contains the original player,
resident character and actor, native body and world, Core settlement time, exact player-paid lines
and one player-received line. Gift and sale histories have independent source IDs and cursors.
The same physical operation can arrive through Core's completed-exchange history. De-duplicate
it by operation UUID and compare original facts before advancing. A later deposit return has
a separate operation and never changes the paid bill.

### Physical player gifts in API 6.2

Minds calls `requests().giftAvailable(holder, actor, character, player)` on the server thread
for a nearby resident. Both a player's sneak-right-click and their explicit gift-menu request
can call `openGift` with those same arguments. Its completion reports SUCCESS with the
Villagers session UUID only after Core confirms the native nine-slot window was installed.
Ordinary right-click starts a conversation. Uncertain or refused opens are never a delivered gift.

The player and current bound resident must be within 4.5 blocks in the same world. Villagers
rechecks the original character, body, duty, alarm, work and engagement at authorization.
Another player's conversation, a park, combat, or an outstanding physical claim prevents
opening. Core alone transfers eligible deposited slots on an explicit player close and
returns overflow and the player's cursor. Confirmed accepted items are replayable while a
separate pending return is still in progress. Receipt reads after restart use the original
session and physical act. They never issue another transfer.

### Private gift receipt replay in API 6.1

Minds reads `events().replayGifts(holder, after, maxResults)` on the server thread with
its existing holder key. Keep the gift source UUID and sequence together in a separate
consumer cursor. An empty cursor starts with retained private gift history, including
deliveries made while the consumer was offline. Each receipt identifies the original
physical operation, gift session and close event, player, resident actor and character,
bound body, world, acceptance time and exact delivered item quantities. Only the original
parties' private memory consumes this stream.

Persist memory by the operation UUID and acknowledge the page after every positive receipt
and any declared history gaps have been handled. A successful page can identify a replaced
source, missing retained history, a previous unconfirmed writer or an unconfirmed append.
An unavailable response leaves the cursor in place. Gift rows are kept past the public
event replay window and are discarded when the original world is explicitly replaced.
The producer requires a confirmed native gift settlement.

How a dependent plugin such as EpicAI-Minds reads Villagers-owned characters, learns
when they change, holds one still for a conversation, asks one to act for the
player talking to it, learns when two of them stop to talk to each other, and has one say a line
over its head. The surface is the
`ai.epic.villagers.api` package, which is self-contained: every type its records
and methods expose lives in it or in `ai.epic.core.api`. Everything else in the
plugin jar is implementation and may change without notice.

## Resolving The Service

Depend on `EpicAI-Villagers` in `plugin.yml`, compile against the exact
`epicai-villagers-api` artifact (see "Compile Artifact"), and resolve the root from Paper's ServicesManager
after Villagers enables:

```java
RegisteredServiceProvider<EpicAiVillagersApi> registration =
    server.getServicesManager().getRegistration(EpicAiVillagersApi.class);
EpicAiVillagersApi villagers = registration == null ? null : registration.getProvider();
if (villagers == null || !villagers.apiVersion().supports(new VillagersApiVersion(6, 0))) {
    // disable: Villagers is absent or incompatible
}
```

`VillagersApiVersion` is independent of the EpicAI-Core API version. Since 2.20 what things are worth is EpicAI-Core's
economy service (`EpicAiCoreApi.economy()`, Core API 2.120), which a consumer reads from Core; Villagers serves no price
catalog.

At that generation the runtime required Core API 3.31 (original pending cell growth cancellation on an accepted player seed edit; 3.30 durable component-bound container transfers; 3.29 original merchant market participation; 3.28 actual Enderman focus; 3.26 native gift custody and its original source receipts;3.23 captured label visibility/UTC expiry/body-world revision cleanup;3.21 complete native growth-envelope reads;3.20 typed caller-keyed tree felling). Its public GO_TO producer persists the full original
physical goal, character/body/world, key, material purpose and absolute expiry before granting
carried-boat use. Unknown reply/restart history retains REVIEW and revokes permission; navigation
keys are not a durable Core admission lookup, so it never resubmits or chooses a replacement key.
Only an exact known non-REVIEW terminal root can close the intent, without implying any boat was
returned. Other keyed producers require a confirmed loaded-only grant before submitting.
No boat is supplied or procured by this policy. These travel rules do not change the Villagers public request shape.

Autonomous forestry uses Core's typed whole-tree service with a full durable root intent and
original request ID. Public ground columns are discovery hints, never physical permission.
Exact native drops remain world items until ordinary pickup/transfer receipts prove their movement;
there is no stock credit from a felling count. Only exact complete felling evidence can admit a
replant bill, and unknown grown-tree clearance still withholds planting. This changes no public
Villagers request or event shape.

Its four craft producers persist the full
task and caller key before Core submission. Missing or uncertain completion evidence
keeps the original task and player materials reserved; it never authorizes a replacement
key, stock-based completion or refund. Exact native receipts supply all output accounting,
with receipt usage and obligation changes committed together. This changes no Villagers
public request shape or price/consent rule.

### Compile Artifact

`build` (or `apiJar` alone) writes `build/libs/epicai-villagers-api-<version>.jar`,
a compile-only jar with no `plugin.yml`, no runtime classes, and no Core classes;
never install it in `plugins/`. It holds
`ai.epic.villagers.api` only; `verifyVillagersApiJar` fails the build when the
jar would reference any other Villagers class.

Core evidence a consumer wants beyond this (health, hunger, inventory,
perception) comes from `EpicAiCoreApi` using the `ActorId` a profile carries.

## Identity Model

| Key | Lifetime | Use it for |
| --- | --- | --- |
| `OwnerKey` / `bedSlotKey` | the bed slot | population reservation |
| `ActorId` | the bed slot (derived from the owner key) | the body: Core reads, engagements |
| `identityId` | one character | memory, relationships, personality |
| Paper entity UUID | one spawned body | mapping a clicked mannequin to a resident |

A resident's body dies, Villagers removes the dead actor, and a replacement is
ensured under the same owner key, so the actor id persists while the character
behind it changes. Memory consumers key a person by `identityId` and treat
`DIED` as terminal for that identity.

## Resident Lookups

`VillagerResidentService` (server thread only; off-thread lookups throw
`IllegalStateException`):

- `residents()` and `residentsOf(villageKey)` list roster profiles ordered by
  bed slot. The village key names a village of beds within 80 blocks of one another, is shared by every
  resident of that village, and is fixed once given (since 3.12): it stays as beds join or leave.
- `byActor`, `byIdentity`, `byOwnerKey` read the durable roster, so they resolve
  residents whose bodies are unloaded.
- `byEntity(entityUuid)` asks Core which actor the mannequin is bound to
  (`actors().byProviderKey`) and maps it to the roster, so a body resolves from
  the moment Core reports it live.
- `activity(actorId)` joins the latest complete reconciliation with the
  coordinators: lifecycle state, body presence, entity UUID, last position,
  daily phase, guard duty, occupation, bed state (`inBed` is true while Core
  reports the resident lying in its own bed), and the active engagement.
  Occupations, first match wins: `ABSENT`; `FLEEING`, `FIGHTING`, and
  `ESCAPING_HARM` while Core's survival reflexes have the body (a threat
  flight, a guard's fight, or escaping harm or drowning); `ENGAGED`;
  `SHELTERING` (gone home out of the rain, or while the village's alarm is up
  for a raid or a siege); `PATROLLING`; `WORKING` (a crop
  farmer tending its field, a forester in the woods, or a livestock keeper
  with its herd); `VISITING` with the feature kind it is walking to
  or pausing at; `WALKING_HOME`; `RESTING`; `IDLE`. `UNAVAILABLE` codes:
  `resident_capture_incomplete` (no complete pass yet),
  `resident_not_observed` (no live body in a loaded world), `resident_replacing` (since 2.4: a
  death replacement is completing in the bed slot; `byActor`, `byEntity` and `byOwnerKey` may
  still return the dead character's profile for those few seconds, so check `activity` before
  talking),
  `villagers_runtime_not_started`, `server_thread_required`.

`VillagerResidentProfile` is Bukkit-free and safe to carry to background work.
`VillagerScheduleCatalog.description(kind)` turns a rhythm into prose for a
prompt, and `professionDisplayName()` gives the label shown over the body.

### Wishlists

`wishlist(actorId)` (since 2.1, server thread only) lists what a resident wants
and needs and does not carry, needs first. Villagers supplies nothing (the maintainer,
2026-10-23); residents get items from each other, and a consumer may give them
too. Each `VillagerWish` has a `kind` (`NEED` or `WANT`), a `purpose` (`WEAPON`,
`AMMUNITION`, `ARMOR`, `TOOL`, `LIGHT` since 2.2, `FOOD`, `BUILDING`), the `accepted` items,
preferred first (`preferred()`, the stone or simplest version a village makes),
`wanted` and `held` counts (`missing()` is the difference), and a short English
`reason` such as "a guard needs a sword". Every resident needs 4 food items and
wants 16; a guard needs a sword and wants a shield, a bow or crossbow, 32 arrows,
each piece of armour and a torch for the night; a crop farmer needs a hoe, a miner a pickaxe, a
shepherd or a weaver shears; a forester wants an axe. The lists refresh every 200 ticks from
Core's inventory. Failures match `activity`: `resident_not_found`,
`resident_capture_incomplete`, `resident_not_observed`,
`villagers_runtime_not_started`, `server_thread_required`.

## Villages

`village(villageKey)` (since 2.4, server thread only) says what Villagers knows of a village
now, so a consumer can scope what that village's residents plausibly know. Take the key from
`VillagerResidentProfile.villageKey()`. A village has a name only once a consumer stored one
(`name()`, since 2.14, below). A resident's arrival time is
the profile's `createdAtMillis` (wall clock); a replacement gets its own.

- `center()`, `radiusBlocks()`, `heightBlocks()`: the extent is the area the village's guards
  defend, a cylinder around the center at least 48 blocks in radius and 24 up and down, grown
  so every resident's bed lies 8 blocks inside. `contains(position)` answers "in town". The
  center comes from the latest reconciliation (`capturedTick()`, at most 40 ticks old).
- `places()`: the surveyed features in kind order, each nearest the center first: the bell
  (`MEETING_WELL`, "the village bell"), workstations and storage, labeled by their block ("a
  smithing table", "a barrel"), each at its block. Then a `HOMESTEAD` for every recorded
  resident of the village, at its bed, labeled "Ada's home", with `ownerIdentityId()`. Features
  come from Villagers' own survey, refreshed about once a minute per village, so a new workstation can be
  missing for a while. Homesteads include residents whose bodies are unloaded.
- `gatherBuilding()`: the middle of the building the village gathers in when its alarm is up,
  if one was chosen. `alarmed()`: whether that alarm is up now.
- `name()` (since 2.14): the name a consumer stored for the village, empty when none is set.

### Village Events

`events().subscribeVillages(listener)` (since 2.4) delivers `VillagerVillageEvent`s on the
server thread. From API 6.9 a separate village writer commits captured facts and a later host tick
adopts them, then invokes listeners. Replay sees the most recently adopted confirmed positions.
A full queue or failed write leaves an explicit gap on recovery. `replayVillages(Optional<Cursor>,max)`
returns confirmed immutable publications from a separate durable source and sequence, retained across
restart. Capture a page on the server thread; persist its accepted facts/gap disposition and complete
historical-recipient memory writes before acknowledging the cursor. UNKNOWN member or killer-profile
facts never authorize looking up today's roster. Explicit historical gaps are not current uncertainty;
UNAVAILABLE returns no page and authorizes no cursor advancement. Retention is256 journal positions,
not long-lived village history: Minds owns that history/memory.

- `ALARM_RAISED`: three or more threats its residents see are inside the village, or a vanilla
  raid is under way in it (`raid()` true). Residents shelter and guards take their posts.
- `ALARM_ENDED`: the alarm is down again (it holds 1,800 ticks after the last threat count that
  raised it, and for a raid until the raid ends), or Villagers stopped or parked its residents,
  or no resident of the village is observed any more.
- `FEATURE_ADDED`: Villagers' survey (about once a minute per village) found a bell, workstation,
  chest or barrel it had not seen in the village. `place()` carries its kind, block position
  and label, as in the snapshot.
- `FEATURE_LOST`: a feature it had seen is gone; its block is loaded and no longer that feature.
  `place()` is the feature as it was first seen. A feature in an unloaded chunk is not reported
  lost.
- `NAMED` (since 2.14): a consumer set, replaced or cleared the village's name. `name()` is the
  name now stored, empty after a clear. Setting the same name again publishes nothing.
- `VISITOR_ARRIVED` and `VISITOR_LEFT` (since 2.15): a travelling trader from another village
  arrived in this village, or left it. `villageKey()` is the host village and `visit()` the
  trader's trip as it then stood ("Travelling Traders").
- `HOSTILE_KILLED` (since 3.10): a resident of the village killed a hostile mob, a guard at its post or anyone sent
  to fight. `kill()` is a `VillagerKill(identityId, entityTypeKey, worldId, x, y, z)`: the resident's character, the
  mob's Minecraft type and where it fell. From Core's `actor_killed` (Core API 3.6), which names an actor's blow or
  arrow; a death by fall, fire or lava after a knock names nobody and is not told, nor is a kill of anything but a
  hostile mob.

The first survey of each village in a server process is its baseline and reports no features,
so a restart does not announce the whole village again, and changes made while the server was
down are not reported. Homesteads are resident events: `RECORDED` when a new bed gets its first
resident, `REMOVED` when a bed's roster row goes without a successor. Who built or broke anything is CoreProtect's, through EpicAI-Core.

Failures: `NOT_FOUND village_not_found` when no observed resident lives in the village,
`INVALID village_required`, and `UNAVAILABLE` with `resident_capture_incomplete`,
`villagers_runtime_not_started` or `server_thread_required`. Who placed blocks or built a house
is not Villagers' knowledge: ask CoreProtect through EpicAI-Core, using the extent above.

### Village Names And Description

`villages()` (since 2.14, server thread only) is `VillagerVillageService`. Villages are named by a
model, once, on the consumer's side ("A model writes them"); Villagers stores the
name and gives the model plain facts to name by.

Names:

- `setName(holder, villageKey, Optional<String> name)` stores, replaces or (with an empty optional)
  clears the name and returns what is now stored. Only `epicai-minds`
  (`VillagerVillageService.HOLDER`) may call it.
- A name is trimmed and must then be 1 to 32 characters (`MAX_NAME_LENGTH`) of plain text: no
  control characters, line breaks or invisible formatting characters.
- `name(villageKey)` reads it; so does `VillagerVillageSnapshot.name()` on every village read.
- Villagers keeps the name in its database by village key. It survives restarts and parks, and an
  unloaded village keeps it. It is dropped when none of the village's beds is recorded any
  more.
- A village's key is the lowest bed-slot key of the beds Villagers first saw of it, and since 3.12 it is
  fixed: each bed keeps the key it was given, a new bed takes its nearest kept neighbour's, and two
  villages that grow into each other keep their own keys. The name is the village's, not the key's:
  Villagers remembers the beds of each named village and moves the name to the key that now holds
  most of them, publishing a `NAMED` event for the new key, which with fixed keys happens only when
  the village's beds are all gone and its residents are housed anew. Read `name()` for a resident's
  current `villageKey()`.
- Each change publishes a `NAMED` village event. Villagers' operator lists (`/epicaivillagers plan`
  and `walls`) print the name beside the key.

| Outcome | Code | Meaning |
| --- | --- | --- |
| `UNAVAILABLE` | `server_thread_required` | call on the server thread |
| `INVALID` | `village_name_arguments_required` | a null argument to `setName` |
| `UNAUTHORIZED` | `holder_not_allowed` | another plugin called `setName` |
| `INVALID` | `village_required` | a blank village key |
| `NOT_FOUND` | `village_not_found` | no recorded resident lives under that key (for `description`, also when none of them is observed now) |
| `INVALID` | `name_out_of_range` | blank, longer than 32 characters, or holding a control or line-break character |
| `UNAVAILABLE` | `village_name_store_failed` | the name could not be written; the earlier name stands |
| `UNAVAILABLE` | `villagers_runtime_not_started`, `resident_capture_incomplete` | `description` only: the runtime or its first complete pass is not there yet |

`description(villageKey)` returns a `VillagerVillageDescription`: facts Villagers already holds,
gathered in one pass with no scan of its own, and nothing written by a model. A value Villagers
has not learned yet is empty or zero.

| Field | What it is | Where it comes from |
| --- | --- | --- |
| `villageKey`, `name` | the key and the stored name | the roster and the name store |
| `biomeKey` | the biome at the village centre, such as `minecraft:taiga` | the centre block's biome |
| `villageType` | `plains`, `desert`, `savanna`, `taiga` or `snowy` | the palette Villagers builds the village's wall in, picked from that biome; `plains` for any other biome |
| `heightAboveSeaLevel` | blocks from sea level up to the centre | the centre and the world's sea level |
| `radiusBlocks` | the extent's radius | as the snapshot |
| `residents`, `professions` | how many recorded residents, and how many of each profession id | the roster, bodies loaded or not |
| `houses`, `buildings` | tracked houses, and every piece (houses, paths, lampposts, the well), of the recorded village plan | the plan and its last check; empty until recorded |
| `bells`, `storageChests` | bells, and chests and barrels | the feature survey |
| `workstations` | count per block key, such as `minecraft:smithing_table` | the feature survey; one in an unloaded chunk is left out |
| `gatherBuilding` | whether a building to gather in under an alarm is chosen | the gather-building survey |
| `farmlandCells` | field cells its farmers work | the farm survey |
| `quarry` | whether it has a quarry | the quarry store |
| `wallColumns` | columns of its planned wall, built or not; empty without a plan | the wall plan |
| `crafterRoles` | which of `carpenter`, `blacksmith`, `stone_mason`, `baker` live there | the roster |
| `cannotMake` | items nobody there can make: empty with a carpenter, blacksmith or stone mason; otherwise the iron tools and sword, shield, bow, crossbow and iron armour, which a stand-in crafter does not make (a bucket it does make, since 2.17) | the rule crafting orders by |
| `nearest` | the nearest other village on record in the same world, loaded or not: key, stored name, distance between centres, and one of eight compass directions (north is negative Z). A village observed now is placed by its observed centre, any other by the middle of its recorded beds | the roster and the latest resident capture |
| `oldestResidentRecordedAt` | when the longest-recorded present resident was recorded | the roster |

What it cannot tell: whether water is near, how much of the wall stands, when Villagers first saw
the village, and how many residents have died or been replaced there (none of these is kept
anywhere to read cheaply); and anything a player built or did there, which is CoreProtect's,
through EpicAI-Core.

### Travelling Traders

Since 2.15 a village's trader goes to another village and back, so a village gets what
it cannot make. It is Villagers behavior; a consumer reads it and may talk to
the trader, and does not start or steer a trip. Barter only: there are no wages and no purse, and
emeralds are goods like any other.

Who goes. A resident of the `merchant` or `trader` role, one per village; a village without one
sends nobody and can still be visited. The trader keeps its home, bed and identity, and stays a
resident of its own village while away (`VillagerResidentProfile.villageKey()` does not change).
The host is a village in the same world, within 600 blocks, that no other trader is in or on its
way to and that the day still leaves time for: of those, the one whose residents' unfilled wishes
the home chests can serve to the greatest catalog worth, the nearest among equals. Where the
chosen host's wishes were read and hold nothing home can spare, and home looks to buy nothing,
nobody goes; nor does anybody go from a village whose chests hold nothing to give, since it
could pay for nothing. Where home can serve no host's wish and looks to buy, the host is the
nearest whose residents can spare something it looks for, by the trade rule's own measure of a
spare, and nobody goes when every host in reach was read to spare none of it; a host whose
residents' inventories cannot be read is still visited. A trader sets out in the morning (before day tick 6,000),
at most every second day, and only when the way out, at least one minute there and the way back
end before dusk (day tick 12,000). It never sets out at night and never stays the night; the plan keeps 600 ticks between the end of the road home and dusk for unloading, though a road home may still end after dusk.
The road takes ten ticks a block, so the two villages 450 blocks apart on the test server leave a stay of
about two minutes; beyond about 500 blocks no stay fits and nobody goes.

What it carries. Out, taken from the storehouse chests before it leaves, nine kinds at most
(`carried`): first what the host's residents wish for and the catalog prices, as many as are
missing and the home chests hold beyond a floor of half that item's storage cap, a stack of a
kind at most, leaving out a wish the host's own chests can fill; then its village's surplus of
other things, at most one stack each, what lies over a storage cap at home first and then the
largest surpluses, nothing the host's chests hold beyond their floor. And a list of what residents at home
lack and their own chests cannot fill now (`wanted`, since 2.16; the maintainer, 2026-11-12): every unfilled
wish, needs first, then wants, food wants last, less what the home chests hold of its accepted
items, as the first accepted item the catalog prices, a stack of a kind and nine kinds at most.
Raw goods count, and whether somebody at home could make the item is not asked. With nothing to
take, it stays home. Back: whatever of
`wanted` and `carried` it then carries goes into its village's storehouse, where the usual chest
trips and hand-overs deliver it.

The road. Villagers asks Core for one simulated transit to the host's meeting well, or its first
chest or centre without one ("Simulated, real when seen"). On the road the
trader has no body unless a player is near: Core removes the body, moves a virtual position in a
straight line at two blocks a second and creates the body again at the target. Where a player
comes within sight of the road, the body is real there, walks on, and can be hurt or killed like
any other. So between two villages a consumer usually finds no entity for the trader: `activity`
answers `TRAVELLING`, `bodyPresent` false, lifecycle `SIMULATED` and the virtual position;
`byEntity` finds nothing; resident requests answer `resident_not_observed`. A conversation hold
on a trader on the road is accepted, as for any resident, and matters once it has a body.

In the host village. The trader stands where it arrived for up to 6,000 ticks, cut so that it is
home before dusk. It trades with the host's residents by the rule of "Trades Between Residents",
as if it lived there: it sells what it carries and buys what it looks for, as many of each
wanted kind as its village lacks, as far as what it carries pays for. The deals are ordinary `VillagerDeal` records with the host village's key, in
ordinary `TRADE` encounters; the trader's own ten-minute wait between trades does not apply, the
host residents' does, and a need is bought from or by a trader where neighbours would hand it
over for nothing. While its trip lasts and it has a body, the trader is under a hold Villagers
itself keeps (holder `epicai-villagers`, reason `trading_trip`), so `activity` reads `ENGAGED`
and no routine of its own village walks it home, to bed or to work. A consumer's `engage`
replaces that hold as it replaces a greeting, and the trader then stays for the talk, whatever
the hour. Once the talk ends it leaves at once if its stay is over, even after dusk, and dusk
catching it in the host village sends it home at once: it stays no night there (since
2026-11-11; the road has no body unless a player watches). It arrives at the host's meeting
well, else the middle of the village, else its first chest. One visitor per host at a time.

What ends a trip early. A Core reflex in the host village, or on the road while it has a body:
it turns for home (`abandoned_danger`). A road Core fails three times: it turns for home
(`abandoned_road`). Loading that took so long it could not be back before dusk: it does not set
out (`abandoned_too_late`). A park ends no trip (since 2026-11-13; before, `abandoned_parked`):
the trip is taken up once the residents are back, the trader where it stood or, on the road, where
Core's road had it. Its death: `died`;
the usual replacement appears at its own bed as a new character, and what it carried drops
where it died.

Reading it:

- `villages().visitors(villageKey)` lists the trips of traders in that village now, oldest
  first. `villages().visit(identityId)` gives a trader's trip under way, else its last since
  the server started (`NOT_FOUND visit_not_found` when it made none). Both answer `UNAVAILABLE
  villagers_runtime_not_started` before the runtime runs, and the village reads' other failures.
- `VillagerVisit` holds `visitId`; `trader` (actor and identity); `homeVillage` and
  `hostVillage` (read their names from the village snapshots); `state`; `carried`, what it took to
  sell, as lines; `wanted`, the item keys it looks for; `startedTick`, `arrivedTick` and
  `endedTick`; and `outcome` once ended.
- `state` is `OUTBOUND` from the moment the trip is decided (loading at home, then the road),
  `VISITING` in the host village, `RETURNING` on the road home and while unloading there, and
  `HOME` once ended, when `outcome` reads `returned`, `died` or `abandoned_<reason>`.
- `VISITOR_ARRIVED` and `VISITOR_LEFT` village events carry the visit, with the host village as
  the event's village.
- Trips survive a restart: the road goes on with the request Core itself resumes, and a visit
  starts its stay anew. Ticks in a resumed `VillagerVisit` count from that restart, and the last
  ended trip of each trader is kept in memory only.

Not in 2.15: overnight stays by plan, routes over more than two villages, a stall or sign, prices
that follow a village's scarcity, wages, and a host's crafter making something to a visiting
trader's order (a trader buys only what a host resident can spare when it is there).

## Lifecycle Events

`VillagerEventService.subscribe(listener)` delivers `VillagerResidentEvent`s
synchronously on the server thread from inside the mutation that caused them:

- `RECORDED`: a character was recorded for a bed slot (population fill or
  adoption of an unrecorded Villagers actor).
- `DIED`: the body died and a replacement debt is queued; the roster row stays
  until the replacement is live. `deathCause()` carries Core's damage type
  path (`mob_attack`, `lava`, `drown`, `generic_kill`, ...); it is empty for
  every other kind.
- `REPLACED`: the successor is `resident()`, the retired character is
  `predecessor()`.
- `REMOVED`: the roster row was removed without a successor.
- Since 3.1, a resident's hunger, each told once when it changes (not again after a restart while it stays the
  same), with no `predecessor()` or `deathCause()`:
  - `STARVING`: it carries no food and its food bar is down to starving (6), so it has stopped its work to get food;
    it may still do food work.
  - `AT_THE_EDGE`: its food bar is down to the edge (4): it does no work at all, food work included, and waits at
    home for food ("Stop and wait at the edge").
  - `FED`: one that was starving or at the edge has eaten, its food bar above starving again.

  Nothing in Villagers waits on a listener: these are what happened, not requests. More kinds may come in a minor
  version, so a switch over `VillagerResidentEventKind` needs a default.

Listeners must return quickly and must not call Villagers mutation paths; an
exception is logged and other listeners still run. Close the subscription on
disable. Treat a live notification as a replay wakeup. `replay(Optional<Cursor>,max)` captures
up to256 journal positions on the server thread; it returns immutable confirmed events,
`oldestSequence`, `highWater`, `nextCursor` and historical `gaps`. Keep source and sequence
together. A page can contain only a gap position, and its cursor can advance without an event
only after the consumer explicitly handles that gap. Event `eventId`, source/sequence, original
time/world/profile/predecessor and optional recorded-member pairs survive restart unchanged.
These member pairs certify recorded identity/provenance, not physical hearing or sight;
UNKNOWN membership must never be reconstructed from a current roster or actor slot.

Successful pages contain only confirmed, checksum-validated evidence. PRIOR_HISTORY_UNKNOWN,
WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED, RETENTION_OR_WORLD_RESET and SOURCE_REPLACED
describe possible lost history; they do not fabricate the missing transition or make the page's
confirmed events uncertain. Current unreadable/unconfirmed journal state returns UNAVAILABLE,
never an empty successful history. Commit a cursor only after every intended recipient write
was accepted or already stored and gaps have an explicit disposition; deduplicate by the
persistent event UUID and recipient CHARACTER UUID. A failed write never advances it. World
replacement clears only that world's event payloads and inserts an explicit gap, even for a
consumer already at the former high-water. The journal counter/source are retained.

## Friends And Pastimes

Since 3.3 `relations().set(holder, identityId, VillagerRelations.of(friends, pastimes))` stores, per character, up to
3 friends (other characters' identities, of any village; only those of its own village are visited) and up to 2
pastimes from `VillagerPastime`: `FISHING`, `GARDENING`, `WALKING_OUT`, `SITTING_BY_WATER`, `VISITING_NEIGHBOURS`.
Only `epicai-minds` may set them (`UNAUTHORIZED holder_not_allowed`); the character and every friend must be in the
roster (`NOT_FOUND resident_not_found`, `INVALID friend_not_found`), and no character is its own friend
(`INVALID friend_is_self`). `VillagerRelations.NONE` clears them. They are kept in Villagers' database by identity
and forgotten when the character dies, is replaced or is removed; `get(identityId)` reads them back.

Villagers alone decides when and whether, and nothing waits on the consumer. A resident is free for it when it is
awake in its active phase, off duty, fed (not on a hunger break nor at the edge of starving), in a village whose alarm
is down, within 12 blocks of its village's height and driven by no other work, and at most once every five minutes
it may, by chance:
- walk to a friend of its own village where it stands, and once beside it stop as an ordinary encounter
  (`AT_FEATURE` or `PASSING`; an encounter event as any other), unless either's sociability is 0.0;
- `VISITING_NEIGHBOURS`: do the same with a neighbour of its village;
- `WALKING_OUT`: walk to its village's feature farthest from it and stand there a while;
- `SITTING_BY_WATER`: walk to the bank of its village's known fishing water and sit there a while;
- `FISHING`: fish at the village's water, with a rod it carries, when the fisherman or stand-in does not;
- `GARDENING`: sends the resident nowhere since 2026-11-30, when the stand by the growing field was removed (crops
  grow unattended); a resident who likes it goes on to its other pastimes or a stroll. The constant stays so stored
  pastimes remain valid.

Every goal lies inside the village's defended area and at its level: the goal and the ground on the straight way to
it within 4 blocks of the village centre's height, read in loaded chunks; an outing ends the moment its resident stands
more than 6 blocks from the village's height. Leisure is off by default since 2026-11-15 (a walk-out took a miner off
his mountain village and he died of a fall): Villagers' `leisure.enabled: true` switches it on, and with it off every
resident behaves as with none set.

### Standing Toward A Person

Since 3.8 a character's relations also say whom it likes and dislikes:
`VillagerRelations.of(friends, pastimes, new VillagerStanding(likedResidents, dislikedResidents, likedPlayers,
dislikedPlayers))`, residents by character identity and players by Minecraft UUID, at most 8 in each set, nobody liked
and disliked at once (each thrown as `IllegalArgumentException`). `set` refuses a character in its own standing
(`INVALID standing_is_self`) and a friend among the disliked (`INVALID friend_disliked`); a disliked or liked resident
need not be in the roster. Kept and forgotten as the friends are. What it changes, all by Villagers' rules and inside
every rule that stands:
- No gift and no favour to a player it dislikes: a `GIVE`, or a `PLANT` of the player's own seed, is refused
  `CONFLICT disliked`. Everything else it asks is judged as before; Villagers refuses no request for unsociability.
- A neighbour's hand-over or deal passes over a resident it dislikes while another neighbour can serve: a giver that
  dislikes the receiver gives last, and a seller either of the two dislikes is asked last. Needs still come before
  dislike: with nobody else to serve, it still gives.
- Encounters and leisure visits prefer friends and the liked, and two of whom either dislikes the other never meet; a
  liked resident is called on in free time as a friend is, and a disliked one is never visited.
- The ask toward a liked or disliked counterpart (a player in a trade, store sale, craft order or hire, or a neighbour
  in a deal) is scaled by Core's `economy.factors.villagers.standing-liked-percent` or `standing-disliked-percent`;
  without them in Core, and at their default of 100, prices do not change.

With nothing set, behaviour is as before.

## Conversation Holds

`VillagerEngagementService.engage(request)` keeps a resident where it stands:
Villagers preempts its current itinerary, patrol, or field work on the next
host pass (at most ten ticks) and submits no new route of any kind, including
the walk home and the walk into bed, until the hold ends. Waking at dawn is not
withheld, and the activity still reports the phase so the dialogue layer can
have the resident excuse itself at dusk. Core's survival reflexes are never
withheld: a held resident still flees a threat.

- One holder per resident; another plugin's request is `CONFLICT`
  (`resident_engaged`), except over a greeting (below), which it replaces. The same holder's repeat request renews the hold and
  returns the existing id with `SUCCESS`; a fresh hold returns `ACCEPTED`.
- The target must be a resident the last reconciliation observed
  (`NOT_FOUND`, `resident_not_observed`).
- A new hold is `CONFLICT` (`resident_busy`) while a raid duty holds the
  resident: a guard post, a ladder or a doorway during an alarm (since 2.7;
  2.6 refused any busy resident). A renewal is never refused for it.
- Since 3.13 a consumer's talk lasts at most the operator's `conversations.max-minutes` (default 10, 1 to 30) from its
  start, whatever its renewals (`talkLimitTicks()`); a request may ask up to `MAX_ENGAGEMENT_TICKS` (36,000), and the
  hold's `expiresTick` is never past the bound.
- Since 3.13 every end Villagers gives a consumer's talk of its own comes with an end notice, `status(id).leaving()`, a
  `VillagerEngagementLeaving(reasonCode, forName, atTick, endsAtTick)` ("a natural finish from the
  NPC"). The hold stays `ACTIVE` until `endsAtTick` (`graceTicks()`, the operator's `conversations.leaving-grace-ticks`, default 240 ticks, twelve seconds), so the consumer can
  have the resident take its leave in its own words, and a renewal does not carry it past that; then it ends
  `RELEASED`, its status keeping the notice, whether or not the consumer spoke. The consumer may release it sooner. A
  hold gets one notice at most, and for a minute after its end a new hold on that resident is `CONFLICT` with the
  notice's `reasonCode`. The reasons:

  | `reasonCode` | When | `forName` |
  | --- | --- | --- |
  | `talk_time_up` | the bound is the grace off | empty |
  | `day_over` | the resident is due to sleep (`SLEEPING`, guests without a bed included since 3.17; never just returning home; a night guard sleeps by day) | empty |
  | `feeds_neighbour` | a neighbour of its village is at the edge of starving (starving with no food carried and its food bar down to 4, until it is above 6), carries no food, and no free resident of the village has food to spare for it, while this resident, the nearest such in a consumer's talk, has ("Only for a starving neighbour, saying so") | the neighbour's own resident name, never a player's |
  | `village_alarmed` | its village's alarm is up: the hold ends at once (`atTick == endsAtTick`) and the notice is on the ended status | empty |

  A stock-up wish (a resident carrying less food than it wants) or ordinary hunger ends no talk, and Villagers' own
  holds (greetings, encounters, waits, a trader's trip) get no notice and no bound.
- Since 2.7 an accepted hold is not at once in force. On the next host pass
  (at most ten ticks) Villagers ends what the resident is doing: patrols,
  visits, field work, a walk home or to shelter, a hand-over still
  approaching, gathering, crafting, quarry and building steps. Since EpicAI-Core
  API 2.104 the pickups, chest transfers, crafts and keepers' interactions
  under those tasks are cancelled in Core too, so the hold is in force on that
  same pass. Only a request Core is already committing (hands on the item or
  chest, a single tick) finishes first and takes no further step; nothing new
  starts for a held resident. Until it has stopped,
  `status(id)` reports `effective() == false` and a `pendingCode`:

  | `pendingCode` | Meaning |
  | --- | --- |
  | `stopping` | a patrol, visit, walk home or shelter walk the host stops on its next pass (at most ten ticks) |
  | `reflex` | Core's reflexes have it (fleeing, fighting, escaping harm) |
  | `in_bed` | walking to its bed or lying in it |
  | `on_duty` | a raid duty took it after the hold began |
  | `finishing_field_work` | a farm, forest or herd request Core is committing (pickup, deposit, interaction) |
  | `finishing_chest_trip` | a storehouse withdrawal Core is committing at the chest |
  | `finishing_pickup` | a pickup of dropped items Core is committing |
  | `finishing_hand_over` | a hand-over to or from a neighbour already committing |
  | `finishing_trade` | since 2.13: a trade with a neighbour, until its walk is cancelled (the next pass) or an exchange Core is committing ends |
  | `finishing_craft` | a crafting or smelting step Core did not stop (a smelter's loaded batch keeps its fuel or output transfer) |
  | `finishing_gathering` | picking berries or seeds |
  | `finishing_quarry_step` | a quarry step |
  | `finishing_pit_step` | a dirt pit step |
  | `finishing_build` | a wall, repair or farm-building step |

  Since 2.8 the code is read when `engage` accepts the hold, so a hold on a
  resident nothing keeps is effective at once. Since Core API 2.104 a
  `finishing_*` code normally clears on the next pass (at most ten ticks
  after `engage`); before it, a chest trip could keep a hold pending up to
  3,600 ticks and field work up to 1,200.
  A meal does not delay a hold: an eating resident stands still.
- The same holder's resident request (`COME_HERE`, `FOLLOW`, ...) runs over
  its hold as before and owns the resident's movement and facing while it
  runs; the hold stays effective.
- `maxTicks` is 1 to 6000; every hold expires on its own, so a crashed consumer
  cannot freeze a resident. Renew while the conversation continues and
  `release` when it ends.
- Name the speaker in `focusEntityId` (usually the player's UUID) and the
  resident turns to face it once its route has stopped, following it as it
  moves, through Core's directed look; the look is released when the hold ends
  and is restarted after a reflex episode. A hold without a focus leaves the
  facing alone. A renewal may name a different focus (another speaker): the
  hold keeps its id and its `maxTicks` restart, and on the next host pass (at
  most ten ticks) the resident drops the old look and turns to the new focus.
  Renewals are not rate-limited; each focus change costs one Core look, and
  changes faster than one per pass simply land on the latest focus. While the
  holder's resident request runs, the request owns the facing and the new
  focus applies when it ends.

### Greetings

When a player right-clicks a resident (Core's `INTERACTION` `player_used`),
Villagers holds the resident itself for `greetings.hold-ticks` (default 100,
`0` turns greetings off) with that player as focus, so it stops and faces the
player; another click renews it. Residents on guard duty, outside their active
phase, inside a reflex episode, held by another plugin, or busy with other
Villagers work (since 2.6; only a consumer's hold ends that work) are not greeted. A
consumer that starts a conversation on the same click simply calls `engage`:
its hold replaces the greeting.

## Resident Requests

`VillagerRequestService` (since 2.3, server thread only) lets a consumer ask a resident to
act for the player it is talking to. The consumer only asks: Villagers checks the request
against its own policy and, if it accepts, carries it out through EpicAI-Core as the
resident's owner on its next pass (at most ten ticks later). The consumer never gets Core
control of the resident and does not call Core's control, navigation, inventory or trade
for it. The character decides whether to ask; Villagers keeps the veto.

### Submitting

`submit(new VillagerResidentRequest(holder, actorId, identityId, playerId, action, maxTicks))`:

- `holder`: the consumer's `PluginKey` (EpicAI-Minds: `epicai-minds`); only it may cancel.
- `actorId` and `identityId`: the resident and the character meant. A replacement in the same
  bed slot has another `identityId`, so the request is refused `identity_mismatch` rather than
  landing on it.
- `playerId`: the player the resident acts for.
- `action`: one `VillagerRequestAction` record per `VillagerRequestKind`:

| Kind | Action | What Villagers does through Core |
| --- | --- | --- |
| `FOLLOW` | `Follow()` | one follow request on the player (`NavigationRequest.withFollow`, 4 blocks) until the request ends |
| `STAY` | `Stay()` | the resident stops and faces the player (`control().look`) until the request ends |
| `COME_HERE` | `ComeHere()` | walks beside the player, again if the player moved more than 4 blocks off (at most 3 walks), then completes |
| `GO_TO` | `GoTo(place)` | walks once to the place Villagers resolves, then completes; since 2.12 the resident then waits there for the player ("Waiting At A Goal") |
| `GIVE` | `Give(items)` | one exchange: the resident walks to the player and hands it the items |
| `TAKE` | `Take(items)` | one exchange: the resident walks to the player and takes the items; needs consent |
| `TRADE` | `Trade(residentGives, playerGives)` | `openMerchant` opens one judged native recipe. Taking its result authorizes the exact bill. |
| `FIGHT` | `Fight(targetEntityId)` | Core's directed fight (`control().engage`) until Core's fight ends |
| `DEFEND` | `Defend()` | follows the player; every second it sends the resident at the hostile mob it sees nearest the player within 10 blocks |
| `SELL_FROM_STORE` | `SellFromStore(storeGives, playerGives)` | Since 6.4, an available store offer funds its judged native merchant recipe from physical village chest withdrawals. |
| `CRAFT_TO_ORDER` | `CraftToOrder(made, playerGives)` | since 3.5: takes the player's materials (`taking_materials`), fetches what else the bill needs from the village's chests (`fetching_from_store`), crafts (`crafting`), then one exchange of the item for the rest of `playerGives`; needs consent for `playerGives`. See "Ordering From A Crafter" |
| `PLACE` | `Place(blocks)` | since 3.9: takes the player's blocks (`taking_blocks`), then places them one by one (`placing`) where the player looked when quoted. See "Placing For A Player" |
| `PLANT` | `Plant(item, playerGives)` | since 3.7: takes the player's own sapling or seed (`taking_seed`), or fetches the village's (`fetching_from_store`) and is paid for it (`exchanging`), then plants it on the block the player looked at (`planting`). See "Planting For A Player" |
| `HIRE` | `Hire(work, carry, playerGives)` | since 3.6: one exchange takes the pay and what a porter carries (`taking_pay`), then it follows the player (`following`) or guards it as `DEFEND` does (`guarding`) for `maxTicks`, whole minutes up to 24,000. See "Hiring A Resident" |
| `LEAD` | `Lead(place)` | since 3.2: walks to a place as `GO_TO` does, stopping (`waiting_for_player`) while the player is more than 12 blocks behind and walking on once it is within 6; one stop that waits 30 seconds ends it `FAILED` `player_left_behind`, a player more than 48 blocks off `player_lost`; arrived, it waits there for the player ("Waiting At A Goal"). A place more than 12 blocks above or below the village's height is refused `INVALID` `place_out_of_reach` |

  Item lines are Core `ExchangeLine`s (`ItemKey` and count), 1 to 9 per side, no item twice on
  one side. Commissioned item work settles through Core's exchange (`trades().exchange`, the resident
  first and walking, `firstApproaches`), so Core's `exchange_completed` event and
  `TradeService.completed(exchangeId)` remain the record of what moved; the status carries the
  `ExchangeRequestId` once submitted.
- `maxTicks`: 1 to `MAX_REQUEST_TICKS` (6000, five minutes); every request ends on its own.
- `consent`: required for `TAKE`, `TRADE`, `SELL_FROM_STORE`, `CRAFT_TO_ORDER`, `HIRE` (naming `carry` and
  `playerGives` together) and `PLANT`, ignored otherwise (below).

Places (`VillagerRequestPlace`) are always resolved by Villagers, never free coordinates:
`Feature(MEETING_WELL | WORKSTATION | STORAGE)` is the nearest surveyed feature of that kind in
the resident's own village, `Home()` the doorstep of its own bed, and `Resident(identityId)`
where that other resident of its village stands when the walk starts.

A fight target must be a living hostile mob the resident sees now (Core's scene): never a
player, never a Core actor, and not a creeper, warden or the other mobs guards are not sent at.

### Player approval (6.0)

`prepareApproval(request)` rejudges the actual commissioned work and persists the full original
request, character/body/world, planting/placing targets and UTC expiry before returning a
`VillagerPlayerOffer(offerId, request, expiresAt)`. Preparation moves nothing and does not read
private player contents. The offer expires after 60 seconds; reads never extend it.

Only the authenticated native CUSTOM button handler calls
`decideApproval(holder, offerId, currentPlayerId, AGREE|DECLINE)`. Neither model words, typed
chat nor ordinary right-clicking is consent. The owner checks the original player, terms,
character, actual body/world, live hunger/alarm/price and original target again, then privately
checks only the requested possession requirement. It durably consumes the actual act before
recording the original request ID and before Core may move items. A changed target is refused,
never silently replaced. TAKE, HIRE (including cargo/pay), CRAFT_TO_ORDER, PLANT and PLACE use
this path. A cost-free action uses ordinary submit. TRADE and SELL_FROM_STORE both require the native result take.

`approval(holder, offerId, playerId)` reads the SAME original offer and request result. Repeated
decisions return that evidence without new permission. `SUBMITTED` means accepted work, not
physical completion: use its exact request status/event to know the actual result. `REFUSED`,
`DECLINED` and `EXPIRED` move no items. `REVIEW_REQUIRED` means the original acceptance or
physical operation is uncertain, even if a last observed request status is also supplied;
never infer payment or authorise a replacement from it. Restart retains consumed uncertain
work in REVIEW, not a fresh button/nonce, and does not resume physical work. Known terminal
results survive restart; a fully settled original request permits a later independently judged
offer. An accepted commission may outlast the button expiry; its original maxTicks bounds it.

Every physical exchange stage retains its exact original operation ID before calling Core.
Lost replies/unknown cancellation/SQL failure never reset it, mint a new exchange or infer
movement from stock. Existing exact financial obligations still own goods, debts and actual
Core settlement; this approval journal supplies authority, not inventory truth or a refund.
All APIs are server-thread and holder/player scoped. No old consent record/constructor shim
remains. Merchant/gift UI inventory custody is a separate not-yet-exposed capability.

### Offer

`offer(holder, actorId, playerId)` says what may be offered to the model for this resident now:
`available` kinds (enabled and permitted by the resident's and the player's present state),
`unavailable` kinds with the refusal code a submission would get now (for the character to
explain in its own words), the `places` valid for `GO_TO` with plain labels (`the village bell`,
`the nearest workstation`, `the nearest village chest`, `home`, `Ada the farmer`), and the
resident's `running` request, whoever holds it. Arguments (items carried, a target seen,
consent) are checked only on submission. Inventory and the visible scene come from Core.

### Status, Cancel And Ends

`status(requestId)` reads a live or recently ended request (the last 128 ended are kept;
then `NOT_FOUND request_not_found`). `VillagerRequestState`: `ACCEPTED` (recorded, Core work
not yet started), `RUNNING`, and the terminal `COMPLETED`, `FAILED`, `CANCELLED`, `EXPIRED`.
`outcomeCode` is stable lowercase. While live: `accepted`, `walking`, `following`, `standing`,
`exchanging`, `fighting`, `defending`, `waiting_for_reflex`, `waiting_busy` (Core still
refuses the body for other work; retried up to 600 ticks, then `FAILED resident_busy`),
`exchange_committing`, since 3.4 `fetching_from_store`, since 3.5 `taking_materials` and `crafting`. A request
never waits on what it owes: what a resident owes a player is handed back later by Villagers' own give (see "What A
Resident Owes A Player"). Terminal:

| State | Codes |
| --- | --- |
| `COMPLETED` | `arrived` (come here, go to), `exchange_completed`, `target_defeated`, `fight_ended` |
| `EXPIRED` | `expired`: `maxTicks` reached; the normal end of follow, stay and defend |
| `CANCELLED` | `cancelled` (the holder), `superseded` (the holder's next request) |
| `FAILED` | `resident_not_observed` (died or unloaded), `character_replaced`, `day_over`, `called_to_duty`, `village_alarmed`, `player_lost`, `place_unknown`, `consent_expired`, `resident_busy`, `villagers_paused`, `navigation_stalled` (since 2.8: a go-to or come-here came no closer to its goal for 1,500 ticks, 600 before 2026-11-11, with its route unended; Core's own no-progress end at 1,200 applied ticks comes first), or Core's own code where Core ended the work (`exchange_failed_<detail>`, `navigation_failed_<detail>`, an engage refusal; a walk Core itself ends for making no progress reads `navigation_failed_planning_limit`) |

`cancel(holder, requestId)` ends a live request (`CANCELLED cancelled`) and stops its Core work:
the walk or follow is cancelled, the look released, the directed fight ended. An exchange
Core is already settling cannot be stopped: the call returns `RUNNING exchange_committing`,
and the request ends with the exchange's own result. Another holder's request is
`UNAUTHORIZED request_not_held`. "Stop fighting" is a cancel of the `FIGHT` or `DEFEND` request.

`subscribe(listener)` delivers every request's terminal status once, on the server thread,
from inside the pass or call that ended it. Polling `status` from a periodic sweep works too.

### Bounds And Rules

- Every request ends on its own after `maxTicks`.
- Core's survival reflexes always win: a fleeing or harm-escaping resident's work is suspended
  by Core and resumes after, and work is started only outside a reflex episode
  (`waiting_for_reflex`).
- A request ends `FAILED` when the character dies or is replaced, when the resident's night comes
  (since 3.14; its walk home no longer ends it), when it is called to guard duty, and when its village's alarm rises. A request that stays
  with the player (follow, come here, defend, give, take, trade) ends `player_lost` once the
  player is offline, in another world, or more than 48 blocks away.
- The holder's conversation ending does not end a request; the holder cancels it, or it runs to
  its end (a follow may outlast a goodbye up to its `maxTicks`).
- One live request per resident. The same holder's new request replaces its running one
  (`CANCELLED superseded`); another plugin's live request is `CONFLICT resident_requested`.
- Conversation holds: another plugin's hold is `CONFLICT resident_engaged`; a greeting Villagers
  holds is released. The holder's own hold need not be released first: it stays, the request
  supersedes it while running (the resident walks, and faces what the request says), and once
  the request ends a hold still active keeps the resident standing and facing its focus again.
  While a request is live, another plugin's `engage` is `CONFLICT resident_requested`.
- Requests live in memory: a server restart forgets them without an end event, and a Villagers
  park ends them `FAILED villagers_paused`.

### Refusals

`submit` refuses with a typed `ApiResult` failure. Checked in this order:

| Outcome | Code | Meaning |
| --- | --- | --- |
| `UNAVAILABLE` | `server_thread_required`, `villagers_runtime_not_started` | call on the server thread after Villagers runs |
| `INVALID` | `request_required` | null request |
| as `activity` | `resident_not_found`, `resident_not_observed`, `resident_capture_incomplete`, `resident_replacing` | not a resident with a live body now, or being replaced |
| `CONFLICT` | `identity_mismatch` | another character occupies the actor |
| `UNSUPPORTED` | `kind_disabled` | the operator has not enabled the kind |
| `CONFLICT` | `asleep`, `resting`, `on_duty` | in bed, in its scheduled sleep phase including a guest without a bed (since 3.17; RETURNING_HOME is eligible), or a guard on duty |
| `CONFLICT` | `fleeing`, `fighting`, `escaping_harm` | Core's reflexes have it (its own requested fight excepted) |
| `CONFLICT` | `village_alarmed` | its village is under attack |
| `CONFLICT` | `resident_engaged`, `resident_requested`, `request_committing` | another plugin's hold or request, or its own exchange settling |
| `CONFLICT` | `resident_busy` | other Villagers work a request does not interrupt holds it: a hand-over, chest trip, pickup, meal, craft, build, quarry step, guard post, shelter, or walk home (patrols, visits and field work are interrupted instead, except a field-work pickup or deposit Core is already walking it for, which Core cannot cancel). A conversation hold instead stops these (since 2.7); ask for the hold first, then submit once it is effective |
| `NOT_FOUND` / `CONFLICT` | `player_not_online` / `player_too_far` | the player is offline, or not within 16 blocks in its world; a `GO_TO` (since 3.10) is also accepted while its player stands within 64 blocks of the place it goes to, as for an appointment |
| `UNAUTHORIZED` | `consent_missing`, `consent_mismatch`, `consent_expired` | no, wrong, or stale consent for a take or trade |
| `CONFLICT` | `player_lacks_items` | since 2.19, a `TAKE` or `TRADE`: the player does not carry every line it would give |
| `CONFLICT` | `item_not_carried`, `item_needed` | the resident lacks the items, or its role keeps them (food down to 4; a guard's sword, a farmer's hoe, and other kit as far as its role wants them) |
| `UNAVAILABLE` / `NOT_FOUND` | `store_unavailable`, `store_unread` / `store_none` | since 3.4, a `SELL_FROM_STORE`: the store is not open yet, a chest of the village is not loaded, or it has no storage chest |
| `CONFLICT` | `store_short`, `store_out_of_reach` | since 3.4, a `SELL_FROM_STORE`: a line beyond what the store spares, or goods only in chests more than 12 blocks above or below the village's height |
| `UNAVAILABLE` / `INVALID` / `CONFLICT` | `craft_unavailable` / `not_a_crafter`, `not_made_here` / `crafter_has_order`, `village_needs_first`, `no_table`, `materials_short` | since 3.5, a `CRAFT_TO_ORDER`: see "Ordering From A Crafter" |
| `UNAVAILABLE` / `INVALID` / `NOT_FOUND` / `CONFLICT` | `plant_unavailable` / `not_plantable` / `no_place` / `place_unsuitable`, `place_out_of_reach`, `place_kept_clear` | since 3.7, a `PLANT`: see "Planting For A Player" |
| `UNAVAILABLE` / `INVALID` / `CONFLICT` | `hire_unpriced` / `not_armed`, `on_duty`, `last_guard_on_watch` / `hire_too_long`, `out_of_bounds` | since 3.6, a `HIRE`: see "Hiring A Resident" |
| `CONFLICT` | `starving_keeps_food` | since 3.11, a `TRADE`: the resident is hungry (food at six or less, or at the edge) and gives food only for food |
| `CONFLICT` | `village_starving_keeps_food` | since 3.11, a `SELL_FROM_STORE` of food: someone of the village is hungry, and its store sells no food but for food |
| `CONFLICT` | `price_too_low` | since 2.11, a `TRADE` (since 3.4 also a `SELL_FROM_STORE`, since 3.5 a `CRAFT_TO_ORDER`, since 3.6 a `HIRE`): what the player gives is worth less to the resident than its ask (see "Bargaining") |
| `NOT_FOUND` | `target_not_visible`, `place_unknown` | the fight target is not in its sight; the place is not valid for it now |
| `INVALID` | `target_is_player`, `target_is_actor`, `target_not_living`, `target_not_hostile` | not a target residents fight on request |

### Waiting At A Goal

Since 2.12 a resident stays where a `GO_TO` took it, so the player who asked finds it there (live
2026-11-11: a resident asked to go home and wait was back at its work two seconds after arriving).
Every `GO_TO`, and since 3.2 every `LEAD`, that ends `COMPLETED` gets the wait; a consumer does not ask for it and
cannot set its length. One that fails, and every other kind, gets none.

- The request ends as before, `COMPLETED` with `arrived` or `arrived_near`, and its end event
  fires then. In the same pass Villagers holds the resident itself, as it holds a greeting.
- While it lasts, `activity(actorId)` reads `ENGAGED` and its `engagement()` shows holder
  `epicai-villagers`, reason `awaiting_player`, and the `expiresTick`. No event marks its start
  or end.
- It lasts 2,400 ticks (two minutes) from arrival. Once the asking player stands within 6 blocks
  the resident turns to face them (the hold's focus becomes the player) and the wait ends 400
  ticks (20 seconds) after that moment, whatever was left.
- It ends at once when any plugin calls `engage` for the resident (the hold replaces the wait, as
  it replaces a greeting; the wait's status reads `RELEASED`), when any resident request for it is
  accepted (a second `GO_TO` from the same player included, which then gets its own wait on
  arrival), when a Core reflex takes it, its village's alarm rises, it is called to guard duty,
  its night comes, the asking player goes offline, or it dies or is replaced. After a reflex
  or an alarm the resident is not walked back to the goal.
- Meanwhile no other Villagers work starts for it (field work, chest trips, hand-overs, encounters,
  roaming) and a right-click greeting does not start on top of it; it still eats. `offer()` keeps
  every kind available, since a Villagers hold never refuses a consumer.
- Waits live in memory: a restart or a park forgets them.

### Bargaining

Since 2.11 a resident trades only at a price it accepts. The rule is Villagers' own and has no
randomness: the same inventory, wishes and dispositions always give the same answer. Minds runs
the haggle in words; a deal closes only through a `TRADE` request after the player's consent, and
`TRADE` judges it again by this rule.

Worths are in EpicAI-Core's economy unit, per item, from Core's catalog (since 2.20; one diamond is 1 at base, an
emerald 0.5, a spruce log, a loaf or a cobblestone about 0.016, so one emerald is worth about 32 logs). The factors below
are Core's `economy.factors.villagers.*` settings at their shipped defaults; an operator tunes them in Core's config,
and with Core's movement on a value may move within half to double its base. Use worths for reasoning, not for display. Each line carries a
`VillagerQuoteBasis`:

| Basis | Applies to | Worth |
| --- | --- | --- |
| `CATALOG` | either side | catalog value × amount |
| `WISHED` | what the resident receives | × 1.5 for the amount that fills a need, × 1.25 for a want (its wishlist, needs first); the rest at catalog value |
| `OWN_MAKE` | what the resident gives | × 0.8 when its role makes the item (a baker's bread, a forester's logs, a miner's stone) |
| `UNPRICED` | either side | 0: the catalog does not price it. A resident never pays for one, and gives a spare one for nothing |

The resident's ask for what it gives is `gives × (0.75 + 0.5 × SHREWDNESS)`: at value for a
neutral character, a quarter under at 0.0, a quarter over at 1.0. It takes an exchange when it can
give every line (the `GIVE` rules: `item_not_carried`, `item_needed`) and what it receives is
worth at least the ask; otherwise `price_too_low`, in that precedence. An exchange where it gives
nothing is always acceptable.

`quote(holder, actorId, playerId, residentGives, playerGives)` prices one proposed exchange. Use it
when a player names a deal in their own mix. `VillagerTradeQuote` holds:

- `residentLines` and `playerLines`: each line asked, as a `VillagerQuoteLine(item, amount, worth,
  basis, refusal)`; a resident line it cannot give carries `item_not_carried` or `item_needed`.
- `gives`, `gets` and `ask`, and `acceptable` with `refusal`.
- On `price_too_low` only, two counters, both rounded in the resident's favour:
  `counterPlayerGives` is the player's own lines scaled up to the least whole amounts that meet
  the ask (empty when the player offered nothing it values), and `counterResidentGives` the most
  of the resident's own lines, in whole amounts, that the player's offer pays for (empty when not
  even one item is paid for). A counter only scales what was named.
- `spare`: everything it can part with now, valued.

`prices(holder, actorId, playerId, currency)` gives the figures for a conversation turn in one
call. `VillagerPriceList` holds `currencyCarried`, `spare` (as above), and two lists of
`VillagerPriceTerms(item, items, currencyAmount, available)`. Both lists read the same way:
"`items` of this for `currencyAmount` of the currency", the smallest whole pair that meets the
ask, so one side is always 1, rounded in the resident's favour.

- `sells`: one entry per spare item it values above nothing; `available` is how many it can
  spare. The player gets fewer items or pays more currency: a cheap good reads (32, 1) from a
  neutral resident, (25, 1) from a shrewd one and (42, 1) from an easy-going one; a dear good
  reads (1, 2).
- `buys`: one entry per item one of its wishes accepts that the catalog prices, needs first;
  `available` is how many it still wishes for. The resident gets more items or pays less
  currency. An entry is listed even when `currencyCarried` is too little to pay, so the resident
  can say what it would give if it had the money. Terms count the wish's premium, so buying
  fewer than `items` may be refused; ask `quote` for an odd amount.

An exchange made from these terms passes `TRADE` unless the resident's inventory, wishes or
dispositions changed meanwhile; treat a later `price_too_low` as an ordinary refusal.

Both reads are for `epicai-minds` only, need no hold, store nothing and are not rate-limited: each
is one Core inventory read plus Villagers' own arithmetic. They share one set of failures, so a
resident without a price list still talks but offers no trade that turn:

| Outcome | Code | Meaning |
| --- | --- | --- |
| `UNAVAILABLE` | `server_thread_required`, `villagers_runtime_not_started` | call on the server thread after Villagers runs |
| `INVALID` | `quote_arguments_required`, `prices_arguments_required`, `quote_lines_required` | a null argument, or both sides of a quote empty |
| `UNAUTHORIZED` | `holder_not_allowed` | another plugin |
| as `activity` | `resident_not_found`, `resident_not_observed`, `resident_capture_incomplete`, `resident_replacing` | not a resident with a live body now |
| `NOT_FOUND` | `player_not_online` | the player is offline |
| `INVALID` | `currency_unpriced` | `prices` only: the catalog does not price the currency |

Not in 2.11: an opening price (Minds words the opening line), a favour factor for particular
players, village scarcity, and priced `GIVE` or `TAKE`. The factors are Villagers constants
(`VillagerTradeAppraiser`), to be tuned after the first live haggle.

### Selling From The Store

Since 3.4 a resident may sell a player goods from its village's storage chests, not only from its own pockets
(Minds' item 23). Villagers decides what the store spares and at what price; Minds words the offer and asks the
player's consent. What Minds sends and gets back:

1. `storePrices(holder, actorId, playerId, currency)` returns a `VillagerPriceList` for the store: `spare` and `sells`
   as `prices` has them, at the selling resident's shrewdness, with no own-make factor; `buys` is empty (the store buys
   nothing); `currencyCarried` counts the currency the chests spare.
2. `storeQuote(holder, actorId, playerId, storeGives, playerGives)` prices a proposed sale (a line on each side) by the
   same rule: `residentLines` are the store's lines; `refusal` is `store_short` for a line beyond what it spares, or
   `price_too_low` with the counters a `quote` gives.
3. After the player's consent to `playerGives`, `submit` a `SellFromStore(storeGives, playerGives)` with that consent
   and `maxTicks` up to 6000: the resident walks to the chests, takes the goods out, walks to the player and makes one
   exchange. It ends `COMPLETED exchange_completed` when the goods and the payment have moved; what the player paid is
   the resident's. A sale that ends any other way after goods were taken ends at once with its code; the goods are the
   village's and go back to their chest when the resident is next free and fed.

What the store spares: what its chests hold, less what residents on their way have claimed, less every resident's open
need; food (wheat counted three to a loaf) above 16 a resident with what they carry, and none at all while one of the
village starves or is at the edge; seed above 32 of a kind; logs above 64 and saplings above 8, all kinds together; a
hoe only while each of its farmers carries one. Lines asked together share those pools. It sells only while every
storage chest of the village can be read (`store_unread` otherwise), and fetches only from chests within 12 blocks of
the village's height (`store_out_of_reach`). Both reads have the failures `quote` and `prices` have, and
`store_unavailable`, `store_unread` and `store_none`.

### Ordering From A Crafter

Since 3.5 a player may order an item from a crafter (Minds' item 23). Villagers decides who makes what, from what, and
at what price; Minds words it and asks the player's consent. What Minds sends and gets back:

1. `craftOffer(holder, actorId, playerId, currency)` returns a `VillagerCraftOffer`: one `VillagerCraftTerms(item,
   items, currencyAmount, available, bill, estimatedTicks)` per item it would make now, "`items` for `currencyAmount`",
   in whole lots of the recipe's yield, rounded in the crafter's favour; `available` is how many its own pockets and its
   village's store cover; `bill` the raw materials `items` take; `estimatedTicks` a rough time. An item none of whose
   materials are to be had is left out. A resident that makes nothing to order has no `makes` and an `unavailable`
   code: `not_a_crafter`, `crafter_has_order`, `village_needs_first` or `no_table`.
2. `craftQuote(holder, actorId, playerId, made, playerGives)` prices an order: `residentLines` hold the item,
   `playerLines` what the player gives. The refusal is one of the codes above, `not_made_here`, `materials_short`, or
   `price_too_low` with the usual counters.
3. After the player's consent to `playerGives`, `submit` a `CraftToOrder(made, playerGives)` with that consent and a
   `maxTicks` of at least `estimatedTicks`, up to 6000. It runs `taking_materials` (only when the player brings any),
   `fetching_from_store`, `crafting`, then `exchanging`, and ends `COMPLETED exchange_completed` once the item and the
   payment have moved. An order that ends undelivered ends at once; the player's materials not used, and the player's
   floor share of what was made from them on the way, are owed back; the item ordered is never owed, and the store's
   goods go back to the chests. Once crafting has begun on the
   player's materials, the village's own reasons no longer end it (minds-opus, backed by Minds as director,
   2026-11-15): the day's end (`day_over`) and a call to duty (`called_to_duty`) let it finish and deliver; only the
   player leaving (`player_lost`), `maxTicks`, an alarm (`village_alarmed`) or the crafter's own failure end it.

Who: a carpenter, blacksmith or stone mason makes everything its recipe book holds but bread; a village's stand-in
crafter (one with no carpenter, blacksmith or stone mason) only basic items; a baker bread alone; anyone else nothing.
Its village comes first: a crafter holding an order of its village, or with a hoe, a pickaxe or a furnace it would make
now waiting, takes no player's order (`unavailable` `crafter_has_order` or `village_needs_first`). While only another
need of its village waits, it takes an order made from the player's materials and what its pockets hold beyond the
waiting order's own bill, and refuses one that would draw on its village's store or on those kept materials, the quote saying `village_needs_first` (Minds, as director, 2026-11-15: on a
new world a village always has needs, so no order was ever taken). An item whose recipe needs a crafting table is made only where its village has one
within 12 blocks of its height.

From what: the lines of `playerGives` that the item's raw bill names, up to what the bill takes, are the player's
materials, handed over first; the rest of `playerGives` is the payment, given at delivery. What the crafter's pockets
and those materials lack comes from what the village's store spares (as "Selling From The Store" has it).

At what price: the item's worth at the crafter's own-make factor, asked at its shrewdness; everything the player gives
counts toward it at catalog worth, its materials too, so bringing materials lowers the currency needed.

### Hiring A Resident

Since 3.6 a player may hire a resident for a time (Minds' item 23). Villagers decides who takes what work, for how
long and at what wage; Minds words it and asks the player's consent. What Minds sends and gets back:

1. `hireOffer(holder, actorId, playerId, currency)` returns a `VillagerHireOffer`: one `VillagerHireTerms(work,
   minutes, currencyAmount)` per work it would take now, "`minutes` for `currencyAmount`", rounded in its favour;
   `unavailable` for a work it would not take (`not_armed`: guarding takes a guard or a resident carrying a weapon;
   `on_duty`: a guard on its watch is not hired to carry; `last_guard_on_watch`, since 3.13: its village's last guard on
   watch no player has hired is not hired away); and
   `maxTicks`, the longest hire it takes now: 24,000, or for a resident that is not a guard the whole minutes left
   before its day ends.
2. `hireQuote(holder, actorId, playerId, work, ticks, playerGives)` prices a hire: `gives` is the wage for the time,
   `playerLines` value the pay; the refusal is `not_armed`, `on_duty`, `last_guard_on_watch`, `hire_too_long`, or
   `price_too_low` with
   `counterPlayerGives`.
3. After the player's consent to `carry` and `playerGives` together, `submit` a `Hire(work, carry, playerGives)` with
   `maxTicks` the hire's length, whole minutes of 1,200 ticks from 1,200 to 24,000. It runs `taking_pay`, then
   `following` or `guarding`, and served to its time ends `COMPLETED hire_served`.

The wage: a minute's keep, Core's value of a loaf times `economy.factors.villagers.hire-loaves-per-minute`, times
`hire-guard-factor` to guard, asked at the resident's shrewdness. Both factors are Core's; while Core's economy lacks
them every hire read and submission is `UNAVAILABLE hire_unpriced`.

How it ends: at its time; when the player leaves (`player_lost`, 48 blocks or offline) or cancels; at its night for
a resident that is not a guard by role (`day_over`, since 3.14; at its walk home before); at the hunger edge (`hungry`); on its village's alarm or a call
to duty; or beyond twelve blocks of its village's height or 96 blocks from the village's centre (`out_of_bounds`).
Whatever ends it, what a porter carries is owed back; and unless the player ended it (left, cancelled, took it out of
bounds), so is the unserved share of the pay by the clock, each line rounded down, the whole pay when no time was served.
A server stop or crash mid-hire counts as the village ending it, the downtime unserved. A hire outlives its
conversation: a conversation hold that lapses ends no hire.

### What A Resident Owes A Player

Since the obligations ledger (2026-11-15), what a resident owes a player is kept by character identity, across parks,
restarts and stops, and written as the goods move: a player's goods count as owed once Core reports them moved, and
stop being owed when Core reports them handed back, used (crafted, planted, placed) or forfeited by the request's end.
What is owed is never spare, traded, used, stored or given in relief. The resident hands it back by Villagers' own give,
at most what it carries, when that player next comes within 24 blocks of it or 48 of its village and it is free and not
at the hunger edge (a starving one too: what it owes may be the only food it carries). It is offered once while the
player stays, and again when the player leaves and comes back or after ten minutes, so a hand-back that fails (the
player's inventory full) does not repeat each pass. A debt it does not carry stays owed and is said in a warning. Where
it carries too little for a player and its village's store both, the player is served first. A resident that dies or is
replaced drops it with its body.

Operators: when Core cannot say whether an exchange moved (its `REVIEW_REQUIRED`, after a crash), Villagers settles that
exchange's rows by what the resident carries and logs a warning beginning "Core cannot say whether exchange". Clear
Core's review file for an exchange only after that warning for it: cleared before, Villagers reads the exchange as not
found and settles it as not moved.

### Planting For A Player

Since 3.7 a resident plants one sapling or crop seed for a player (Minds' item 23). Villagers decides where and at what
price; Minds words it and asks the player's consent. What Minds sends and gets back:

1. `plantQuote(holder, actorId, playerId, item, playerGives)` judges a planting against the block the player looks at
   now. When `playerGives` is exactly one of `item` it is the player's own, planted for nothing, and only the place is
   judged; otherwise the village's store sells one `item` at the price `storeQuote` would ask (`store_short`,
   `price_too_low` with counters). Which saplings and seeds the store sells comes from `storePrices`.
2. After the player's consent to `playerGives`, `submit` a `Plant(item, playerGives)` within a minute of the quote:
   the place is the one the player looked at when `plantQuote` last answered for this player and resident (by the time
   it right-clicks the resident to agree it looks at the resident), judged again where it stands; none fresh is
   `no_place`. It runs `taking_seed` (the player's own) or `fetching_from_store`
   and `exchanging` (the village's), then `planting`, and ends `COMPLETED planted`. The place is read again just before
   the planting; soil changed, or something above it a planting does not replace, ends it `FAILED plant_place_changed`.

The place: the block the player looks at within 6 blocks, which must be natural soil for a sapling (grass, dirt,
podzol, coarse or rooted dirt, moss, mud) or farmland for a seed, with air above it or only what a planting replaces in
the game (short or tall grass, a fern, a dead bush, a snow layer; never a crop, a sapling, a flower, a vine, glow lichen
or leaf litter, and the refusal's words say so); within 12 blocks of the village's
height and 96 of its centre (`place_out_of_reach`); never a path (`place_unsuitable`), and never on a column the village
keeps clear of gardens: its buildings, doorways, beds, features, plots and their frames, quarry, pits and wall line
(`place_kept_clear`). Nothing in view is `no_place`; anything but a sapling or seed is `not_plantable`.

Ended unplanted, it ends with its code (Core's failure reads `plant_failed_<code>`); the player's own item is owed back,
and the price unless the player left or cancelled, as under "What A Resident Owes A Player"; the village's goes back to
its chests.

### Placing For A Player

Since 3.9 a resident places blocks a player hands over (Minds' item 23, kept small: "build small things"). Only the
player's own blocks; nothing from the store and no pay. What Minds sends and gets back:

1. `placeQuote(holder, actorId, playerId, blocks)` judges a placing against the block the player looks at now and the
   way it faces, and remembers that place for this player and resident for a minute. The quote gives and asks nothing.
   Refusals: `not_placeable`, `no_place`, `place_unsuitable`, `place_out_of_reach`, `place_kept_clear`, `beside_door`.
2. After the player's consent naming exactly `blocks`, `submit` a `Place(blocks)` within the minute: it uses the place
   quoted, judged again as the blocks stand. It runs `taking_blocks`, then `placing`, and ends `COMPLETED placed`. Each
   cell is read again just before its block goes; one no longer acceptable ends it `FAILED place_cell_changed`, the
   blocks not placed owed back.

What: up to 8 planks, logs, cobblestone, stone, stone bricks, bricks, slabs or fences, or one torch or lantern; never a
door, chest, barrel, crafting table, furnace or bed (they would close a way or join the village's features), nor
anything that falls, flows, burns, explodes or spreads. Where: the first block on top of the block looked at, the rest
in a straight line from it the way the player faced; each cell air, or only what a placed block replaces in the game
(short or tall grass, a fern, a dead bush, a snow layer; never a crop, a sapling, a flower, a vine, glow lichen or leaf
litter, and the refusal's words say so), on solid ground (never water, lava or fire, never on a path or a field's farmland), within 12 blocks of the village's height and 96 of its centre, on no column the village keeps clear of
gardens, and beside no door. Ended before all are placed, the unused blocks are owed back as under "What A Resident
Owes A Player"; Core's failure reads `place_failed_<code>`. A
disliked player is refused `disliked`, as for any favour.

### Operator Switch

`requests.enabled-kinds` in Villagers' `config.yml` lists the kinds Villagers carries out.
The bundled default enables `follow`, `stay`, `come_here`, `go_to`, `give`, `trade`, since 3.2 `lead`, since 3.4
`sell_from_store`, since 3.5 `craft_to_order`, since 3.6 `hire`, since 3.7 `plant` and since 3.9 `place`; `take`, `fight` and `defend` stay off until the maintainer enables them
(2026-11-09). A server whose configuration lists its kinds has the newer kinds only once they are added there.

## Dispositions

`dispositions()` (since 2.5, server thread only) keeps a few stable traits of each character that
Villagers applies in its own behavior, so a consumer that gives a character a persona maps it once
and is never asked per decision (a stingy character shares less with the other
villagers, without Minds stepping in for every trade).

- `set(holder, identityId, Map<VillagerDisposition, Double>)` replaces the character's whole set.
  Only `epicai-minds` (`VillagerDispositionService.HOLDER`) may set it. Each value lies within
  0.0 to 1.0; a kind left out, or an empty map, reads `VillagerDisposition.NEUTRAL` (0.5), which
  is Villagers' behavior without dispositions. Refusals: `UNAUTHORIZED holder_not_allowed`,
  `NOT_FOUND resident_not_found` (not in the roster), `INVALID disposition_out_of_range` or
  `disposition_arguments_required`, `UNAVAILABLE disposition_store_failed`.
- `get(identityId)` reads it back, neutral when none is set.
- Values are kept by identity in Villagers' database and survive restarts. A replacement is a new
  identity and starts neutral; a character's values are forgotten when it dies, is replaced or is
  removed.

What each does:

| Disposition | 0.0 | 0.5 (neutral) | 1.0 |
| --- | --- | --- | --- |
| `GENEROSITY`, hand-over to a needy neighbour | shares nothing | what its role can spare (keeps 16 food, 4 for a baker or crop farmer; a neighbour with no food gets anything above 4) | food down to the 4 it needs itself |
| `GENEROSITY`, a player's `GIVE` request | keeps 16 food back | keeps 4 food back | keeps 4 food back |
| `SOCIABILITY`, a right-click greeting | no greeting | `greetings.hold-ticks` (100) | twice as long, at most 600 ticks |
| `SOCIABILITY`, encounters (since 2.9; the lower of the two residents') | never stops to talk | 0.25 chance per check, 170 ticks | 0.5 chance per check, 240 ticks |
| `SHREWDNESS`, a trade with a player (since 2.11) | asks a quarter under value | asks value | asks a quarter over value |

Values in between scale linearly. Work kit a role needs (a guard's sword, a farmer's hoe) is
never shared, whatever the generosity.

## Encounters

`encounters()` (since 2.9, server thread only) reports two residents of one village who have
stopped to face each other for a while. When they stop is Villagers behavior; what they say,
remember and come to think of each other is the consumer's. No consumer can start one or choose the
pair.

When one starts. Every 40 ticks Villagers pairs the free residents of each village. A free
resident is awake in its active phase, not on duty, in a village whose alarm is down, outside a
reflex episode, under no conversation hold, not carrying out a resident request, and doing no other
Villagers task: only idle or roaming residents stop, so an encounter never leaves a task pending.
A pair stops when:

- they have just finished a hand-over within 6 blocks (`HAND_OVER`; the giver is `first`), or
- they are within 4 blocks across and 2 up or down: `AT_FEATURE` when they meet within 8 blocks of
  the meeting well or at the village's gather building, otherwise `PASSING`.

The chance per check is 0.5 times the lower of the two `SOCIABILITY` dispositions (twice that
after a hand-over), and none at 0.0. Residents talk to each other to be heard: where a player is
within 24 blocks of the pair, they stop from up to 6 blocks apart and the chance doubles again. An encounter lasts 100 ticks plus up to 140 more by that same
sociability (170 at neutral). Each resident then waits 2 minutes (2,400 ticks) before another, a pair
waits 10 minutes (12,000 ticks) before meeting again, and at most 2 encounters run in a village at
once.

How it looks. Villagers holds both residents itself, as it holds a greeting (holder
`epicai-villagers`, reason `encounter`, each focused on the other's body). Their routes stop and Core
turns each toward the other. When it ends they go on with their day. With no words, an encounter is
two neighbours pausing face to face.

For live tests an operator can start one at once with `/epicaivillagers meet <resident> <resident>`
(names or actor id prefixes): both must be free as above and within 16 blocks across and 4 up or
down in one village; waits, the village limit, sociability and chance do not apply. A refusal names
what keeps a resident (its phase, duty, the alarm, a reflex, the task or owner that drives it, or a
hold). A player can instead run `/epicaivillagers meet near [within <seconds>]` (up to 300): the two
free residents within 24 blocks of it and 16 of each other, nearest it, start at once; with `within`,
Villagers keeps looking on each pass until such a pair exists or the time is up, then answers once.
It is reported like any other encounter, with the cause its place gives.

Reading and extending:

- `current()` lists encounters under way, oldest first. `get(encounterId)` reads one, or
  `NOT_FOUND encounter_not_found` once it has ended.
- `VillagerEncounter` holds:
  - `encounterId` and `villageKey`.
  - `first` and `second`, each a `VillagerEncounterParty` of `actorId` (find the bodies and who can
    hear them through Core) and `identityId` (the character; a replacement starts clean).
  - `cause`, the occasion.
  - `deal` (since 2.13), for cause `TRADE` the deal the two tried, as it stands now; empty otherwise.
  - `startedTick` and `endsTick`, and `ticksLeft(now)`.
- `extend(holder, encounterId, ticks)` moves the end later so the residents have time to be heard.
  Only `epicai-minds` (`VillagerEncounterService.HOLDER`) may extend. `ticks` lies within 1 to 600;
  the end is clamped to 600 ticks from the start, and a clamped extension succeeds with the clamped
  end. Refusals: `UNAUTHORIZED holder_not_allowed`, `INVALID extension_out_of_range` or
  `encounter_arguments_required`, `NOT_FOUND encounter_not_found`.
- Off the server thread every call answers `UNAVAILABLE server_thread_required`; before the runtime
  runs, `UNAVAILABLE villagers_runtime_not_started`.

Events. `subscribe(listener)` delivers `VillagerEncounterEvent`s on the server thread from inside
the Villagers pass, and `recent(afterSequence, max)` replays the last 256 of this process; they are
not durable across restarts and have their own sequence. Kinds are `STARTED`, `EXTENDED` (carrying
the new end), `DEAL` (since 2.13, carrying the encounter with its deal; see below) and `ENDED`, which
carries one of these `endReason`s:

| Reason | Meaning |
| --- | --- |
| `expired` | it ran its time |
| `engaged` | another plugin's hold, a resident request, or a player's greeting took one of them; a player's conversation always wins |
| `reflex` | Core's reflexes took one of them |
| `alarm` | the village's alarm rose, or one of them was called to duty |
| `phase` | one of them left its active phase (going home, to bed) |
| `gone` | one of them is no longer in the world |
| `stopped` | Villagers' runtime stopped or parked the residents |

The other resident is let go as soon as an encounter ends. A consumer that starts a conversation
with either resident simply calls `engage`: its hold replaces Villagers' hold, as it replaces a
greeting.

### Trades Between Residents

Since 2.13 residents buy what they wish for from each other. It is Villagers behavior from start to
finish: who trades, the price and whether a deal is struck follow one rule with no randomness and
no model. A consumer reads the deal afterwards, so a resident can speak of it.

What starts one. Every 100 ticks each village with no trade under way may start one. The buyer is
a free resident with an unfilled wish; the seller is the nearest free neighbour of its village that
can spare a catalog-priced item the wish accepts.

- A want is always a trade. A need is handed over for nothing as before, and becomes a trade only
  with a seller whose `GENEROSITY` is below neutral.
- The buyer needs something to pay with that the seller values, taken in this order: goods one of
  the seller's wishes accepts, emeralds, any other priced spare. With nothing, no trade starts.
  Residents start without emeralds and Villagers pays no wages (barter only), so
  trades are barter until a village's miners find emeralds.
- Free means free as for an encounter: awake in its active day, off duty, no alarm, no reflex, no
  hold, no resident request, no other Villagers task. A resident a consumer holds is never chosen.
- A farmer, forester or keeper at field work proper (harvesting, tilling, planting, walking to a
  tree or felling it, tending animals), and a resident gathering berries or seed grass, also
  counts as free, but only for a deal the rule already
  prices; a failed haggle happens only between idle residents. The buyer's work session is cut
  short when the trade starts. The seller works on until the buyer is within 8 blocks and is then
  stopped at its next safe point: a stroke Core is committing finishes first, and a worker
  collecting drops or on a chest trip is waited for. If the seller moved on meanwhile the buyer
  walks once more. A session cut short this way ends as it does for a conversation hold, with
  nothing counted against the plot or tree.
- Each resident trades at most once in 12,000 ticks (ten minutes); a pair that found no price
  waits 24,000; one trade runs per village at a time.

How it goes. The buyer walks to the seller. Within 3 blocks both stop face to face in an encounter
of cause `TRADE` (`first` is the seller, `second` the buyer), which lasts and is extended like any
other, and the outcome is decided at once.

The rule, on the 2.11 appraiser ("Bargaining"):

- The seller's floor is the least whole count of the payment item worth, to it, what it gives ×
  `(0.75 + 0.5 × SHREWDNESS)` × `(1.25 − 0.5 × GENEROSITY)`. A generous seller asks a neighbour
  up to a quarter less, a stingy one up to a quarter more. `GENEROSITY` moves the price only
  between residents, never with a player.
- The buyer's ceiling is the most whole count of the payment item it would give: the goods' worth
  to it, wish premium included, measured against the payment's worth to it by its own
  `0.75 + 0.5 × SHREWDNESS`, and never more than it can spare.
- There is a deal when the floor is no greater than the ceiling. The price is the floor plus the
  seller's share of the gap, its `SHREWDNESS ÷ (its + the buyer's)` (half when both are 0), rounded
  up, never above the ceiling.
- The goods are as many as the wish misses and the seller spares; when only a smaller lot finds a
  price, the largest such lot. One item kind moves each way.
- `rounds`, 1 to 4, is `1 + 2 × (the two SHREWDNESS values added)`, rounded: how hard it was, for
  the telling only. Nothing is simulated. A deal whose floor equals its ceiling reads 1: there was
  no gap to haggle over, which is common when goods are cheap and prices are whole items.

`VillagerDeal` holds `dealId`, `villageKey`, `encounterId`, `seller` and `buyer` (each a
`VillagerEncounterParty`), `sellerGives` and `buyerGives` (one line each), `outcome`, `code`,
`rounds`, `sellerFloor` and `buyerCeiling` (whole counts of the payment item), `decidedTick` and
`endedTick`.

| Outcome | Final | `code` | Meaning |
| --- | --- | --- | --- |
| `AGREED` | no | `agreed` | they agreed and Core is moving the goods, usually a second or two; do not remember or voice it as done |
| `STRUCK` | yes | `struck` | the goods changed hands |
| `NO_DEAL` | yes | `price_too_low`, `nothing_to_pay` | no price: the buyer would not pay the floor, or would but cannot spare that many. `sellerFloor` is what the seller asked and `buyerGives` the buyer's best offer (`buyerCeiling` of the payment item, or no line at 0): "she wanted three, I offered two" |
| `FAILED` | yes | Core's exchange code, `exchange_timed_out`, `cancelled`, `stopped` | they agreed, but nothing moved (someone's inventory changed, a hold took one of them) |

Reading it:

- `current()` and `get(encounterId)`: the `TRADE` encounter's `deal()` is set in the pass the two
  stop, and replaced when an `AGREED` deal becomes final. A polling consumer needs nothing else.
- `deals(identityId)` returns that character's last 8 final deals, as seller or buyer, newest
  first; `INVALID identity_required` for null. It is kept in memory for this server process, so
  store what you want kept.
- A `DEAL` event is published when the deal is decided and again when an `AGREED` one becomes
  final, the latter even after the encounter has ended.

A consumer's `engage` on either resident ends a trade walk on the next pass and never waits for
it; during the second an exchange takes, it is cancelled unless Core is already committing it. A
resident request for a resident walking to a trade is refused `resident_busy`, as for a hand-over.

Limits of 2.13: same village only, one item kind each way, no memory of past deals in the price
and no favour between particular residents, and no config switch; the figures are constants
(`VillagerNeighbourTrades`, `VillagerNeighbourDealRule`). The runtime update line of the activity
log counts deals struck, not struck and failed. For a live proof, a player runs
`/epicaivillagers trade near`: one trade is set up between two free residents within 24 blocks
of it for whom the rule finds a price now, waits ignored; when none is, the answer counts the
free residents, those with a wish, and the pairs with a spare, with something to pay and with a
price. `/epicaivillagers trade stage` first gives the two free residents of one village nearest the
player what a trade needs (8 oak logs to a seller, 32 bread to a buyer that wishes for barricade
blocks), through Core as their owner. Both are operator levers, not play.

## Speech

`speech()` (since 2.10, server thread only) shows a consumer's line over a resident's head:
`say(holder, actorId, text, ticks, audience)` puts it on the resident's Core overhead label for
`ticks`, then the resident's usual label comes back. A newer line replaces the one showing. It
changes no hold, route or facing; in an encounter the two already face each other. It answers
the server tick at which the line ends.

Consumer lines are Core23 CAPTURED_ONLY publications: original UUID allowlist, absolute host-UTC
deadline computed once as duration*50ms, exact actor/character/body/world and Core revision retained.
Core defaults the display hidden before tracking and enforces expiry on restore and the first
server tick at/after the deadline. No online-player subtraction, new-join widening or public fallback.
The returned tick is a policy scheduling aid, not permission to extend the UTC deadline under lag.
V expiry/stop clears only its exact original writer/revision using body/world CAS; identical newer
or foreign labels, warnings and replacement characters/bodies survive. Unavailable/lost replies
remain uncertain, never value-matched cleanup. Native acceptance is not proof a player rendered it.
Public names remain durable PUBLIC_EXCEPT labels with actual player preferences. Ordinary warnings
retain their existing public scope with a100tick/5second deadline. Name sync does not overwrite a
restored still-live captured line or a foreign publication; it restores the name after Core expiry.

Rules:

- Only `epicai-minds` (`VillagerSpeechService.HOLDER`) may say lines.
- The resident is in an encounter under way or under the caller's own conversation hold.
- `text` is plain; runs of whitespace (line breaks included) become one space, and the result has 1
  to 128 characters (Core's label bound). Villagers refuses a longer line rather than shortening it.
- `ticks` lies within 20 to 200.
- `audience` is the immutable original captured UUID allowlist,1..1024 non-null entries. Offline
  captured UUIDs are not discarded; they may see it on reconnect before expiry. A new/uncaptured
  UUID cannot see it. While speech occupies the slot, an excluded player sees no resident label.
- A warning Villagers itself is calling over the resident (danger, a theft seen) is never covered;
  Villagers' own warning replaces a consumer's line.
- A reply longer than 128 characters may be paged: say each page when the last one ends (at the
  tick `say` answered; no gap is needed, the label switches at once), passing the audience again each
  time: drop players who left hearing, and add none who were not there when the reply was made if it
  was worded for the listeners present then (Minds does this). If a page is refused (`villagers_line_showing`, `resident_not_in_talk`), drop the rest;
  the chat line still carries the whole reply.

Refusals: `INVALID speech_arguments_required`, `UNAUTHORIZED holder_not_allowed`,
`INVALID text_out_of_range`, `INVALID duration_out_of_range`, `INVALID audience_required`, `INVALID audience_out_of_range`,
`CONFLICT resident_not_in_talk`, `CONFLICT villagers_line_showing`, `UNAVAILABLE label_unavailable`
(Core could not put the label up, as with no live body), `UNAVAILABLE server_thread_required` and
`UNAVAILABLE villagers_runtime_not_started`.

## Optional Literal Warning Presenter (5.2)

`warnings().register(VillagerWarningService.HOLDER,presenter)` installs one optional Minds-owned
presenter on the server thread. `present(VillagerLiteralWarning,VillagerWarningDelivery)` receives
only the current captured speaker profile, the exact offending playerUUID and Villagers' literal
words. Preserve those words and send immediately to that UUID only, without a talk-permission
check, recipient search, queue, model call or label write. Immediately after successful actual send,
call `delivery.delivered()`. It acknowledges once during that callback; duplicate, late or off-thread
acknowledgements fail. It does not certify client rendering or an unknown send outcome.

Absent/refused/throwing-before-ack presentation retains the existing standalone private chat
`<ResidentName> literal`. A formatter error after acknowledged send never sends the fallback again.
Villagers still owns its overhead warning, witness/offence policy and original audience; this hook
publishes no new event or memory. Offline/missing/replaced speaker context does not invoke it.
The returned registration has an idempotent token-scoped `close()` safe on any thread. A second
registration conflicts while one is active. Close at consumer disable; Villagers also withdraws it
on the actual optional plugin disable event and on its own shutdown. Old tokens cannot clear a
new registration, and a stopped old service cannot reopen. Villagers requires no Minds dependency.

## What Villagers Does Not Offer

- No dialogue, memory, personality, or inference: those stay in the consumer.
- No movement, inventory, or world mutation under a consumer's control. Villagers moves a
  resident or its items only for a resident request it has judged and carries out itself;
  submit Core requests directly only for actors the consumer owns.
- No label control for consumers: the overhead name and profession come from
  the roster, shown to everyone or, when the operator enables per-player
  labels, hidden by each player who chooses to. A consumer can only show a
  short-lived line through `speech()`.

### Loaded-boat travel runtime

Villagers transiently permits BOAT/CHEST_BOAT travel for its actual current owned resident
bodies while its runtime is active. Existing task owners still decide every goal under their
schedule, hunger, alarm, route and work rules; this permission creates no task and changes no
price or consent. Core chooses useful complete loaded-boat trips under the original physical
goal, ordinary processing cap and native physics/events. A free empty player-placed boat may be
temporarily borrowed under the maintainer's agreed contract; no persistent village ownership is inferred.
Carried placement/recovery and land-mount travel are not claimed.

Rest, park, stop, incomplete capture, replacement, body/authority loss withdraw permission. A
lost or refused withdrawal remains uncertain and prevents a new positive grant; successful
permission withdrawal does not prove native detachment. `boats <resident>` is an operator-only
bounded read of the joined original root/body/world and actual native phase/vehicle position.
A missing trip never proves arrival or cleanup; ordinary navigation status owns goal completion.
No caller waypoints, steering, item supply, new switch or public Villagers API change is added.

### Private player possessions

Generic request offers and resident/store/craft/hire prices are not evidence of what a player
possesses. Buy entries describe the resident's own wishes and Core catalog, regardless of the
player's hidden hotbar/backpack. Do not word these as things the resident saw the player carry.
Villagers may privately validate the specific items a consented submission would take; a refusal
reports only those requested lines, never a list or count of unrelated private possessions.
Visible hand/armor evidence and facts actually told/shown/handed over are separate consumer inputs.
