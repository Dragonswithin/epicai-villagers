package ai.epic.villagers.population;

import ai.epic.villagers.storage.VillagerVillageForget;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What becomes of everyone in a village that is forgotten: as {@link VillagerForgottenVillages#outcome} expects it before
 * anything is done, and as {@link VillagerForgottenVillages#forget} did it. Both use this one form, so the operator's lines
 * and the AI tools say the same, and two outcomes that differ show who fared otherwise than expected. An immutable value.
 *
 * @param scope the beds that take nobody any more and the characters that go with them; its fingerprint names exactly these
 * @param fates what becomes of each recorded resident, in bed order; a dead one is recorded until its replacement lives
 * @param replacements the replacements owed for a death in one of the beds, in bed order; none of them comes
 * @param owed what the characters of the scope owed players before
 */
public record VillagerForgetOutcome(
    VillagerVillageForget.Scope scope,
    List<Fate> fates,
    List<VillagerReplacementDebt> replacements,
    List<VillagerVillageForget.Owed> owed
) {
    /** Requires and copies every part. */
    public VillagerForgetOutcome {
        Objects.requireNonNull(scope, "scope");
        fates = List.copyOf(fates);
        replacements = List.copyOf(replacements);
        owed = List.copyOf(owed);
    }

    /**
     * What becomes of one resident. One that goes stays the same character, with its goods and debts; one that is removed is
     * lost with everything it carries.
     *
     * @param resident the resident as recorded in the forgotten village
     * @param goesTo the key of the village that takes it as a guest, empty for one that is removed
     * @param reason why it is removed, in words that fit in brackets behind its name; empty for one that goes
     */
    public record Fate(VillagerResident resident, Optional<String> goesTo, String reason) {
        /** Requires a reason for a removal, and none for a journey. */
        public Fate {
            Objects.requireNonNull(resident, "resident");
            if (goesTo.isPresent() != reason.isBlank()) {
                throw new IllegalArgumentException("A resident goes to a village, or is removed for a reason.");
            }
        }

        /** @param resident a resident @param village the village that takes it @return that it goes there */
        public static Fate goes(final VillagerResident resident, final String village) {
            return new Fate(resident, Optional.of(village), "");
        }

        /** @param resident a resident @param reason why it cannot go anywhere @return that it is removed */
        public static Fate removed(final VillagerResident resident, final String reason) {
            return new Fate(resident, Optional.empty(), reason);
        }
    }

    /** @return the residents who go to another village */
    public List<Fate> travelling() {
        return this.fates.stream().filter(fate -> fate.goesTo().isPresent()).toList();
    }

    /** @return the residents who are removed */
    public List<Fate> removed() {
        return this.fates.stream().filter(fate -> fate.goesTo().isEmpty()).toList();
    }

    /** @return the identities of the characters who are gone for good: everyone of the scope who does not travel */
    public List<String> lost() {
        final Set<String> travelling = this.travelling().stream().map(fate -> fate.resident().identityId().toString())
            .collect(Collectors.toSet());
        return this.scope.identities().stream().filter(identity -> !travelling.contains(identity)).toList();
    }

    /** @return what those owed players, which is dropped with them */
    public List<VillagerVillageForget.Owed> dropped() {
        final Set<String> lost = Set.copyOf(this.lost());
        return this.owed.stream().filter(debt -> lost.contains(debt.identity())).toList();
    }
}
