package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerGuardKit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Remembers the weapons and armour a crafter made for one named resident and then put into a village chest, so that
 * only that resident takes them from it while its wish for them stands ("Night guards first": "Gear
 * made for a guard is handed to that guard, and a village's first sets go to its night guards, so a night watch starts
 * as soon as one is equipped."). Live 2026-11-29 on the test server: "iron_boots for Hazel", a night guard, went to a chest
 * after the hand-over wait and "Guard Ada puts on iron_boots", a day guard, as did a copper helmet; neither village
 * had a night watch.
 *
 * <p>{@link VillagerCrafting} owns the one instance: it notes each such piece when its walk to the chest completes
 * ({@link #stored}) and drops the note once the resident is gone from its village or wishes for the piece no more
 * ({@link #retain}), which is also how a piece it has fetched is forgotten, its wishlist no longer naming it.
 * {@link VillagerStorehouse} asks how many of an item a chest keeps for residents other than the one at it
 * ({@link #keptForOthers(ActorId, String, ItemKey)}), and the order choice how many a village's chests keep for others,
 * so that a kept piece does not stand in for the next guard's ({@link #keptForOthers(String, ActorId, ItemKey)}).
 * A note is no stock: it never adds to what a chest holds, and a chest emptied by other hands just serves nobody.
 * Tools and lights are not kept so; the storehouse serves them as before. Memory only, so a restart forgets the notes
 * and the pieces lie in the chest for whoever wants them. Server-thread only.</p>
 */
final class VillagerMadeGearShelf {
    /**
     * One piece in a chest and whom it was made for.
     *
     * @param village the village whose chest holds it
     * @param chest the chest block, as {@code x,y,z}
     * @param item the piece
     * @param receiver the resident it was made for
     */
    record Kept(String village, String chest, ItemKey item, ActorId receiver) {
    }

    private final List<Kept> kept = new ArrayList<>();

    /**
     * @param item an item a crafter made
     * @return whether it is a weapon, a shield or a piece of armour, which a chest keeps for the resident it was made for
     */
    static boolean gear(final ItemKey item) {
        final String key = item.value();
        return VillagerGuardKit.CARRIED_WEAPONS.contains(item) || "minecraft:shield".equals(key) || key.endsWith("_helmet")
            || key.endsWith("_chestplate") || key.endsWith("_leggings") || key.endsWith("_boots");
    }

    /** Notes a piece a crafter has just put into a chest for the resident it made it for; anything but gear is not noted. */
    void stored(final String village, final String chest, final ItemKey item, final ActorId receiver) {
        if (gear(item)) {
            this.kept.add(new Kept(village, chest, item, receiver));
        }
    }

    /** @return how many of an item one chest keeps for residents other than this one */
    int keptForOthers(final ActorId taker, final String chest, final ItemKey item) {
        return (int) this.kept.stream().filter(piece -> piece.chest().equals(chest) && piece.item().equals(item)
            && !piece.receiver().equals(taker)).count();
    }

    /** @return how many of an item a village's chests keep for residents other than this one */
    int keptForOthers(final String village, final ActorId taker, final ItemKey item) {
        return (int) this.kept.stream().filter(piece -> piece.village().equals(village) && piece.item().equals(item)
            && !piece.receiver().equals(taker)).count();
    }

    /** @return the resident a chest keeps an item for other than this one, the first noted, for a line; null when none */
    ActorId keptFor(final ActorId taker, final String chest, final ItemKey item) {
        return this.kept.stream().filter(piece -> piece.chest().equals(chest) && piece.item().equals(item)
            && !piece.receiver().equals(taker)).map(Kept::receiver).findFirst().orElse(null);
    }

    /** @return whether no piece is kept for anyone now */
    boolean empty() {
        return this.kept.isEmpty();
    }

    /** Keeps only the notes whose resident still lives in the village and still wishes for the piece. */
    void retain(final Predicate<Kept> stands) {
        this.kept.removeIf(piece -> !stands.test(piece));
    }

    /** Forgets every note. */
    void clear() {
        this.kept.clear();
    }
}
