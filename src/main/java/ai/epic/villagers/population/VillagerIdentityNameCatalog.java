package ai.epic.villagers.population;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Deterministically chooses a fresh gender-appropriate village identity name. */
final class VillagerIdentityNameCatalog {
    private static final String[] MALE_NAMES = {
        "Aaron", "Adam", "Adrian", "Aiden", "Albert", "Alec", "Alexander", "Alfred",
        "Amos", "Andrew", "Anton", "Archer", "Aron", "Arthur", "Asher", "August",
        "Axel", "Basil", "Beckett", "Benedict", "Benjamin", "Bennett", "Blake", "Bram",
        "Brendan", "Brian", "Bruce", "Caleb", "Callum", "Calvin", "Cedric", "Charles",
        "Clark", "Colin", "Conrad", "Corbin", "Cyrus", "Dale", "Damian", "Daniel",
        "Daren", "David", "Dean", "Declan", "Derek", "Dominic", "Douglas", "Dylan",
        "Edgar", "Edmund", "Edward", "Elias", "Elijah", "Elliot", "Ellis", "Emmett",
        "Eric", "Ethan", "Evan", "Felix", "Finn", "Francis", "Franklin", "Frederick",
        "Gabriel", "Gareth", "Garrick", "Gavin", "George", "Gerald", "Gideon", "Graham",
        "Grant", "Gregory", "Griffin", "Hale", "Harold", "Henry", "Hugh", "Hugo",
        "Ian", "Isaac", "Ivan", "Jack", "Jacob", "James", "Jasper", "Joel",
        "John", "Jonas", "Jonathan", "Joren", "Joseph", "Julian", "Kellan", "Kenneth",
        "Kevin", "Kit", "Lachlan", "Laurence", "Leo", "Leon", "Liam", "Logan",
        "Louis", "Lucas", "Lucian", "Luke", "Malcolm", "Marcus", "Marek", "Martin",
        "Mason", "Matthew", "Maxwell", "Micah", "Miles", "Milo", "Morgan", "Nathan",
        "Neil", "Nicholas", "Noah", "Nolan", "Oliver", "Oren", "Oscar", "Owen",
        "Patrick", "Paul", "Perrin", "Peter", "Philip", "Quentin", "Quinn", "Ralph",
        "Raymond", "Reed", "Remy", "Rhys", "Richard", "Robert", "Robin", "Ronan",
        "Rowan", "Russell", "Samuel", "Sebastian", "Seth", "Shane", "Silas", "Simon",
        "Stephen", "Sullivan", "Theodore", "Thomas", "Tobias", "Tomas", "Tristan", "Ulric",
        "Vance", "Victor", "Vincent", "Walter", "Warren", "Wesley", "William", "Wyatt",
        "Xavier", "Yorin", "Zachary", "Zane"
    };
    private static final String[] FEMALE_NAMES = {
        "Ada", "Adelaide", "Adele", "Adriana", "Agatha", "Agnes", "Aileen", "Alana",
        "Alba", "Alice", "Alicia", "Alina", "Alma", "Amara", "Amelia", "Amy",
        "Anabel", "Anita", "Anna", "Annette", "April", "Aria", "Astrid", "Audrey",
        "Aurora", "Beatrice", "Bella", "Beth", "Bianca", "Brina", "Camilla", "Cara",
        "Carla", "Carmen", "Cassandra", "Celia", "Charlotte", "Clara", "Cora", "Dahlia",
        "Dana", "Daphne", "Della", "Diana", "Dora", "Dorothy", "Eden", "Edith",
        "Eleanor", "Elena", "Elin", "Elise", "Eliza", "Ella", "Ellen", "Eloise",
        "Elsa", "Emily", "Emma", "Erin", "Esme", "Estelle", "Esther", "Eva",
        "Evelyn", "Faith", "Faye", "Fiona", "Flora", "Frances", "Freya", "Gabrielle",
        "Gemma", "Georgia", "Gillian", "Grace", "Greta", "Gwen", "Hannah", "Hazel",
        "Helena", "Holly", "Hope", "Ida", "Imogen", "Irene", "Iris", "Isabel",
        "Ivy", "Jane", "Jessa", "Joan", "Julia", "June", "Kara", "Kate",
        "Katherine", "Keira", "Lana", "Laura", "Leah", "Lena", "Lila", "Lily",
        "Lina", "Lorelei", "Louisa", "Lucy", "Lydia", "Mabel", "Mae", "Mara",
        "Margaret", "Maria", "Marina", "Martha", "Mary", "Matilda", "Maya", "Megan",
        "Melanie", "Mia", "Miriam", "Naomi", "Natalie", "Nina", "Nora", "Olive",
        "Olivia", "Opal", "Orla", "Paige", "Pearl", "Penelope", "Petra", "Phoebe",
        "Rachel", "Rebecca", "Rina", "Rose", "Roselyn", "Ruby", "Ruth", "Sabine",
        "Sadie", "Sara", "Selena", "Sela", "Sienna", "Sofia", "Stella", "Sylvia",
        "Talia", "Tessa", "Thea", "Theresa", "Una", "Valerie", "Vera", "Victoria",
        "Violet", "Vivian", "Wendy", "Willa", "Willow", "Winifred", "Yara", "Zara",
        "Zelda", "Zoe"
    };

    /**
     * Selects a name not in the reserved set, seeded by the identity and profession.
     *
     * @param genderId {@code female} selects the female list; anything else the male list
     * @param professionId profession mixed into the seed
     * @param identityId character identity mixed into the seed
     * @param reservedNames names already in use, compared case-insensitively
     * @return a fresh name, suffixed with {@code -N} once the plain list is exhausted
     */
    String select(
        final String genderId,
        final String professionId,
        final UUID identityId,
        final Set<String> reservedNames
    ) {
        final String[] candidates = "female".equalsIgnoreCase(genderId)
            ? FEMALE_NAMES
            : MALE_NAMES;
        final Set<String> reserved = reservedNames == null
            ? Set.of()
            : reservedNames.stream()
                .map(VillagerIdentityNameCatalog::normalize)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        long seed = identityId.getMostSignificantBits()
            ^ Long.rotateLeft(identityId.getLeastSignificantBits(), 17);
        seed ^= normalize(professionId).hashCode();
        final int start = Math.floorMod(Long.hashCode(seed), candidates.length);
        for (int attempt = 0; attempt < candidates.length; attempt++) {
            final String candidate = candidates[(start + attempt) % candidates.length];
            if (!reserved.contains(normalize(candidate))) {
                return candidate;
            }
        }
        long suffix = 2L;
        while (suffix > 0L) {
            for (int attempt = 0; attempt < candidates.length; attempt++) {
                final String candidate = candidates[(start + attempt) % candidates.length]
                    + "-" + suffix;
                if (!reserved.contains(normalize(candidate))) {
                    return candidate;
                }
            }
            if (suffix == Long.MAX_VALUE) {
                break;
            }
            suffix++;
        }
        throw new IllegalStateException("No unique village identity name could be generated.");
    }

    private static String normalize(final String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
