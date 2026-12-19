package ai.epic.villagers.population;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Maps Villagers-owned profession roles to the skin families of {@link VillagerSkinCatalog}.
 *
 * <p>Nine families (farmer, maritime, miner, forester, artisan, merchant, scholar-clergy, civic,
 * guard) dress every supported role; the catalog then picks one of the family's skins for the
 * character's gender. A role outside the mapping is unsupported for population.</p>
 */
public final class VillagerSkinPolicy {
    private static final Map<String, String> FAMILY_BY_ROLE = buildMappings();

    private VillagerSkinPolicy() {
    }

    /**
     * Returns the skin family for a role.
     *
     * @param roleId profession identifier
     * @return family identifier such as {@code farmer}
     * @throws IllegalArgumentException when the role has no family
     */
    public static String familyFor(final String roleId) {
        if (roleId == null || roleId.isBlank()) {
            throw new IllegalArgumentException("Profession role ID must not be blank.");
        }
        final String family = FAMILY_BY_ROLE.get(roleId.trim().toLowerCase(Locale.ROOT));
        if (family == null) {
            throw new IllegalArgumentException(
                "No Villagers skin family is mapped for profession role `" + roleId + "`."
            );
        }
        return family;
    }

    /** @return every skin family a role maps to */
    public static Set<String> families() {
        return Set.copyOf(FAMILY_BY_ROLE.values());
    }

    /**
     * Reports whether a role has a skin family.
     *
     * @param roleId profession identifier, possibly null
     * @return true when mapped
     */
    public static boolean supports(final String roleId) {
        return roleId != null
            && FAMILY_BY_ROLE.containsKey(roleId.trim().toLowerCase(Locale.ROOT));
    }

    private static Map<String, String> buildMappings() {
        final Map<String, String> mappings = new LinkedHashMap<>();
        map(mappings, "farmer",
            "farmer", "rancher", "shepherd", "swineherd", "stablemaster", "miller",
            "vintner", "brewer", "herbalist", "beekeeper", "field_laborer");
        map(mappings, "maritime",
            "sailor", "fisherman", "shipwright", "dockworker", "navigator", "harbor_master",
            "privateer", "smuggler", "pirate", "lighthouse_keeper", "fishmonger");
        map(mappings, "miner",
            "miner", "master_miner", "quarryman", "prospector", "stone_mason");
        map(mappings, "forester",
            "forester", "charcoal_burner", "hunter", "ranger", "trapper", "hermit");
        map(mappings, "artisan",
            "tanner", "blacksmith", "farrier", "carpenter", "cooper", "tailor", "weaver",
            "leatherworker", "jeweler", "glassblower", "potter", "baker", "butcher", "bard",
            "minstrel", "dancer");
        map(mappings, "merchant",
            "merchant", "trader", "innkeeper", "tavern_keeper", "barmaid", "gambler",
            "card_dealer", "courtesan", "madam", "fence", "underworld_fixer", "loan_shark",
            "pickpocket", "prostitute");
        map(mappings, "scholar-clergy",
            "cartographer", "scholar", "scribe", "alchemist", "apothecary", "physician",
            "monk", "priest", "gravekeeper", "mortician", "inquisitor");
        map(mappings, "civic",
            "reeve", "mayor", "noble", "steward", "tax_collector", "magistrate",
            "chancellor", "court_advisor");
        map(mappings, "guard",
            "guard", "town_guard", "guard_captain", "watchman", "knight", "squire",
            "mercenary", "warden", "jailor", "executioner", "bailiff", "sheriff", "bandit",
            "bandit_leader");
        return Map.copyOf(mappings);
    }

    private static void map(
        final Map<String, String> mappings,
        final String family,
        final String... roleIds
    ) {
        for (String roleId : roleIds) {
            if (mappings.putIfAbsent(roleId, family) != null) {
                throw new IllegalStateException(
                    "Duplicate Villagers skin-family mapping for role `" + roleId + "`."
                );
            }
        }
    }
}
