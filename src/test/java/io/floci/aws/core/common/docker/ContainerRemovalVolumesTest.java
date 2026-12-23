package io.floci.aws.core.common.docker;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Floci removes no container without its anonymous volumes: they have no name, so nothing would remove them later. */
class ContainerRemovalVolumesTest {

    private static final String REMOVAL = "removeContainerCmd(";
    private static final String WITH_VOLUMES = "withRemoveVolumes(true)";
    /** A call of one of the manager's or the storage helper's removals that says false where it asks about the volumes. */
    private static final Pattern KEEPS_VOLUMES = Pattern.compile("\\b(?:stopAndConfirmRemoved|stopAndRemoveStrict|removeIfExistsStrict"
            + "|removeIfOwnedExistsStrict|(?:stopAndR|r)emoveIfFlociCreatedExistsStrict|removeStaleContainerStrict"
            + "|(?:stopAndR|r)emoveStaleExactNameStrict)\\([^;{]*?,\\s*false\\b");

    @Test
    void everyRemovalInFlocisSourcesTakesTheVolumesAlong() throws IOException {
        List<String> keeping = new ArrayList<>();
        int removals = 0;
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
                String text = Files.readString(source);
                for (int at = text.indexOf(REMOVAL); at >= 0; at = text.indexOf(REMOVAL, at + 1)) {
                    removals++;
                    // The call that takes the volumes along comes before the command runs.
                    int run = text.indexOf(".exec()", at);
                    if (run < 0 || !text.substring(at, run).contains(WITH_VOLUMES)) {
                        keeping.add(source.getFileName() + ":" + line(text, at));
                    }
                }
                Matcher call = KEEPS_VOLUMES.matcher(text);
                while (call.find()) {
                    keeping.add(source.getFileName() + ":" + line(text, call.start()));
                }
            }
        }
        assertTrue(removals > 1, "the search finds removals");
        assertEquals(List.of(), keeping, "removals that leave a container's anonymous volumes behind");
    }

    private static long line(String text, int position) {
        return text.substring(0, position).lines().count();
    }
}
