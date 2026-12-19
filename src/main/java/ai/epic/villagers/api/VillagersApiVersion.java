package ai.epic.villagers.api;

/**
 * Generation of the EpicAI Villagers public API, independent of the EpicAI-Core API version.
 *
 * <p>A provider supports a required version when the majors match and the provider's minor is
 * at least the required minor. {@link #CURRENT} is the generation this source implements; the
 * project is alpha, so a breaking change bumps the major rather than keeping a shell.</p>
 *
 * @param major incompatible generation
 * @param minor additive revision within the generation
 */
public record VillagersApiVersion(int major, int minor) {
    /** The generation implemented by this source tree. */
    public static final VillagersApiVersion CURRENT = new VillagersApiVersion(6, 9);

    /** Validates non-negative components. */
    public VillagersApiVersion {
        if (major < 0 || minor < 0) {
            throw new IllegalArgumentException("API version components must be non-negative.");
        }
    }

    /**
     * Reports whether this provider version satisfies a consumer requirement.
     *
     * @param required the generation a consumer was compiled against
     * @return true when the majors match and this minor is at least the required minor
     */
    public boolean supports(final VillagersApiVersion required) {
        return required != null
            && this.major == required.major()
            && this.minor >= required.minor();
    }

    @Override
    public String toString() {
        return this.major + "." + this.minor;
    }
}
