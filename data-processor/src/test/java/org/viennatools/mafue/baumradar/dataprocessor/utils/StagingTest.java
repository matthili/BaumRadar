package org.viennatools.mafue.baumradar.dataprocessor.utils;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

import static org.junit.Assert.*;

/**
 * Tests the swap that puts a finished set of files in place of the published one —
 * and above all what is left when the swap fails half-way.
 */
public class StagingTest {

    private static final String BASE = "wien.db.gz";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File outDir;

    @Before
    public void setUp() throws Exception {
        outDir = tmp.newFolder("data");
    }

    private static void write(File f, String content) throws IOException {
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private void publishedFile(String name, String content) throws IOException {
        write(new File(outDir, name), content);
    }

    /** Name → content of every file directly in the output folder (work folder excluded). */
    private TreeMap<String, String> published() throws IOException {
        TreeMap<String, String> map = new TreeMap<>();
        File[] files = outDir.listFiles(File::isFile);
        if (files != null) {
            for (File f : files) map.put(f.getName(), new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        }
        return map;
    }

    private static TreeMap<String, String> expect(String... nameThenContent) {
        TreeMap<String, String> map = new TreeMap<>();
        for (int i = 0; i < nameThenContent.length; i += 2) map.put(nameThenContent[i], nameThenContent[i + 1]);
        return map;
    }

    /** A mover that works normally except for one chosen step. */
    private static Staging.Mover failingWhen(java.util.function.BiPredicate<Path, Path> fails) {
        return (from, to) -> {
            if (fails.test(from, to)) throw new IOException("move refused (test): " + from.getFileName());
            Files.move(from, to);
        };
    }

    private File workRoot() {
        return new File(outDir, Staging.ROOT);
    }

    // --- the normal case ---------------------------------------------------------

    @Test
    public void publishReplacesArchiveAndSignature() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            // Until publish, the published files are the old ones.
            assertEquals(expect(BASE, "alt", BASE + ".sig", "alt-sig"), published());
            s.publish(BASE);
        }

        assertEquals(expect(BASE, "neu", BASE + ".sig", "neu-sig"), published());
        Staging.removeRootIfEmpty(outDir);
        assertFalse("work folder is gone", workRoot().exists());
    }

    @Test
    public void firstPublishNeedsNoOldFiles() throws Exception {
        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            s.publish(BASE);
        }
        assertEquals(expect(BASE, "neu", BASE + ".sig", "neu-sig"), published());
    }

    @Test
    public void singleArchiveReplacesOldChunks() throws Exception {
        publishedFile(BASE + ".001", "a");
        publishedFile(BASE + ".002", "b");
        publishedFile(BASE + ".003", "c");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            s.publish(BASE);
        }

        assertEquals(expect(BASE, "neu", BASE + ".sig", "neu-sig"), published());
    }

    @Test
    public void chunksReplaceSingleArchiveAndSurplusChunks() throws Exception {
        // Once a single archive, once three chunks: neither may survive next to two new chunks.
        publishedFile(BASE, "alt-ganz");
        publishedFile(BASE + ".001", "a");
        publishedFile(BASE + ".002", "b");
        publishedFile(BASE + ".003", "c");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE + ".001"), "x");
            write(s.file(BASE + ".002"), "y");
            write(s.file(BASE + ".sig"), "neu-sig");
            s.publish(BASE);
        }

        assertEquals(expect(BASE + ".001", "x", BASE + ".002", "y", BASE + ".sig", "neu-sig"), published());
    }

    @Test
    public void otherFilesInTheFolderAreNotTouched() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");
        // Names that merely look similar, and files of other kinds.
        publishedFile("wiener.db.gz", "andere Stadt");
        publishedFile("wiener.db.gz.sig", "andere Signatur");
        publishedFile("geocoder_wien.jsonl.gz", "Geocoder");
        publishedFile("geocoder_wien.jsonl.gz.001", "Geocoder-Teil");
        publishedFile(BASE + ".0001", "kein Teilstück");
        publishedFile(BASE + ".bak", "Sicherung");
        publishedFile("catalog.json", "{}");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            s.publish(BASE);
        }

        assertEquals(expect(
                BASE, "neu", BASE + ".sig", "neu-sig",
                "wiener.db.gz", "andere Stadt", "wiener.db.gz.sig", "andere Signatur",
                "geocoder_wien.jsonl.gz", "Geocoder", "geocoder_wien.jsonl.gz.001", "Geocoder-Teil",
                BASE + ".0001", "kein Teilstück", BASE + ".bak", "Sicherung",
                "catalog.json", "{}"), published());
    }

    @Test
    public void severalFamiliesCanBePublishedFromOneWorkFolder() throws Exception {
        publishedFile("geocoder_a.jsonl.gz", "alt-a");
        publishedFile("geocoder_a.jsonl.gz.sig", "alt-a-sig");

        try (Staging s = new Staging(outDir, "_geocoder")) {
            write(s.file("geocoder_a.jsonl.gz"), "neu-a");
            write(s.file("geocoder_a.jsonl.gz.sig"), "neu-a-sig");
            write(s.file("geocoder_b.jsonl.gz"), "neu-b");
            write(s.file("geocoder_b.jsonl.gz.sig"), "neu-b-sig");
            s.publish("geocoder_a.jsonl.gz");
            // b is finished but not yet published.
            assertFalse(new File(outDir, "geocoder_b.jsonl.gz").exists());
            s.publish("geocoder_b.jsonl.gz");
        }

        assertEquals(expect(
                "geocoder_a.jsonl.gz", "neu-a", "geocoder_a.jsonl.gz.sig", "neu-a-sig",
                "geocoder_b.jsonl.gz", "neu-b", "geocoder_b.jsonl.gz.sig", "neu-b-sig"), published());
    }

    // --- nothing complete, nothing published -----------------------------------------

    @Test
    public void closingWithoutPublishLeavesEverythingAsItWas() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file("wien.db"), "Rohdatenbank");
            write(s.file(BASE), "halb fertig");
        }

        assertEquals(expect(BASE, "alt", BASE + ".sig", "alt-sig"), published());
        Staging.removeRootIfEmpty(outDir);
        assertFalse(workRoot().exists());
    }

    @Test
    public void archiveWithoutSignatureIsRefused() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            try {
                s.publish(BASE);
                fail("an archive without its signature must not be published");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains(BASE + ".sig"));
            }
        }

        assertEquals(expect(BASE, "alt", BASE + ".sig", "alt-sig"), published());
    }

    @Test
    public void signatureWithoutArchiveIsRefused() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE + ".sig"), "neu-sig");
            try {
                s.publish(BASE);
                fail("a signature without data must not be published");
            } catch (IOException expected) {
                // fine
            }
        }

        assertEquals(expect(BASE, "alt", BASE + ".sig", "alt-sig"), published());
    }

    // --- the swap fails half-way --------------------------------------------------

    @Test
    public void failureWhileMovingTheNewFilesInRestoresTheOldOnes() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            try {
                // The new archive goes in, the new signature does not: the worst moment.
                s.publish(BASE, failingWhen((from, to) ->
                        to.getParent().equals(outDir.toPath()) && to.getFileName().toString().equals(BASE + ".sig")
                                && from.getParent().equals(s.dir().toPath())));
                fail("publish must report the failure");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("move refused"));
            }
        }

        assertEquals("old archive and old signature are back", expect(BASE, "alt", BASE + ".sig", "alt-sig"), published());
        Staging.removeRootIfEmpty(outDir);
        assertFalse("nothing is kept after a clean undo", workRoot().exists());
    }

    @Test
    public void failureWhileMovingTheOldFilesOutRestoresThem() throws Exception {
        publishedFile(BASE + ".001", "a");
        publishedFile(BASE + ".002", "b");
        publishedFile(BASE + ".sig", "alt-sig");

        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            try {
                // The first chunk is already in the backup when the second one refuses to move.
                s.publish(BASE, failingWhen((from, to) ->
                        from.getParent().equals(outDir.toPath()) && from.getFileName().toString().equals(BASE + ".002")));
                fail("publish must report the failure");
            } catch (IOException expected) {
                // fine
            }
        }

        assertEquals(expect(BASE + ".001", "a", BASE + ".002", "b", BASE + ".sig", "alt-sig"), published());
        Staging.removeRootIfEmpty(outDir);
        assertFalse(workRoot().exists());
    }

    @Test
    public void whenEvenTheUndoFailsTheOldFilesAreKeptAndTheNextRunStops() throws Exception {
        publishedFile(BASE, "alt");
        publishedFile(BASE + ".sig", "alt-sig");
        List<String> log = new ArrayList<>();

        File backup;
        try (Staging s = new Staging(outDir, "wien")) {
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            backup = new File(s.dir(), "previous/" + BASE);
            try {
                // The new signature cannot go in, and afterwards the old archive cannot go back.
                s.publish(BASE, failingWhen((from, to) -> {
                    boolean newSigIn = from.getParent().equals(s.dir().toPath())
                            && from.getFileName().toString().equals(BASE + ".sig");
                    boolean oldArchiveBack = to.getParent().equals(outDir.toPath())
                            && to.getFileName().toString().equals(BASE)
                            && !from.getParent().equals(s.dir().toPath());
                    return newSigIn || oldArchiveBack;
                }));
                fail("publish must report the failure");
            } catch (IOException expected) {
                log.add(expected.getMessage());
            }
        }

        assertTrue("the message names where the old files are", log.get(0).contains(backup.getAbsolutePath()));
        assertEquals("the old archive survives in the backup folder", "alt",
                new String(Files.readAllBytes(new File(backup, BASE).toPath()), StandardCharsets.UTF_8));
        assertFalse("the half-published new archive is removed", new File(outDir, BASE).exists());
        assertFalse("work files are removed, only the backup stays",
                new File(backup.getParentFile().getParentFile(), BASE + ".sig").exists());

        // The next run for this city must not sweep the rescue copy away.
        try {
            new Staging(outDir, "wien").close();
            fail("a new run must stop while old files wait in the backup folder");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains(backup.getAbsolutePath()));
        }
        assertTrue(new File(backup, BASE).exists());
        // Another city is not held up by it.
        new Staging(outDir, "linz").close();
    }

    // --- leftovers of a killed run --------------------------------------------------

    @Test
    public void leftoversOfAKilledRunAreClearedBeforeTheNextOne() throws Exception {
        File stale = new File(workRoot(), "wien");
        assertTrue(stale.mkdirs());
        write(new File(stale, "wien.db"), "Rest");
        // A stale chunk is the dangerous one: it would join the next family.
        write(new File(stale, BASE + ".002"), "alter Teil");

        try (Staging s = new Staging(outDir, "wien")) {
            assertEquals("work folder starts empty", 0, s.dir().list().length);
            write(s.file(BASE), "neu");
            write(s.file(BASE + ".sig"), "neu-sig");
            s.publish(BASE);
        }

        assertEquals(expect(BASE, "neu", BASE + ".sig", "neu-sig"), published());
    }

    @Test
    public void replacedFilesOfAFinishedSwapDoNotStopTheNextRun() throws Exception {
        // As left behind when the swap went through but the replaced files could not be deleted.
        File backup = new File(workRoot(), "wien/previous/" + BASE);
        assertTrue(backup.mkdirs());
        write(new File(backup, BASE), "ersetzt");
        write(new File(backup, ".committed"), "");

        new Staging(outDir, "wien").close();

        Staging.removeRootIfEmpty(outDir);
        assertFalse(workRoot().exists());
    }

    // --- replaceFile ---------------------------------------------------------------

    @Test
    public void replaceFileOverwritesAnExistingTarget() throws Exception {
        File target = new File(outDir, "catalog.json");
        File neighbour = new File(outDir, "catalog.json.tmp");
        write(target, "alt");
        write(neighbour, "neu");

        Staging.replaceFile(neighbour, target);

        assertEquals("neu", new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
        assertFalse(neighbour.exists());
    }

    @Test
    public void familyMatchesExactlyArchiveSignatureAndChunks() throws Exception {
        for (String name : Arrays.asList(BASE, BASE + ".sig", BASE + ".001", BASE + ".012",
                BASE + ".0001", BASE + ".1", BASE + ".sig.tmp", "x" + BASE, "wien.db", "wienXdb.gz")) {
            publishedFile(name, "");
        }
        List<String> names = new ArrayList<>();
        for (File f : Staging.family(outDir, BASE)) names.add(f.getName());

        assertEquals(Arrays.asList(BASE, BASE + ".001", BASE + ".012", BASE + ".sig"), names);
    }
}
