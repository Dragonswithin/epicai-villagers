package ai.epic.villagers.population;

import ai.epic.core.api.mannequin.MannequinSkin;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Selects resident skins from an optional {@value #RESOURCE} resource. The default
 * distribution leaves existing appearances unchanged.
 *
 * <p>Core applies only skins a consumer supplies (API 2.20). The catalog accepts
 * signed Mojang {@code textures} properties grouped by the role families of
 * {@link VillagerSkinPolicy} and by gender. Each entry keeps its MineSkin id and texture hash as
 * provenance; loading checks that ids are unique, that the family and gender are known, that the
 * base64 value decodes to a profile naming exactly its {@code textures.minecraft.net} hash, and
 * that the value and signature have the shape Core accepts. A character's skin is chosen by
 * rendezvous hashing of its identity id over its family's pool, so the choice needs no storage,
 * survives restarts, and changes only for the characters an added or removed skin touches; a
 * replacement character, having a new identity, may look different from the one it replaces.
 * An empty pool leaves the body's current skin alone. Immutable after loading.</p>
 */
public final class VillagerSkinCatalog {
    /** Classpath resource holding the bundled skins. */
    public static final String RESOURCE = "skins/villager-skins.yml";

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> GENDERS = Set.of("male", "female");

    /**
     * One bundled skin.
     *
     * @param id stable catalog id, such as {@code farmer-female-01}
     * @param family role family from {@link VillagerSkinPolicy}
     * @param gender {@code male} or {@code female}
     * @param slim whether the texture uses the slim arm model
     * @param mineskinId MineSkin id the signed texture was taken from
     * @param textureHash the texture's {@code textures.minecraft.net} hash
     * @param skin the signed property Core applies
     */
    public record Entry(
        String id,
        String family,
        String gender,
        boolean slim,
        String mineskinId,
        String textureHash,
        MannequinSkin skin
    ) {
    }

    private final Map<String, List<Entry>> pools;
    private final int size;

    private VillagerSkinCatalog(final Map<String, List<Entry>> pools) {
        this.pools = Map.copyOf(pools);
        this.size = pools.values().stream().mapToInt(List::size).sum();
    }

    /** @return a catalog with no skins, leaving every body's skin alone */
    public static VillagerSkinCatalog empty() {
        return new VillagerSkinCatalog(Map.of());
    }

    /**
     * Loads the bundled catalog.
     *
     * @param loader class loader holding {@value #RESOURCE}
     * @return the catalog, empty when the resource is absent
     * @throws IOException when the resource cannot be read
     * @throws IllegalArgumentException when an entry is malformed
     */
    public static VillagerSkinCatalog load(final ClassLoader loader) throws IOException {
        try (InputStream stream = loader.getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                return empty();
            }
            return parse(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
    }

    /**
     * Parses a catalog.
     *
     * @param reader YAML with a top-level {@code skins} list
     * @return the catalog
     * @throws IllegalArgumentException when an entry is malformed or an id repeats
     */
    public static VillagerSkinCatalog parse(final Reader reader) {
        final YamlConfiguration yaml = YamlConfiguration.loadConfiguration(reader);
        final Map<String, List<Entry>> pools = new HashMap<>();
        final Set<String> ids = new HashSet<>();
        final Set<String> families = VillagerSkinPolicy.families();
        for (Map<?, ?> raw : yaml.getMapList("skins")) {
            final Entry entry = entry(raw, families);
            if (!ids.add(entry.id())) {
                throw new IllegalArgumentException("Skin id `" + entry.id() + "` repeats.");
            }
            pools.computeIfAbsent(key(entry.family(), entry.gender()), ignored -> new ArrayList<>()).add(entry);
        }
        pools.replaceAll((key, entries) -> List.copyOf(entries));
        return new VillagerSkinCatalog(pools);
    }

    /**
     * Chooses a character's skin.
     *
     * @param family role family
     * @param gender {@code male} or {@code female}
     * @param identityId character identity
     * @return the chosen skin, or empty when the family and gender have none
     */
    public Optional<Entry> choose(final String family, final String gender, final UUID identityId) {
        final List<Entry> pool = this.pools.getOrDefault(key(family, normalizeGender(gender)), List.of());
        Entry best = null;
        long bestScore = Long.MIN_VALUE;
        for (Entry entry : pool) {
            final long score = UUID.nameUUIDFromBytes(
                (identityId + ":" + entry.id()).getBytes(StandardCharsets.UTF_8)
            ).getMostSignificantBits();
            if (best == null || score > bestScore) {
                best = entry;
                bestScore = score;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Lists one family's pool.
     *
     * @param family role family
     * @param gender {@code male} or {@code female}
     * @return the entries, possibly empty
     */
    public List<Entry> pool(final String family, final String gender) {
        return this.pools.getOrDefault(key(family, normalizeGender(gender)), List.of());
    }

    /** @return skins in the catalog */
    public int size() {
        return this.size;
    }

    private static Entry entry(final Map<?, ?> raw, final Set<String> families) {
        final String id = text(raw, "id");
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Skin id `" + id + "` is not a lowercase catalog id.");
        }
        final String family = text(raw, "family");
        final String gender = text(raw, "gender");
        if (!families.contains(family) || !GENDERS.contains(gender)) {
            throw new IllegalArgumentException("Skin `" + id + "` names an unknown family or gender.");
        }
        final String model = text(raw, "model");
        if (!model.equals("classic") && !model.equals("slim")) {
            throw new IllegalArgumentException("Skin `" + id + "` model must be classic or slim.");
        }
        final String hash = text(raw, "texture");
        final String value = text(raw, "value");
        if (!HASH.matcher(hash).matches()) {
            throw new IllegalArgumentException("Skin `" + id + "` texture is not a 64-character hash.");
        }
        final String profile;
        try {
            profile = new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Skin `" + id + "` value is not base64.", malformed);
        }
        if (!profile.contains("textures.minecraft.net/texture/" + hash + "\"")) {
            throw new IllegalArgumentException("Skin `" + id + "` value does not name its texture hash.");
        }
        return new Entry(
            id, family, gender, model.equals("slim"), text(raw, "mineskin"), hash,
            new MannequinSkin(value, Optional.of(text(raw, "signature")))
        );
    }

    private static String text(final Map<?, ?> raw, final String name) {
        final Object value = raw.get(name);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Skin entry is missing `" + name + "`.");
        }
        return value.toString().trim();
    }

    private static String normalizeGender(final String gender) {
        return "female".equalsIgnoreCase(gender) ? "female" : "male";
    }

    private static String key(final String family, final String gender) {
        return family.toLowerCase(Locale.ROOT) + ":" + gender;
    }
}
