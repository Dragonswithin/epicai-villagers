package ai.epic.villagers.defence;

import java.io.IOException;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.InventoryHolder;

/**
 * Paper adapter that turns offences against residents into warnings and hostility, spoken by
 * the residents themselves.
 *
 * <p>Two offences are seen here, through the {@link VillagerResidentLookout} the runtime binds
 * ({@link #bind}):</p>
 * <ul>
 *   <li>Trespass: a player opens a container block (a chest, barrel, furnace and the like), or
 *       breaks a block, inside a resident's home, and an awake resident sees them do it. The
 *       witness says the warning; nothing unseen counts.</li>
 *   <li>Striking: a player hurts a resident, in melee or with a projectile they shot. The
 *       damage done counts ({@link VillagerHostilityLedger#strike}): a light hit only earns a
 *       warning from the resident struck, so a mis-click soon passes, and a kill turns the
 *       village hostile at once.</li>
 * </ul>
 * <p>The ledger decides; its standings are saved after every change
 * ({@link VillagerHostilityStore}), and a failed save is logged while the standing is kept in
 * memory. {@code /epicaivillagers hostility} and the AI tools' {@code pardon_player} read what stands
 * against a player here and clear it ({@link #held}, {@link #pardon}), and find the player through
 * {@link #players}. The warnings are a resident's lines, said above its head and in the offending player's
 * chat ({@link VillagerResidentLookout#say}). Players
 * with the {@value #EXEMPT_PERMISSION} permission (default false) and spectators commit no
 * offence. A village that turns hostile, or a hostile player who offends again, is reported to
 * the lookout where it happened, so guards are called and sent at once; afterwards guards and
 * lookouts that see a hostile player answer it through {@link #hostile}. Events are
 * read at {@code MONITOR} priority and only when no other plugin cancelled them.
 * Server-thread only.</p>
 */
public final class VillagerVillageDefence implements Listener {
    /** Permission that keeps a player from ever offending a village. */
    public static final String EXEMPT_PERMISSION = "epicai.villagers.defence.exempt";

    private final VillagerHostilityLedger ledger;
    private final VillagerHostilityStore store;
    private final VillagerKnownPlayers players;
    private final Logger logger;
    private VillagerResidentLookout residents = VillagerResidentLookout.NONE;

    /**
     * Creates the adapter.
     *
     * @param ledger the hostility ledger, loaded from the store
     * @param store where the ledger is kept
     * @param players finds and names the players on record
     * @param logger plugin logger for save failures
     */
    public VillagerVillageDefence(
        final VillagerHostilityLedger ledger,
        final VillagerHostilityStore store,
        final VillagerKnownPlayers players,
        final Logger logger
    ) {
        this.ledger = java.util.Objects.requireNonNull(ledger, "ledger");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.players = java.util.Objects.requireNonNull(players, "players");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
    }

    /**
     * Sets how residents are found, seen through and spoken for.
     *
     * @param residents the runtime's lookout
     */
    public void bind(final VillagerResidentLookout residents) {
        this.residents = java.util.Objects.requireNonNull(residents, "residents");
    }

    /**
     * Reports whether a village holds a player hostile now.
     *
     * @param player the player
     * @param villageKey the village
     * @param world the village's world, whose full time measures forgiveness
     * @return true until the player is forgiven
     */
    public boolean hostile(final UUID player, final String villageKey, final World world) {
        return this.ledger.hostile(player, villageKey, world.getFullTime());
    }

    /** @return finds and names the players on record */
    public VillagerKnownPlayers players() {
        return this.players;
    }

    /**
     * Reads what stands against a player now. What has run out by its village's world is left out, though the ledger drops
     * it only at the next look.
     *
     * @param player the player
     * @param worlds a loaded world by ID, null for one that is not
     * @return their warning or hostility by village key, in key order; one whose world is not loaded counts, since its time
     *     is not known
     */
    public SortedMap<String, VillagerHostilityLedger.Standing> held(final UUID player, final Function<UUID, World> worlds) {
        final SortedMap<String, VillagerHostilityLedger.Standing> held = new TreeMap<>();
        this.ledger.standings().forEach((key, standing) -> {
            if (key.player().equals(player)) {
                final World world = world(key.villageKey(), worlds);
                if (world == null || !standing.over(world.getFullTime())) {
                    held.put(key.villageKey(), standing);
                }
            }
        });
        return held;
    }

    /** The world of a village, whose key is the slot of one of its beds, {@code world:x:y:z}; null when it is not loaded. */
    private static World world(final String villageKey, final Function<UUID, World> worlds) {
        try {
            return worlds.apply(UUID.fromString(villageKey.split(":", 2)[0]));
        } catch (final IllegalArgumentException noWorld) {
            return null;
        }
    }

    /**
     * Reads the file for a player, since {@link #pardon} only logs a save that failed.
     *
     * @param player the player
     * @return whether a warning or hostility against them is saved, which the next start would load
     * @throws IOException when the file cannot be read
     */
    public boolean saved(final UUID player) throws IOException {
        return this.store.load().standings().keySet().stream().anyMatch(key -> key.player().equals(player));
    }

    /**
     * Forgives a player in every village. A save that fails is logged, and the pardon then lasts until the next start.
     *
     * @param player the player
     * @return true when any village held a warning or hostility against them
     */
    public boolean pardon(final UUID player) {
        final boolean pardoned = this.ledger.pardon(player);
        if (pardoned) {
            this.save();
        }
        return pardoned;
    }

    /** @return every warning and hostility on record, also those that have run out and were not looked at since */
    public java.util.Map<VillagerHostilityLedger.Key, VillagerHostilityLedger.Standing> standings() {
        return this.ledger.standings();
    }

    /** Counts breaking a block in a resident's home, when a resident sees it. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(final BlockBreakEvent event) {
        this.trespass(event.getPlayer(), event.getBlock().getLocation(), false);
    }

    /** Counts opening a container in a resident's home, when a resident sees it. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(final InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        final InventoryHolder holder = event.getInventory().getHolder(false);
        if (holder instanceof BlockInventoryHolder block) {
            this.trespass(player, block.getBlock().getLocation(), true);
        } else if (holder instanceof DoubleChest chest) {
            this.trespass(player, chest.getLocation(), true);
        }
    }

    /** Counts a player hurting a resident, by the damage done. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onResidentDamaged(final EntityDamageByEntityEvent event) {
        final Player player = attacker(event.getDamager());
        if (player == null || !this.offends(player)) {
            return;
        }
        final Optional<VillagerResidentLookout.Resident> victim =
            this.residents.byEntity(event.getEntity().getUniqueId());
        if (victim.isEmpty()) {
            return;
        }
        final double damage = event.getFinalDamage();
        final boolean lethal = event.getEntity() instanceof LivingEntity living && living.getHealth() - damage <= 0.0D;
        final VillagerHostilityLedger.Verdict verdict = this.ledger.strike(
            player.getUniqueId(), victim.get().villageKey(), damage, lethal, event.getEntity().getWorld().getFullTime()
        );
        final Optional<VillagerResidentLookout.Resident> speaker = lethal
            ? this.residents.witness(player.getUniqueId(), event.getEntity().getLocation())
                .filter(witness -> !witness.equals(victim.get()))
            : victim;
        speaker.ifPresent(resident -> {
            final String line = switch (verdict) {
                case WARNED -> "Ow! Watch it!";
                case CAUTIONED -> "Stop that, or I'll call the guards!";
                case HOSTILE -> lethal ? "Murder! Guards, guards!" : "Guards! Help!";
                case IN_GRACE, STILL_HOSTILE -> null;
            };
            if (line != null) {
                this.residents.say(resident.actorId(), line, player.getUniqueId());
            }
        });
        this.reportHostile(verdict, player, victim.get().villageKey(), player.getLocation());
        this.save();
    }

    private void trespass(final Player player, final Location location, final boolean container) {
        if (location.getWorld() == null || !this.offends(player)) {
            return;
        }
        final Optional<VillagerResidentLookout.Resident> owner = this.residents.homeOwner(location);
        if (owner.isEmpty()) {
            return;
        }
        final Optional<VillagerResidentLookout.Resident> witness =
            this.residents.witness(player.getUniqueId(), location);
        if (witness.isEmpty()) {
            return;
        }
        final VillagerHostilityLedger.Verdict verdict = this.ledger.trespass(
            player.getUniqueId(), owner.get().villageKey(), location.getWorld().getFullTime()
        );
        final boolean own = witness.get().actorId().equals(owner.get().actorId());
        final String line = switch (verdict) {
            case WARNED, CAUTIONED -> container
                ? (own ? "Hey! Stay out of my chest!" : "Hey! That's not your chest!")
                : (own ? "Hey! Leave my house alone!" : "Hey! That's not your house!");
            case HOSTILE -> "Thief! Guards, guards!";
            case IN_GRACE, STILL_HOSTILE -> null;
        };
        if (line != null) {
            this.residents.say(witness.get().actorId(), line, player.getUniqueId());
        }
        this.reportHostile(verdict, player, owner.get().villageKey(), player.getLocation());
        if (verdict != VillagerHostilityLedger.Verdict.IN_GRACE) {
            this.save();
        }
    }

    private void reportHostile(
        final VillagerHostilityLedger.Verdict verdict,
        final Player player,
        final String villageKey,
        final Location at
    ) {
        if (verdict == VillagerHostilityLedger.Verdict.HOSTILE || verdict == VillagerHostilityLedger.Verdict.STILL_HOSTILE) {
            this.residents.report(player.getUniqueId(), villageKey, at);
        }
    }

    private boolean offends(final Player player) {
        return player.getGameMode() != GameMode.SPECTATOR && !player.hasPermission(EXEMPT_PERMISSION);
    }

    private static Player attacker(final Entity damager) {
        if (damager instanceof Player player) {
            return player;
        }
        if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    private void save() {
        try {
            this.store.save(this.ledger);
        } catch (IOException failure) {
            this.logger.warning("EpicAI Villagers could not save " + VillagerHostilityStore.FILE_NAME + ": "
                + failure.getMessage());
        }
    }
}
