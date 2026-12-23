package ai.epic.villagers.defence;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * Which players each village has warned or holds hostile, by the rules the maintainer set (2026-10-19).
 *
 * <p>Two kinds of offence count against a village. Trespass ({@link #trespass}): a resident saw
 * the player open a container, or break a block, in a resident's home. Striking
 * ({@link #strike}): the player hurt a resident. A first offence only earns a warning, which
 * stands for {@link #WARNING_TICKS} after the latest offence and is then forgiven, so a
 * mis-click is soon forgotten. While warned:</p>
 * <ul>
 *   <li>another trespass after {@link #WARNING_GRACE_TICKS} makes the player hostile;</li>
 *   <li>strikes add up the damage they did: once it reaches {@link #HOSTILE_DAMAGE} the player
 *       is hostile, and below that each strike only renews the warning.</li>
 * </ul>
 * <p>A strike that kills a resident makes the player hostile at once, warned or not. Hostility
 * lasts {@link #FORGIVENESS_TICKS} after the latest offence, and each offence while hostile
 * pushes that end out again; once it passes the player is forgiven entirely. Times are the
 * village world's full time in ticks: five Minecraft days are 120,000 ticks and three minutes
 * 3,600. Standings belong to one village; other villages are unaffected. Bukkit-free and not
 * thread-safe; {@link VillagerHostilityStore} keeps it on disk.</p>
 */
public final class VillagerHostilityLedger {
    /** Five Minecraft days, how long hostility lasts after the latest offence. */
    public static final long FORGIVENESS_TICKS = 5L * 24_000L;
    /** Three minutes, how long a warning stands after the latest offence. */
    public static final long WARNING_TICKS = 3L * 60L * 20L;
    /** Five seconds after a warning in which a further trespass is not counted. */
    public static final long WARNING_GRACE_TICKS = 100L;
    /** Damage, in half-hearts, a warned player's strikes may add up to before the village turns hostile. */
    public static final double HOSTILE_DAMAGE = 8.0D;

    private final Map<Key, Standing> standings = new LinkedHashMap<>();

    /**
     * Records a trespass a resident saw.
     *
     * @param player the offending player
     * @param villageKey the village offended
     * @param gameTime the village world's full time
     * @return what the trespass changed
     */
    public Verdict trespass(final UUID player, final String villageKey, final long gameTime) {
        final Key key = new Key(player, villageKey);
        final Standing current = this.current(key, gameTime);
        if (current == null) {
            this.standings.put(key, new Standing(gameTime, 0.0D, OptionalLong.empty()));
            return Verdict.WARNED;
        }
        if (current.hostileUntil().isPresent()) {
            return this.stillHostile(key, current, gameTime);
        }
        if (gameTime - current.warnedAt() < WARNING_GRACE_TICKS) {
            return Verdict.IN_GRACE;
        }
        this.standings.put(key, current.hostile(gameTime));
        return Verdict.HOSTILE;
    }

    /**
     * Records a strike on a resident.
     *
     * @param player the striking player
     * @param villageKey the resident's village
     * @param damage the damage the strike did, in half-hearts
     * @param lethal whether the strike killed the resident
     * @param gameTime the village world's full time
     * @return what the strike changed
     */
    public Verdict strike(
        final UUID player,
        final String villageKey,
        final double damage,
        final boolean lethal,
        final long gameTime
    ) {
        final Key key = new Key(player, villageKey);
        final Standing current = this.current(key, gameTime);
        final double hurt = Math.max(0.0D, damage);
        if (current != null && current.hostileUntil().isPresent()) {
            return this.stillHostile(key, current, gameTime);
        }
        if (current == null) {
            final Standing warned = new Standing(gameTime, hurt, OptionalLong.empty());
            this.standings.put(key, lethal ? warned.hostile(gameTime) : warned);
            return lethal ? Verdict.HOSTILE : Verdict.WARNED;
        }
        final Standing renewed = new Standing(gameTime, current.damage() + hurt, OptionalLong.empty());
        if (lethal || renewed.damage() >= HOSTILE_DAMAGE) {
            this.standings.put(key, renewed.hostile(gameTime));
            return Verdict.HOSTILE;
        }
        this.standings.put(key, renewed);
        return Verdict.CAUTIONED;
    }

    /**
     * Reports whether a village holds a player hostile.
     *
     * @param player the player
     * @param villageKey the village
     * @param gameTime the village world's full time
     * @return true until the player is forgiven
     */
    public boolean hostile(final UUID player, final String villageKey, final long gameTime) {
        final Standing standing = this.current(new Key(player, villageKey), gameTime);
        return standing != null && standing.hostileUntil().isPresent();
    }

    /**
     * Forgives a player everywhere at once.
     *
     * @param player the player
     * @return true when any village held a warning or hostility against them
     */
    public boolean pardon(final UUID player) {
        return this.standings.keySet().removeIf(key -> key.player().equals(player));
    }

    /** @return every standing, for the store and the operator listing; one that has run out stays until it is looked at */
    public Map<Key, Standing> standings() {
        return Map.copyOf(this.standings);
    }

    /**
     * Puts back a standing the store read.
     *
     * @param key player and village
     * @param standing its warning and hostility
     */
    public void restore(final Key key, final Standing standing) {
        this.standings.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(standing, "standing"));
    }

    private Verdict stillHostile(final Key key, final Standing current, final long gameTime) {
        this.standings.put(key, current.hostile(gameTime));
        return Verdict.STILL_HOSTILE;
    }

    private Standing current(final Key key, final long gameTime) {
        final Standing standing = this.standings.get(key);
        if (standing == null) {
            return null;
        }
        if (standing.over(gameTime)) {
            this.standings.remove(key);
            return null;
        }
        return standing;
    }

    /** What one offence changed. */
    public enum Verdict {
        /** A first offence: the player is warned. */
        WARNED,
        /** Another strike that left the damage below {@link #HOSTILE_DAMAGE}: the warning is renewed. */
        CAUTIONED,
        /** A trespass inside the grace after a warning: not counted. */
        IN_GRACE,
        /** The player is now hostile. */
        HOSTILE,
        /** An offence while hostile: forgiveness moves out again. */
        STILL_HOSTILE
    }

    /**
     * A player and a village.
     *
     * @param player player UUID
     * @param villageKey village cluster key
     */
    public record Key(UUID player, String villageKey) {
        /** Validates both parts. */
        public Key {
            Objects.requireNonNull(player, "player");
            Objects.requireNonNull(villageKey, "villageKey");
        }
    }

    /**
     * One player's standing with one village.
     *
     * @param warnedAt full time of the latest warning
     * @param damage the damage the player's strikes did since the first warning, in half-hearts
     * @param hostileUntil full time the player is forgiven, when hostile
     */
    public record Standing(long warnedAt, double damage, OptionalLong hostileUntil) {
        /** Validates the damage and the hostility. */
        public Standing {
            if (!(damage >= 0.0D)) {
                throw new IllegalArgumentException("damage must be zero or more");
            }
            Objects.requireNonNull(hostileUntil, "hostileUntil");
        }

        /**
         * Reports whether this has run out, so that it counts no more. The ledger drops it at the next look.
         *
         * @param gameTime the village world's full time
         * @return true once the player is forgiven
         */
        public boolean over(final long gameTime) {
            final long end = this.hostileUntil.orElse(this.warnedAt + WARNING_TICKS);
            // A standing that would last longer than any standing can was made before the world's clock was set back (an
            // operator's "time set"); it counts as over, or it would outlast its term by whatever the clock lost.
            final long longest = this.hostileUntil.isPresent() ? FORGIVENESS_TICKS : WARNING_TICKS;
            return gameTime >= end || end - gameTime > longest;
        }

        private Standing hostile(final long gameTime) {
            return new Standing(this.warnedAt, this.damage, OptionalLong.of(gameTime + FORGIVENESS_TICKS));
        }
    }
}
