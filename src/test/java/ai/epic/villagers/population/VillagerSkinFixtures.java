package ai.epic.villagers.population;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Builds small {@link VillagerSkinCatalog}s for tests from {@code family:gender:id} entries, each
 * with a well-formed texture value naming a made-up texture hash and a placeholder signature.
 */
public final class VillagerSkinFixtures {
    private VillagerSkinFixtures() {
    }

    public static VillagerSkinCatalog catalog(final String... entries) {
        final StringBuilder yaml = new StringBuilder("skins:\n");
        int index = 0;
        for (String entry : entries) {
            final String[] parts = entry.split(":");
            final String hash = String.format("%064x", ++index);
            yaml.append("  - id: ").append(parts[2]).append('\n')
                .append("    family: ").append(parts[0]).append('\n')
                .append("    gender: ").append(parts[1]).append('\n')
                .append("    model: classic\n")
                .append("    mineskin: 'test").append(index).append("'\n")
                .append("    texture: '").append(hash).append("'\n")
                .append("    value: '").append(value(hash)).append("'\n")
                .append("    signature: 'c2lnbmF0dXJl'\n");
        }
        return VillagerSkinCatalog.parse(new StringReader(yaml.toString()));
    }

    static String value(final String hash) {
        final String profile = "{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/" + hash + "\"}}}";
        return Base64.getEncoder().encodeToString(profile.getBytes(StandardCharsets.UTF_8));
    }
}
