package org.viennatools.mafue.baumradar.dataprocessor.providers.austria;

import org.viennatools.mafue.baumradar.dataprocessor.providers.*;
import org.viennatools.mafue.baumradar.dataprocessor.providers.austria.*;
import org.viennatools.mafue.baumradar.dataprocessor.providers.germany.*;
import org.viennatools.mafue.baumradar.dataprocessor.providers.switzerland.*;
import org.viennatools.mafue.baumradar.dataprocessor.models.*;
import org.viennatools.mafue.baumradar.dataprocessor.utils.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * City provider for <strong>Vienna, Austria</strong>.
 *
 * <p>Downloads the municipal tree cadastre (Baumkataster) from the Vienna
 * Open Government Data portal ({@code data.wien.gv.at}) as a WFS CSV export.
 * The CSV uses commas as delimiters and may contain quoted fields with
 * embedded commas.  Coordinates are delivered either as a WKT
 * {@code POINT(lon lat)} in the {@code SHAPE} column or as separate
 * {@code LAT}/{@code LON} columns, depending on the WFS version.
 */
public class ViennaProvider extends AbstractCsvProvider {

    private static final String CSV_URL = "https://data.wien.gv.at/daten/geo?service=WFS&request=GetFeature&version=1.1.0&typeName=ogdwien:BAUMKATOGD&srsName=EPSG:4326&outputFormat=csv";

    private int idIdx = -1;
    private int shapeIdx = -1;
    private int latIdx = -1;
    private int lonIdx = -1;
    private int gattungIdx = -1;
    private int artIdx = -1;

    @Override
    public String getCityId() {
        return "wien";
    }

    @Override
    public String getName() {
        return "Wien";
    }

    @Override
    public String getCountry() {
        return "Österreich";
    }

    @Override
    public double[] getBoundingBox() {
        return new double[]{48.11, 16.16, 48.33, 16.58};
    }

    @Override
    protected String getCsvUrl() {
        return CSV_URL;
    }

    /**
     * Regex that splits on commas but respects double-quoted fields.
     * This is necessary because the Vienna WFS CSV may contain commas
     * inside quoted values (e.g. WKT geometry strings).
     */
    @Override
    protected String getSplitRegex() {
        return ",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)";
    }

    /**
     * Dynamically discovers column indices from the header row.
     * Falls back to hard-coded indices if key columns are not found.
     */
    @Override
    protected void processHeaders(String[] headers) {
        for (int i = 0; i < headers.length; i++) {
            String h = headers[i].toUpperCase().replaceAll("\"", "");
            if (h.contains("BAUM_ID") || h.equals("ID") || h.equals("OBJECTID")) idIdx = (idIdx == -1) ? i : idIdx;
            if (h.equals("SHAPE")) shapeIdx = i;
            if (h.equals("LAT") || h.equals("Y")) latIdx = i;
            if (h.equals("LON") || h.equals("X")) lonIdx = i;
            if (h.contains("GATTUNG")) gattungIdx = i;
            if (h.contains("ART")) artIdx = i;
        }

        if (idIdx == -1 || gattungIdx == -1) {
            idIdx = 0;
            shapeIdx = 1;
            gattungIdx = 5;
            artIdx = 6;
        }
    }

    @Override
    protected TreeRecord mapRowToTree(String[] cols, long lineNumber) {
        if (cols.length <= Math.max(idIdx, gattungIdx)) return null;
        
        String id = cols[idIdx].replaceAll("\"", "");
        if (id.isEmpty()) id = UUID.randomUUID().toString();
        
        // The GATTUNG_ART column combines the botanical and German names, e.g.
        //   "Celtis australis (Südlicher Zürgelbaum)".
        // Derive a clean German genus from the botanical part (for allergy
        // matching) while keeping the German species name (in parentheses) and
        // the botanical name separately — so no detail is lost.
        String raw = cols[gattungIdx].replaceAll("\"", "").trim();
        if (raw.isEmpty() || raw.equalsIgnoreCase("unbekannt")) return null;

        String botanical = raw;
        String speciesDe = "";
        int paren = raw.indexOf('(');
        if (paren >= 0) {
            botanical = raw.substring(0, paren).trim();
            int close = raw.indexOf(')', paren);
            speciesDe = raw.substring(paren + 1, close > paren ? close : raw.length()).trim();
        }

        String genusDe = Translator.germanGenusFromLatin(botanical);
        if (genusDe.isEmpty()) return null;
        String genusEn = Translator.translateGenus(genusDe);
        String speciesEn = botanical;

        double lat = 0;
        double lon = 0;

        if (shapeIdx != -1 && cols.length > shapeIdx) {
            // Parse WKT POINT geometry: "POINT (lon lat)" format
            String shape = cols[shapeIdx].replaceAll("\"", "");
            shape = shape.replace("POINT", "").replace("(", "").replace(")", "").trim();
            String[] coords = shape.split(" ");
            if (coords.length >= 2) {
                try {
                    lon = Double.parseDouble(coords[0].trim());
                    lat = Double.parseDouble(coords[1].trim());
                } catch (NumberFormatException e) {
                    // Ignore
                }
            }
        } else if (latIdx != -1 && lonIdx != -1 && cols.length > Math.max(latIdx, lonIdx)) {
            try {
                lat = Double.parseDouble(cols[latIdx].replaceAll("\"", ""));
                lon = Double.parseDouble(cols[lonIdx].replaceAll("\"", ""));
            } catch (NumberFormatException e) {
                // Ignore
            }
        }

        if (lat == 0 || lon == 0) return null;
        return new TreeRecord(id, getCityId(), lat, lon, genusDe, genusEn, speciesDe, speciesEn);
    }
}

