package org.viennatools.mafue.baumradar.webgis.loader;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Lädt und parst den Stadtkatalog. */
public final class CatalogClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CatalogClient() {}

    public static Catalog fetch(Config cfg) throws IOException, InterruptedException {
        // HTTP (inkl. Cache-Busting gegen raw.githubusercontent) macht der Downloader —
        // eine Stelle für alle Katalog-Artefakte statt zweier HttpClient-Implementierungen.
        try (Downloader downloader = new Downloader()) {
            return parse(new String(downloader.fetchBytes(cfg.catalogUrl()), StandardCharsets.UTF_8));
        }
    }

    /** Getrennt vom HTTP-Teil, damit das Parsing rein-JVM testbar ist. */
    static Catalog parse(String json) throws IOException {
        try {
            return MAPPER.readValue(json, Catalog.class);
        } catch (JacksonException e) {
            // Jackson 3 wirft ungeprüfte Ausnahmen. Für die Aufrufer bleibt ein
            // kaputter Katalog aber, was er immer war: ein Ein-/Ausgabe-Fehler.
            throw new IOException("Katalog nicht lesbar: " + e.getOriginalMessage(), e);
        }
    }
}
