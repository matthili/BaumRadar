package org.viennatools.mafue.baumradar.dataprocessor;

import org.viennatools.mafue.baumradar.dataprocessor.providers.CityProvider;
import org.viennatools.mafue.baumradar.dataprocessor.utils.CatalogBuilder;
import org.viennatools.mafue.baumradar.dataprocessor.utils.Chunks;
import org.viennatools.mafue.baumradar.dataprocessor.utils.CryptoManager;
import org.viennatools.mafue.baumradar.dataprocessor.utils.DatabaseExporter;
import org.viennatools.mafue.baumradar.dataprocessor.utils.GeocoderCutter;
import org.viennatools.mafue.baumradar.dataprocessor.utils.HarmonizationReport;
import org.viennatools.mafue.baumradar.dataprocessor.utils.Staging;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Core of the BaumRadar publishing pipeline, decoupled from any UI so it can be
 * driven both by the CLI ({@link Main}) and by the local Web-UI ({@link WebServer}).
 *
 * <p>{@link #run} processes a <em>selectable subset</em> of city providers in
 * parallel (each: SQLite → GZIP → Ed25519 signature, split if &gt; 50&nbsp;MB; built
 * in a work folder and swapped in only when complete, see {@link Staging}),
 * then rebuilds {@code catalog.json} over <em>all</em> providers. Cities not in
 * this run keep their files untouched and their {@code dataVersion} is carried
 * over from the previous catalog — so a single-city run never drops the other
 * cities. Progress is reported through a {@link PipelineListener}.
 */
public class Pipeline {
    private static final Logger logger = LoggerFactory.getLogger(Pipeline.class);

    /**
     * Runs the pipeline for {@code toProcess} and rebuilds the catalog over {@code allProviders}.
     *
     * @param toProcess       the cities to (re)process this run (a subset of, or equal to, allProviders;
     *                        may be empty for a geocoder-only run)
     * @param allProviders    the full provider list — metadata source for the catalog
     * @param outDir          the {@code docs/data} output directory
     * @param baseUrl         base URL prefix for catalog file references
     * @param urlOverrides    optional {@code cityId → source URL} overrides (may be {@code null})
     * @param geocoderCityIds cities whose geocoder data (Photon dump cut) should be refreshed
     *                        (may be {@code null}/empty — the usual case)
     * @param listener        progress callbacks (may be {@code null} → {@link PipelineListener#NOOP})
     */
    public static void run(List<CityProvider> toProcess, List<CityProvider> allProviders,
                           File outDir, String baseUrl, Map<String, String> urlOverrides,
                           java.util.Set<String> geocoderCityIds,
                           PipelineListener listener) throws Exception {
        run(toProcess, allProviders, outDir, baseUrl, urlOverrides, geocoderCityIds, listener,
                new CryptoManager());
    }

    /**
     * As {@link #run(List, List, File, String, Map, java.util.Set, PipelineListener)}, with the
     * signer supplied by the caller. Tests use this to make signing fail.
     */
    static void run(List<CityProvider> toProcess, List<CityProvider> allProviders,
                    File outDir, String baseUrl, Map<String, String> urlOverrides,
                    java.util.Set<String> geocoderCityIds,
                    PipelineListener listener, CryptoManager cryptoManager) throws Exception {
        final PipelineListener l = listener == null ? PipelineListener.NOOP : listener;
        if (!outDir.exists()) outDir.mkdirs();

        logger.info("1. Cryptographic Setup...");
        File privKeyDest = new File(outDir, "private_key.b64");
        File pubKeyDest = new File(outDir, "public_key.b64");
        cryptoManager.loadOrGenerateKeyPair(privKeyDest, pubKeyDest);
        logger.info("   Public key saved/loaded at {}", pubKeyDest.getAbsolutePath());

        // Per-city content fingerprint written into the catalog as "dataVersion".
        // Seeded from the previous catalog so cities NOT reprocessed this run keep
        // their version; reprocessed cities overwrite their entry below.
        File catalogFile = new File(outDir, "catalog.json");
        Map<String, String> dataVersions = new ConcurrentHashMap<>();
        dataVersions.putAll(CatalogBuilder.readDataVersions(catalogFile));
        // Geocoder-Versionen analog: nicht neu geschnittene Städte behalten ihren Stand.
        Map<String, String> geocoderVersions = new ConcurrentHashMap<>();
        geocoderVersions.putAll(CatalogBuilder.readVersions(catalogFile, "geocoderVersion"));

        l.onStart(toProcess.stream().map(CityProvider::getName).toList());
        logger.info("2. Processing {} of {} cities in parallel...", toProcess.size(), allProviders.size());
        ExecutorService executor = Executors.newFixedThreadPool(Math.max(1, toProcess.size()));
        AtomicInteger failed = new AtomicInteger();

        for (CityProvider provider : toProcess) {
            if (urlOverrides != null) {
                String ov = urlOverrides.get(provider.getCityId());
                if (ov != null && !ov.isBlank()) {
                    provider.setSourceUrlOverride(ov);
                    logger.info("[{}] Using source URL override.", provider.getName());
                }
            }
            executor.submit(() -> {
                try {
                    l.onCityStart(provider.getCityId(), provider.getName());
                    logger.info("[{}] Starting background import task...", provider.getName());
                    long trees = processCity(provider, outDir, cryptoManager, dataVersions);
                    logger.info("[{}] Finished pipeline! Created {}.db.gz and .sig successfully.",
                            provider.getName(), provider.getCityId());
                    l.onCityDone(provider.getCityId(), provider.getName(), trees);
                } catch (Exception e) {
                    failed.incrementAndGet();
                    logger.error("[{}] Failed completely with error: {}", provider.getName(), e.getMessage(), e);
                    l.onCityError(provider.getCityId(), provider.getName(), String.valueOf(e.getMessage()));
                }
            });
        }

        executor.shutdown();
        executor.awaitTermination(2, TimeUnit.HOURS);

        // Harmonisierungs-Report (Schicht 3): Arbeitsliste für spätere Alias-Pflege.
        // Landet im Repo-Root (git-ignoriert), nicht in docs/ (das ist GitHub Pages).
        try {
            File reportFile = new File(outDir.getAbsoluteFile().getParentFile().getParentFile(),
                    "harmonization_report.txt");
            HarmonizationReport.shared().writeTo(reportFile);
            logger.info("   Harmonization report written to {}", reportFile.getAbsolutePath());
        } catch (Exception e) {
            logger.warn("   Could not write harmonization report: {}", e.getMessage());
        }

        // Geocoder-Daten (Photon-Dump-Schnitt) für die angeforderten Städte erneuern.
        if (geocoderCityIds != null && !geocoderCityIds.isEmpty()) {
            runGeocoderPhase(geocoderCityIds, allProviders, outDir, cryptoManager, geocoderVersions, l);
        }

        List<String> leftWork = Staging.removeRootIfEmpty(outDir);
        if (!leftWork.isEmpty()) {
            logger.warn("Work folders left in {}: {}. They come from an interrupted run or a swap that "
                            + "could not be undone; each is cleared the next time the same city (or the "
                            + "geocoder cut) runs.",
                    new File(outDir, Staging.ROOT).getAbsolutePath(), leftWork);
        }

        logger.info("3. Generating Catalog...");
        CatalogBuilder.build(catalogFile, allProviders, baseUrl, dataVersions, geocoderVersions);
        logger.info("   Catalog created at {}", catalogFile.getAbsolutePath());

        int ok = toProcess.size() - failed.get();
        logger.info("Done! {} of {} selected cities processed ({} failed) in {}",
                ok, toProcess.size(), failed.get(), outDir.getAbsolutePath());
        l.onFinished(ok, failed.get());
    }

    /** Name des Arbeitsordners der Geocoder-Phase; der Unterstrich schließt eine Stadt-ID aus. */
    private static final String GEOCODER_WORK = "_geocoder";

    /**
     * Geocoder-Phase: stellt den Planet-Dump sicher (Download mit Resume), schneidet
     * die angeforderten Städte in einem Streaming-Durchlauf, signiert und chunkt die
     * Ergebnisse, setzt jede fertige Stadt an die Stelle ihrer bisherigen Dateien und
     * aktualisiert die {@code geocoderVersion}s für den Katalog.
     * Fehler brechen den Lauf nicht ab — die Baumdaten sind bereits publiziert.
     */
    private static void runGeocoderPhase(java.util.Set<String> geocoderCityIds,
                                         List<CityProvider> allProviders, File outDir,
                                         CryptoManager cryptoManager,
                                         Map<String, String> geocoderVersions,
                                         PipelineListener l) {
        List<CityProvider> geoProviders = allProviders.stream()
                .filter(p -> geocoderCityIds.contains(p.getCityId()))
                .toList();
        java.util.function.Consumer<String> note = msg -> {
            logger.info("[geocoder] {}", msg);
            l.onNote(msg);
        };
        // Geschnitten, signiert und geteilt wird in einem Arbeitsordner; erst eine
        // vollständige Stadt ersetzt ihre veröffentlichten Dateien (siehe Staging).
        // Bricht der Schnitt ab, bleibt also der bisherige Stand jeder Stadt stehen.
        try (Staging staging = new Staging(outDir, GEOCODER_WORK)) {
            File repoRoot = outDir.getAbsoluteFile().getParentFile().getParentFile();
            File dump = new File(repoRoot, "geocoder/" + GeocoderCutter.DUMP_FILENAME);
            GeocoderCutter.ensureDump(dump, note);

            Map<String, GeocoderCutter.Result> results =
                    GeocoderCutter.cut(dump, GeocoderCutter.boxesFor(geoProviders), staging.dir(), note);

            for (CityProvider p : geoProviders) {
                GeocoderCutter.Result r = results.get(p.getCityId());
                if (r == null) {
                    l.onGeoCityError(p.getCityId(), p.getName(), "keine Orte im Stadtgebiet gefunden");
                    continue;
                }
                // Je Stadt eigenständig: Scheitert eine beim Signieren oder Einsetzen,
                // behält sie ihren alten Stand, und die übrigen werden trotzdem fertig.
                try {
                    String name = r.file().getName();
                    long compressedBytes = r.file().length();
                    cryptoManager.signFile(r.file(), staging.file(name + ".sig"));
                    int chunks = Chunks.splitIfNeeded(r.file());
                    if (chunks > 0) {
                        logger.info("[geocoder] {} über 50MB — in {} Chunks geteilt.", name, chunks);
                    }
                    staging.publish(name);
                    geocoderVersions.put(p.getCityId(), r.version());
                    l.onGeoCityDone(p.getCityId(), p.getName(), r.places(), compressedBytes);
                } catch (Exception e) {
                    logger.error("[geocoder] {} fehlgeschlagen: {}", p.getName(), e.getMessage(), e);
                    l.onGeoCityError(p.getCityId(), p.getName(), String.valueOf(e.getMessage()));
                }
            }
        } catch (Exception e) {
            logger.error("[geocoder] Phase fehlgeschlagen: {}", e.getMessage(), e);
            for (CityProvider p : geoProviders) {
                l.onGeoCityError(p.getCityId(), p.getName(), String.valueOf(e.getMessage()));
            }
        }
    }

    /**
     * Processes a single city end-to-end: SQLite build → GZIP (with retry for
     * transient Windows file locks) → Ed25519 signature → split into chunks if the
     * archive exceeds {@link Chunks#MAX_SIZE} → publish.
     *
     * <p>All of that happens in a work folder ({@link Staging}), not in {@code outDir}.
     * The city's published files are replaced only at the very end, when archive and
     * signature are both complete. Whatever goes wrong before — the zero-tree guard
     * when a source returns an empty document (Bonn, December 2026), a failed
     * compression, a signature that cannot be written — leaves the last published
     * archive and its signature in place, and the catalog keeps their version. The
     * work folder, including the raw {@code <city>.db}, is removed in every case.
     *
     * @return the number of trees written for this city
     */
    private static long processCity(CityProvider provider, File outDir, CryptoManager cryptoManager,
                                    Map<String, String> dataVersions) throws Exception {
        String dbFileName = provider.getCityId() + ".db";
        String archiveName = dbFileName + ".gz";

        try (Staging staging = new Staging(outDir, provider.getCityId())) {
            File dbFile = staging.file(dbFileName);
            File gzFile = staging.file(archiveName);

            String contentVersion;
            long treeCount;
            DatabaseExporter exporter = new DatabaseExporter(dbFile.getAbsolutePath());
            try {
                exporter.open();
                exporter.createTable();

                provider.processData(exporter);

                // Snapshot the id-independent content fingerprint and tree count before closing.
                contentVersion = exporter.getContentVersion();
                treeCount = exporter.getInsertedCount();
                exporter.close();
            } finally {
                // Also on the way out of an abort: on Windows an open connection keeps
                // the file locked, and the work folder could not be removed.
                try {
                    exporter.close();
                } catch (Exception e) {
                    logger.warn("[{}] Could not close {}: {}", provider.getName(), dbFileName, e.getMessage());
                }
            }

            gzip(dbFile, gzFile);

            // Sign the complete archive; the signature also covers the chunks joined in order.
            cryptoManager.signFile(gzFile, staging.file(archiveName + ".sig"));

            // GitHub Pages and many CDNs limit individual file sizes. Archives exceeding
            // 50 MB are split into numbered chunks (e.g. berlin.db.gz.001, .002, …).
            int chunks = Chunks.splitIfNeeded(gzFile);
            if (chunks > 0) {
                logger.info("[{}] GZ exceeded 50MB — split into {} chunks.", provider.getName(), chunks);
            }

            // Swap the finished set in. This also removes what the new set no longer
            // has: stale chunks of a city that shrank, or the single archive of one
            // that now needs chunks.
            staging.publish(archiveName);

            // Only now: the catalog must name the version of the files that are there.
            dataVersions.put(provider.getCityId(), contentVersion);
            return treeCount;
        }
    }

    /** Compresses {@code source} to {@code target}, retrying on transient Windows file locks. */
    private static void gzip(File source, File target) throws java.io.IOException {
        java.io.IOException gzErr = null;
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                if (target.exists()) target.delete();
                try (FileInputStream fis = new FileInputStream(source);
                     FileOutputStream fos = new FileOutputStream(target);
                     GZIPOutputStream gzos = new GZIPOutputStream(fos)) {
                    byte[] buffer = new byte[8192];
                    int len;
                    while ((len = fis.read(buffer)) > 0) {
                        gzos.write(buffer, 0, len);
                    }
                }
                gzErr = null;
                break;
            } catch (java.io.IOException e) {
                gzErr = e;
                try { Thread.sleep(500L * attempt); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        }
        if (gzErr != null) throw gzErr;
    }
}
