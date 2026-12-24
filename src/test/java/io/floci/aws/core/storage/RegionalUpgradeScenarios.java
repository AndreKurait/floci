package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Volumes a build from before versioned regional datasets leaves on disk, and what that build answers from them. The
 * files in {@code src/test/resources/regional-storage/} were written by {@link #write} in fork commit 5040eebb36, whose
 * {@code RegionScopedStorage} is given as {@code views}; {@link RegionalUpgradeFixtureTest} reads them with today's code.
 */
final class RegionalUpgradeScenarios {

    /** Opens the Region view of {@link #FILE} for a resolver, as a build's services do. */
    interface Views {
        RegionScopedStorage<String> open(StorageFactory factory, RegionResolver regions, WriteProfile profile);
    }

    /**
     * One volume: the storage modes it ran in, one after the other. A step that ends in {@code !} was killed, so it
     * leaves its journal; any other was shut down. {@code append} is {@link WriteProfile#APPEND_HEAVY}.
     */
    record Scenario(String name) {
        WriteProfile profile() {
            return name.startsWith("append") ? WriteProfile.APPEND_HEAVY : WriteProfile.DEFAULT;
        }

        List<String> steps() {
            return Arrays.asList(name.substring(name.indexOf('-') + 1).split("-"));
        }

        /** The name of the scenario's directory among the fixtures. */
        String directory() {
            return name.replace("!", ".killed");
        }

        /** The mode the volume runs in when it is upgraded. */
        String mode() {
            return steps().getLast().replace("!", "");
        }
    }

    static final List<Scenario> SCENARIOS = Stream.of(
            "default-persistent", "default-hybrid", "default-wal", "default-wal!",
            "default-persistent-hybrid", "default-persistent-wal", "default-hybrid-persistent", "default-hybrid-wal",
            "default-wal-persistent", "default-wal-hybrid", "default-wal!-persistent", "default-wal!-hybrid",
            "default-wal!-persistent-wal",
            "append-persistent", "append-persistent!", "append-persistent-hybrid", "append-persistent!-hybrid",
            "append-persistent-wal", "append-persistent!-wal", "append-hybrid-persistent", "append-wal-persistent",
            "append-wal!-persistent", "append-persistent!-hybrid-persistent").map(Scenario::new).toList();

    static final String FILE = "records.json";
    static final String ACCOUNT = "000000000000";
    static final String OTHER_ACCOUNT = "111111111111";
    static final String ANSWERS = "answers.txt";
    static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};
    private static final List<String> READ = List.of("before-accounts", "lab-cd-1/before-accounts", "us-west-2/before-accounts",
            "deleted", "first-1", "item", "older", "older/path", "both", "app/env", "lab-cd-1/item", "us-west-2/item");
    private static final List<String> REGIONS = List.of("us-east-1", "us-west-2", "lab-cd-1", "lab-cd-2");

    private RegionalUpgradeScenarios() {
    }

    /** Runs {@code scenario} in {@code directory} and adds the answers of this build to the files it leaves there. */
    static void write(Scenario scenario, Path directory, Path scratch, Views views) throws IOException {
        Files.createDirectories(directory);
        String mode = scenario.steps().getFirst();
        // Keys from before accounts, which only a file can still hold.
        Files.writeString(directory.resolve(mode.startsWith("wal") ? "records-snapshot.json" : FILE), """
                {
                  "before-accounts" : "regionless",
                  "us-west-2/before-accounts" : "west",
                  "lab-cd-1/before-accounts" : "custom"
                }""");
        int number = 0;
        for (String step : scenario.steps()) {
            number++;
            // As between two runs, or the files would not tell which of them was written last.
            pause();
            StorageFactory factory = factory(directory, step.replace("!", ""), ACCOUNT);
            step(factory, scenario.profile(), views, "-" + number);
            if (step.endsWith("!")) {
                factory.releaseDataDirectory();
            } else {
                factory.shutdownAll();
            }
        }
        List<String> lines = new ArrayList<>();
        // The files' times, which a checkout does not keep.
        List<String> files = files(directory);
        long first = files.stream().mapToLong(file -> written(directory, file)).min().orElseThrow();
        lines.add("# " + files.stream().map(file -> file + "+" + (written(directory, file) - first))
                .collect(Collectors.joining(" ")));
        lines.addAll(answers(scenario, directory, scratch, views));
        Files.write(directory.resolve(ANSWERS), lines);
    }

    private static void step(StorageFactory factory, WriteProfile profile, Views views, String n) {
        AccountAwareStorageBackend<String> stored = factory.create("appconfig", FILE, TYPE, profile);
        RegionScopedStorage<String> east = views.open(factory, RegionalStores.resolver("us-east-1"), profile);
        RegionScopedStorage<String> west = views.open(factory, RegionalStores.resolver("us-west-2"), profile);
        RegionScopedStorage<String> custom = views.open(factory, RegionalStores.resolver("lab-cd-1"), profile);
        for (RegionScopedStorage<String> view : List.of(east, west, custom)) {
            view.put("deleted", "must not come back");
            view.put("first" + n, "first" + n);
        }
        stored.put("older", "regionless" + n);
        stored.put("older/path", "regionless path" + n);
        stored.put("both", "older" + n);
        stored.put("us-east-1/both", "newer" + n);
        factory.flushAll();
        east.put("item", "east" + n);
        west.put("item", "west" + n);
        custom.put("item", "custom" + n);
        custom.putAllAtomically(Map.of("app/env", "nested" + n, "app/env/version", "deep" + n));
        stored.putForAccount(OTHER_ACCOUNT, "us-east-1/item", "other east" + n);
        stored.putForAccount(OTHER_ACCOUNT, "us-west-2/item", "other west" + n);
        stored.putForAccount(OTHER_ACCOUNT, "lab-cd-1/item", "other custom" + n);
        for (RegionScopedStorage<String> view : List.of(east, west, custom)) {
            view.delete("deleted");
        }
        if ("-2".equals(n)) {
            custom.delete("first-1");
        }
    }

    /** What requests find in a copy of the volume, two lines for each default Region, account and request Region. */
    static List<String> answers(Scenario scenario, Path volume, Path scratch, Views views) throws IOException {
        List<String> lines = new ArrayList<>();
        int copies = 0;
        for (String defaultRegion : List.of("us-east-1", "lab-cd-1")) {
            for (String account : List.of(ACCOUNT, OTHER_ACCOUNT)) {
                for (String region : REGIONS) {
                    // Of its own, so that nothing another request moved while reading shows here.
                    Path copy = copy(volume, scratch.resolve("copy-" + copies++));
                    StorageFactory factory = factory(copy, scenario.mode(), account);
                    try {
                        lines.addAll(answer(factory, scenario.profile(), views, defaultRegion, account, region));
                    } finally {
                        factory.shutdownAll();
                    }
                }
            }
        }
        return lines;
    }

    /** The records a request lists, and the ones it finds by name: a key from before accounts is only read. */
    static List<String> answer(StorageFactory factory, WriteProfile profile, Views views, String defaultRegion,
                               String account, String region) {
        RegionScopedStorage<String> view = views.open(factory, RegionalStores.resolver(region, defaultRegion), profile);
        Map<String, String> found = new TreeMap<>();
        for (String key : new TreeSet<>(view.keys())) {
            Optional<String> value = view.get(key);
            found.put(key, value.orElseThrow());
            assertEquals(value, view.readInAccount(account, region, key), key);
        }
        Map<String, String> read = new TreeMap<>();
        for (String key : READ) {
            view.get(key).ifPresent(value -> read.put(key, value));
        }
        String request = defaultRegion + " " + account + " " + region;
        return List.of(request + " lists " + found, request + " reads " + read);
    }

    /** A factory whose requests are made by {@code account}, with {@link #ACCOUNT} as the default account. */
    static StorageFactory factory(Path directory, String mode, String account) {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenReturn(account);
        Instance<RequestContext> contexts = Ec2ServiceFixtures.requestContexts(context);
        return new StorageFactory(StorageFactoryProducer.accountScoped(new EmulatorStorageSettings(config, access),
                contexts, ACCOUNT), contexts, config);
    }

    /** The names of the stored files. */
    static List<String> files(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).filter(name -> name.startsWith("records")).sorted()
                    .toList();
        }
    }

    private static long written(Path directory, String file) {
        return directory.resolve(file).toFile().lastModified();
    }

    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path copy(Path volume, Path target) throws IOException {
        Files.createDirectories(target);
        for (String file : files(volume)) {
            Files.copy(volume.resolve(file), target.resolve(file), StandardCopyOption.COPY_ATTRIBUTES);
        }
        return target;
    }
}
