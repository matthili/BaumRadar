package org.viennatools.mafue.baumradar.dataprocessor.providers.germany;

import org.viennatools.mafue.baumradar.dataprocessor.providers.*;
import org.viennatools.mafue.baumradar.dataprocessor.providers.austria.*;
import org.viennatools.mafue.baumradar.dataprocessor.providers.germany.*;
import org.viennatools.mafue.baumradar.dataprocessor.providers.switzerland.*;
import org.viennatools.mafue.baumradar.dataprocessor.models.*;
import org.viennatools.mafue.baumradar.dataprocessor.utils.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;

/**
 * City provider for <strong>Freiburg im Breisgau, Germany</strong>.
 *
 * <p>Downloads the tree inventory from Freiburg's geoportal as a paginated
 * WFS GeoJSON export.  The dataset provides a botanical species name
 * ({@code baumart_botanisch}) but no separate genus field, so the genus
 * is extracted by splitting the botanical name on whitespace and taking
 * the first token (which is the Latin genus name by convention).
 */
public class FreiburgProvider extends AbstractGeoJsonProvider {

    @Override
    public String getCityId() {
        return "freiburg";
    }

    @Override
    public String getName() {
        return "Freiburg im Breisgau";
    }

    @Override
    public String getCountry() {
        return "Deutschland";
    }

    @Override
    public double[] getBoundingBox() {
        return new double[]{47.95, 7.78, 48.06, 7.93};
    }

    @Override
    protected String getGeoJsonUrl(int offset) {
        return "https://geoportal.freiburg.de/wfs/gut_pit/gut_pit?service=wfs&version=2.0.0&SRSNAME=EPSG:4326&request=getfeature&typename=baum&outputformat=GEOJSON&startIndex=" + offset + "&count=" + BATCH_SIZE;
    }

    @Override
    protected TreeRecord mapFeatureToTree(JsonNode feature) {
        JsonNode props = feature.path("properties");
        JsonNode geom = feature.path("geometry");
        
        if (props.isMissingNode() || geom.isMissingNode()) return null;
        if (!"Point".equals(geom.path("type").asText())) return null;
        
        JsonNode coords = geom.path("coordinates");
        if (coords.size() < 2) return null;

        double lon = coords.get(0).asDouble();
        double lat = coords.get(1).asDouble();
        
        String id = getCityId() + "_" + UUID.randomUUID().toString();
        
        String botanical = props.path("baumart_botanisch").asText("");
        if (botanical.isEmpty() || botanical.equalsIgnoreCase("null")) return null;

        // Normalize to a clean German genus for cross-city allergy matching;
        // keep the full German species name unchanged.
        String genusDe = Translator.germanGenusFromLatin(botanical);
        if (genusDe.isEmpty()) return null;
        String genusEn = Translator.translateGenus(genusDe);

        String speciesDe = props.path("baumart_deutsch").asText("");
        if (speciesDe.equalsIgnoreCase("null")) speciesDe = "";
        String speciesEn = botanical;

        return new TreeRecord(id, getCityId(), lat, lon, genusDe, genusEn, speciesDe, speciesEn);
    }
}

