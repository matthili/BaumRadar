package org.viennatools.mafue.baumradar.dataprocessor;

import org.viennatools.mafue.baumradar.dataprocessor.models.TreeRecord;
import org.viennatools.mafue.baumradar.dataprocessor.providers.CityProvider;
import org.viennatools.mafue.baumradar.dataprocessor.utils.CatalogBuilder;
import org.viennatools.mafue.baumradar.dataprocessor.utils.CryptoManager;
import org.viennatools.mafue.baumradar.dataprocessor.utils.DatabaseExporter;
import org.viennatools.mafue.baumradar.dataprocessor.utils.GeocoderCutter;
import com.github.luben.zstd.ZstdOutputStream;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Security;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

/**
 * Tests what a pipeline run leaves on disk — in particular after a city aborts.
 *
 * <p>Background: when Bonn's source answered with an empty document (December
 * 2026), the zero-tree guard aborted the city as intended, but the half-built
 * {@code bonn.db} stayed in {@code docs/data} and its SQLite connection was never
 * closed. On Windows an open connection keeps the file locked, so the test for
 * "no raw database left behind" also proves the connection gets closed.
 *
 * <p>The second half covers a city that fails <em>late</em> — after its data was
 * read, while signing or cutting. The published archive and its signature must
 * then still be the old pair, and still belong together.
 */
public class PipelineTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File outDir;

    @Before
    public void setUp() throws Exception {
        // Same shape as the real layout (<root>/docs/data): the pipeline writes its
        // harmonization report two levels above the output directory.
        outDir = new File(tmp.newFolder("docs"), "data");
        assertTrue(outDir.mkdirs());
    }

    /** A city that inserts {@code trees} rows and then, optionally, aborts. */
    private static final class FakeProvider implements CityProvider {
        private final String id;
        private final int trees;
        private final boolean abort;

        FakeProvider(String id, int trees, boolean abort) {
            this.id = id;
            this.trees = trees;
            this.abort = abort;
        }

        @Override public String getCityId() { return id; }
        @Override public String getName() { return "Stadt " + id; }
        @Override public String getCountry() { return "Testland"; }
        @Override public double[] getBoundingBox() { return new double[]{48.0, 16.0, 48.1, 16.1}; }

        @Override
        public void processData(DatabaseExporter exporter) throws Exception {
            List<TreeRecord> rows = new ArrayList<>();
            for (int i = 0; i < trees; i++) {
                rows.add(new TreeRecord(id + "_" + i, id, 48.05 + i * 1e-4, 16.05, "Linde", "Lime", "Winter-Linde", "Tilia cordata"));
            }
            exporter.insertBatch(rows);
            if (abort) {
                throw new RuntimeException("No trees parsed for " + getName()
                        + " — aborting so an empty database is not published.");
            }
        }
    }

    /** Records which cities finished and which failed. */
    private static final class Recorder implements PipelineListener {
        final List<String> done = Collections.synchronizedList(new ArrayList<>());
        final List<String> failed = Collections.synchronizedList(new ArrayList<>());

        @Override public void onCityDone(String cityId, String name, long treeCount) { done.add(cityId + ":" + treeCount); }
        @Override public void onCityError(String cityId, String name, String error) { failed.add(cityId); }

        final List<String> geoDone = Collections.synchronizedList(new ArrayList<>());
        final List<String> geoFailed = Collections.synchronizedList(new ArrayList<>());

        @Override public void onGeoCityDone(String cityId, String name, long places, long bytes) { geoDone.add(cityId + ":" + places); }
        @Override public void onGeoCityError(String cityId, String name, String error) { geoFailed.add(cityId); }
    }

    /** A signer that has its keys but fails whenever it is asked to sign. */
    private static final class BrokenSigner extends CryptoManager {
        @Override
        public void signFile(File dataFile, File sigFile) throws Exception {
            throw new IOException("signing failed (test)");
        }
    }

    private static final String BASE_URL = "https://example.invalid/data/";

    private Recorder run(CityProvider... providers) throws Exception {
        Recorder recorder = new Recorder();
        List<CityProvider> list = List.of(providers);
        Pipeline.run(list, list, outDir, BASE_URL, null, Set.of(), recorder);
        return recorder;
    }

    /** Tree run for one city with a signer of the caller's choice. */
    private Recorder runTrees(CityProvider provider, CryptoManager signer) throws Exception {
        Recorder recorder = new Recorder();
        List<CityProvider> list = List.of(provider);
        Pipeline.run(list, list, outDir, BASE_URL, null, Set.of(), recorder, signer);
        return recorder;
    }

    /** Geocoder-only run for one city (no tree import), as {@code --geocoder-only} does it. */
    private Recorder runGeocoder(CityProvider provider, CryptoManager signer) throws Exception {
        Recorder recorder = new Recorder();
        Pipeline.run(List.of(), List.of(provider), outDir, BASE_URL, null,
                Set.of(provider.getCityId()), recorder, signer);
        return recorder;
    }

    private byte[] bytes(String name) throws IOException {
        return Files.readAllBytes(new File(outDir, name).toPath());
    }

    private File catalog() {
        return new File(outDir, "catalog.json");
    }

    /** The folder the pipeline builds in before it publishes; nothing may stay there. */
    private void assertNoWorkFilesLeft() {
        assertFalse("work folder must be gone after the run", new File(outDir, ".staging").exists());
        String[] strays = outDir.list((dir, name) -> name.endsWith(".db") || name.endsWith(".tmp"));
        assertEquals("no stray work files in the output folder", 0, strays == null ? 0 : strays.length);
    }

    /**
     * True if {@code <base>.sig} is a valid signature of the published archive — the
     * whole file, or its chunks joined in order. This is what the app checks before it
     * accepts a download.
     */
    private boolean signatureMatches(String base) throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        byte[] pub = Base64.getDecoder().decode(bytes("public_key.b64"));
        PublicKey key = KeyFactory.getInstance("Ed25519", "BC").generatePublic(new X509EncodedKeySpec(pub));
        Signature sig = Signature.getInstance("Ed25519", "BC");
        sig.initVerify(key);
        if (new File(outDir, base).exists()) {
            sig.update(bytes(base));
        } else {
            for (int i = 1; new File(outDir, String.format("%s.%03d", base, i)).exists(); i++) {
                sig.update(bytes(String.format("%s.%03d", base, i)));
            }
        }
        return sig.verify(bytes(base + ".sig"));
    }

    private static String place(String name) {
        // Inside FakeProvider's bounding box.
        return "{\"place_id\":\"" + Math.abs(name.hashCode()) + "\",\"osm_key\":\"place\","
                + "\"name\":{\"name\":\"" + name + "\"},\"centroid\":[16.05,48.05]}";
    }

    /** Writes a Photon dump where the pipeline looks for it: {@code <root>/geocoder/}. */
    private void writeDump(String... placeBatches) throws Exception {
        File dump = new File(tmp.getRoot(), "geocoder/" + GeocoderCutter.DUMP_FILENAME);
        dump.getParentFile().mkdirs();
        try (ZstdOutputStream out = new ZstdOutputStream(new FileOutputStream(dump))) {
            out.write("{\"type\":\"NominatimDumpFile\",\"content\":{\"version\":\"0.1.0\"}}\n".getBytes(StandardCharsets.UTF_8));
            out.write("{\"type\":\"CountryInfo\",\"content\":[{\"country_code\":\"at\"}]}\n".getBytes(StandardCharsets.UTF_8));
            for (String batch : placeBatches) {
                out.write(batch.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
        }
    }

    private static String batch(String... names) {
        StringBuilder sb = new StringBuilder("{\"type\":\"Place\",\"content\":[");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(place(names[i]));
        }
        return sb.append("]}").toString();
    }

    @Test
    public void abortedCityLeavesNoRawDatabaseBehind() throws Exception {
        Recorder r = run(new FakeProvider("leer", 0, true));

        assertEquals(List.of("leer"), r.failed);
        assertFalse("half-built leer.db must be removed", new File(outDir, "leer.db").exists());
        assertFalse("nothing may be published for an aborted city", new File(outDir, "leer.db.gz").exists());
    }

    @Test
    public void abortAfterSomeRowsAlsoCleansUp() throws Exception {
        Recorder r = run(new FakeProvider("halb", 3, true));

        assertEquals(List.of("halb"), r.failed);
        assertFalse("half-built halb.db must be removed", new File(outDir, "halb.db").exists());
    }

    @Test
    public void abortedCityKeepsItsPublishedFiles() throws Exception {
        File gz = new File(outDir, "alt.db.gz");
        File sig = new File(outDir, "alt.db.gz.sig");
        Files.write(gz.toPath(), "veroeffentlichter Stand".getBytes(StandardCharsets.UTF_8));
        Files.write(sig.toPath(), "Signatur dazu".getBytes(StandardCharsets.UTF_8));

        Recorder r = run(new FakeProvider("alt", 0, true));

        assertEquals(List.of("alt"), r.failed);
        assertEquals("veroeffentlichter Stand", new String(Files.readAllBytes(gz.toPath()), StandardCharsets.UTF_8));
        assertEquals("Signatur dazu", new String(Files.readAllBytes(sig.toPath()), StandardCharsets.UTF_8));
        assertFalse(new File(outDir, "alt.db").exists());
        // The city still has files on disk, so it stays in the catalog.
        String catalog = new String(Files.readAllBytes(new File(outDir, "catalog.json").toPath()), StandardCharsets.UTF_8);
        assertTrue(catalog.contains("\"id\": \"alt\"") || catalog.contains("\"id\":\"alt\""));
    }

    @Test
    public void oneAbortDoesNotStopTheOtherCities() throws Exception {
        Recorder r = run(new FakeProvider("leer", 0, true), new FakeProvider("gut", 2, false));

        assertEquals(List.of("leer"), r.failed);
        assertEquals(List.of("gut:2"), r.done);
        assertFalse(new File(outDir, "leer.db").exists());
        assertFalse("raw database is removed after a successful run, too", new File(outDir, "gut.db").exists());
        assertTrue(new File(outDir, "gut.db.gz").length() > 0);
        assertEquals("Ed25519 signature is 64 bytes", 64, new File(outDir, "gut.db.gz.sig").length());
        assertTrue("signature belongs to the archive", signatureMatches("gut.db.gz"));
        assertNoWorkFilesLeft();
    }

    // --- failing late: after the data was read ---------------------------------

    @Test
    public void failedSigningKeepsThePublishedPair() throws Exception {
        assertEquals(List.of("stadt:2"), runTrees(new FakeProvider("stadt", 2, false), new CryptoManager()).done);
        byte[] archive = bytes("stadt.db.gz");
        byte[] signature = bytes("stadt.db.gz.sig");
        String version = CatalogBuilder.readDataVersions(catalog()).get("stadt");
        assertNotNull(version);

        // Same city again with different content, and this time signing fails.
        Recorder r = runTrees(new FakeProvider("stadt", 5, false), new BrokenSigner());

        assertEquals(List.of("stadt"), r.failed);
        assertArrayEquals("published archive must stay the old one", archive, bytes("stadt.db.gz"));
        assertArrayEquals("published signature must stay the old one", signature, bytes("stadt.db.gz.sig"));
        assertTrue("archive and signature still belong together", signatureMatches("stadt.db.gz"));
        assertEquals("catalog keeps the version of the files that are really there",
                version, CatalogBuilder.readDataVersions(catalog()).get("stadt"));
        assertNoWorkFilesLeft();
    }

    @Test
    public void firstRunThatFailsWhileSigningPublishesNothing() throws Exception {
        Recorder r = runTrees(new FakeProvider("neu", 3, false), new BrokenSigner());

        assertEquals(List.of("neu"), r.failed);
        assertFalse("no archive without a signature", new File(outDir, "neu.db.gz").exists());
        assertFalse(new File(outDir, "neu.db.gz.sig").exists());
        assertFalse("a city without files stays out of the catalog",
                new String(bytes("catalog.json"), StandardCharsets.UTF_8).contains("neu"));
        assertNoWorkFilesLeft();
    }

    @Test
    public void successfulRunReplacesAnOldChunkedArchive() throws Exception {
        // Left over from a time when this city was larger than the chunk limit.
        Files.write(new File(outDir, "stadt.db.gz.001").toPath(), new byte[]{1, 2, 3});
        Files.write(new File(outDir, "stadt.db.gz.002").toPath(), new byte[]{4, 5});
        Files.write(new File(outDir, "stadt.db.gz.sig").toPath(), new byte[64]);

        Recorder r = runTrees(new FakeProvider("stadt", 2, false), new CryptoManager());

        assertEquals(List.of("stadt:2"), r.done);
        assertFalse("old chunks are gone", new File(outDir, "stadt.db.gz.001").exists());
        assertFalse(new File(outDir, "stadt.db.gz.002").exists());
        assertTrue(new File(outDir, "stadt.db.gz").length() > 0);
        assertTrue(signatureMatches("stadt.db.gz"));
        assertNoWorkFilesLeft();
    }

    @Test
    public void leftoversOfAnInterruptedRunAreClearedByTheSameCityOnly() throws Exception {
        // As a killed run leaves them: half-built files of two cities.
        File stadtWork = new File(outDir, ".staging/stadt");
        File andereWork = new File(outDir, ".staging/andere");
        assertTrue(stadtWork.mkdirs());
        assertTrue(andereWork.mkdirs());
        // A stale chunk is the dangerous leftover: it must not join the new archive.
        Files.write(new File(stadtWork, "stadt.db.gz.002").toPath(), new byte[]{9, 9, 9});
        Files.write(new File(andereWork, "andere.db").toPath(), new byte[]{1});

        Recorder r = runTrees(new FakeProvider("stadt", 2, false), new CryptoManager());

        assertEquals(List.of("stadt:2"), r.done);
        assertFalse("stale chunk must not be published", new File(outDir, "stadt.db.gz.002").exists());
        assertTrue(signatureMatches("stadt.db.gz"));
        assertFalse("the city's own leftovers are cleared", stadtWork.exists());
        assertTrue("another city's work folder is not this run's to clear", new File(andereWork, "andere.db").exists());
    }

    // --- geocoder data ----------------------------------------------------------

    @Test
    public void geocoderCutIsPublishedWithItsSignature() throws Exception {
        FakeProvider city = new FakeProvider("stadt", 2, false);
        runTrees(city, new CryptoManager());
        writeDump(batch("Rathaus", "Oper"), batch("Prater"));

        Recorder r = runGeocoder(city, new CryptoManager());

        assertEquals(List.of("stadt:3"), r.geoDone);
        assertTrue(new File(outDir, "geocoder_stadt.jsonl.gz").length() > 0);
        assertTrue(signatureMatches("geocoder_stadt.jsonl.gz"));
        assertNotNull(CatalogBuilder.readVersions(catalog(), "geocoderVersion").get("stadt"));
        assertTrue("tree data of the city is untouched", signatureMatches("stadt.db.gz"));
        assertNoWorkFilesLeft();
    }

    @Test
    public void brokenDumpKeepsThePublishedGeocoderPair() throws Exception {
        FakeProvider city = new FakeProvider("stadt", 2, false);
        runTrees(city, new CryptoManager());
        writeDump(batch("Rathaus", "Oper"));
        assertEquals(List.of("stadt:2"), runGeocoder(city, new CryptoManager()).geoDone);
        byte[] archive = bytes("geocoder_stadt.jsonl.gz");
        byte[] signature = bytes("geocoder_stadt.jsonl.gz.sig");
        String version = CatalogBuilder.readVersions(catalog(), "geocoderVersion").get("stadt");

        // A dump that yields places for the city and then breaks off mid-line.
        writeDump(batch("Rathaus", "Oper", "Prater"), "{\"type\":\"Place\",\"content\":[");
        Recorder r = runGeocoder(city, new CryptoManager());

        assertEquals(List.of("stadt"), r.geoFailed);
        assertArrayEquals("published geocoder file must stay the old one", archive, bytes("geocoder_stadt.jsonl.gz"));
        assertArrayEquals(signature, bytes("geocoder_stadt.jsonl.gz.sig"));
        assertTrue(signatureMatches("geocoder_stadt.jsonl.gz"));
        assertEquals(version, CatalogBuilder.readVersions(catalog(), "geocoderVersion").get("stadt"));
        assertNoWorkFilesLeft();
    }

    @Test
    public void failedGeocoderSigningKeepsThePublishedGeocoderPair() throws Exception {
        FakeProvider city = new FakeProvider("stadt", 2, false);
        runTrees(city, new CryptoManager());
        writeDump(batch("Rathaus", "Oper"));
        runGeocoder(city, new CryptoManager());
        byte[] archive = bytes("geocoder_stadt.jsonl.gz");
        byte[] signature = bytes("geocoder_stadt.jsonl.gz.sig");
        String version = CatalogBuilder.readVersions(catalog(), "geocoderVersion").get("stadt");

        writeDump(batch("Rathaus", "Oper", "Prater"));
        Recorder r = runGeocoder(city, new BrokenSigner());

        assertEquals(List.of("stadt"), r.geoFailed);
        assertTrue(r.geoDone.isEmpty());
        assertArrayEquals(archive, bytes("geocoder_stadt.jsonl.gz"));
        assertArrayEquals(signature, bytes("geocoder_stadt.jsonl.gz.sig"));
        assertTrue(signatureMatches("geocoder_stadt.jsonl.gz"));
        assertEquals(version, CatalogBuilder.readVersions(catalog(), "geocoderVersion").get("stadt"));
        assertNoWorkFilesLeft();
    }
}
