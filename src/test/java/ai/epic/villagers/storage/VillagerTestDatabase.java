package ai.epic.villagers.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * JUnit extension that hands a test a {@link VillagerDatabase} parameter: a fresh file in its own
 * temporary folder, one per test method.
 *
 * <p>Every {@code VillagerDatabase} parameter of a test and its {@code @BeforeEach} methods is the
 * same open database, because the fixture is kept in that test's {@link ExtensionContext.Store}. The
 * store closes the connection and deletes the folder after the test, so a test neither leaks a
 * connection nor sees another's rows. A test that needs a real reopen, such as
 * {@code VillagerDatabaseTest}, opens its own file instead.</p>
 */
public final class VillagerTestDatabase implements ParameterResolver {
    private static final ExtensionContext.Namespace SPACE = ExtensionContext.Namespace.create(VillagerTestDatabase.class);

    /** The open database and its folder, closed and removed when the test's store closes. */
    private record Fixture(VillagerDatabase database, Path folder) implements ExtensionContext.Store.CloseableResource {
        @Override
        public void close() throws IOException {
            this.database.close();
            final List<Path> files;
            try (Stream<Path> walk = Files.walk(this.folder)) {
                files = walk.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        }
    }

    @Override
    public boolean supportsParameter(final ParameterContext parameter, final ExtensionContext context) {
        return parameter.getParameter().getType() == VillagerDatabase.class;
    }

    @Override
    public Object resolveParameter(final ParameterContext parameter, final ExtensionContext context) {
        return context.getStore(SPACE).getOrComputeIfAbsent(Fixture.class, ignored -> open(), Fixture.class).database();
    }

    private static Fixture open() {
        try {
            final Path folder = Files.createTempDirectory("villagers-db");
            return new Fixture(VillagerDatabase.open(folder.resolve(VillagerDatabase.FILE_NAME)), folder);
        } catch (IOException failure) {
            throw new ParameterResolutionException("Could not open a test database", failure);
        }
    }
}
