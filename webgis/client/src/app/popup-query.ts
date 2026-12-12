import { GeoServerService } from './geoserver.service';
import { PopupData } from './models';
import { PICK_RADIUS_PX, TREE_PICK_MAX_RESOLUTION, TreeCandidate, ZoneCandidate, buildPopup, nearestTrees } from './popup-pick';

/**
 * Klick-Abfrage für die Karten-Sprechblase — derselbe Weg für beide Karten-Motoren.
 *
 * Auch die Browser-Ansicht fragt hier den Server, obwohl Bäume und Zonen schon in
 * ihren Vektorkacheln stecken: Kacheln tragen bei wenig Zoom gerundete Lagen und
 * vereinfachte Zonenränder. Gemessen (Wien, 12.12.2026) ergab derselbe Baum aus den
 * Kacheln der niedrigsten Baum-Zoomstufe 22 weitere Zonen, exakt gerechnet sind es
 * 23. Soll das Popup auf jeder Zoomstufe und in beiden Ansichten dasselbe zeigen,
 * muss die Antwort aus den exakten Daten kommen.
 *
 * Zwei WFS-Anfragen pro Klick: alle Bäume im Fangkasten (daraus der nächste), dann
 * alle Zonen, die den Standort dieses Baums enthalten. Weiter herausgezoomt als
 * {@link TREE_PICK_MAX_RESOLUTION} entfällt die Baum-Anfrage.
 */

/** Halber Erdumfang in EPSG:3857 (Meter am Äquator). */
const HALF_WORLD = 20037508.342789244;

/** WGS84 (Länge, Breite) → EPSG:3857. */
export function toMercator(lon: number, lat: number): [number, number] {
  const y = Math.log(Math.tan(((90 + lat) * Math.PI) / 360)) / (Math.PI / 180);
  return [(lon * HALF_WORLD) / 180, (y * HALF_WORLD) / 180];
}

/** EPSG:3857 → WGS84 (Länge, Breite). */
export function toLonLat(x: number, y: number): [number, number] {
  const lat = (Math.atan(Math.exp(((y / HALF_WORLD) * 180 * Math.PI) / 180)) * 360) / Math.PI - 90;
  return [(x / HALF_WORLD) * 180, lat];
}

export interface PickQuery {
  /** Klickpunkt in EPSG:3857. */
  x: number;
  y: number;
  /** Kartenauflösung am Bildschirm: EPSG:3857-Einheiten je Pixel. */
  resolution: number;
  /** Aktiver Gattungs-/Stadtfilter als CQL (`INCLUDE` = keiner). */
  cql: string;
  /** Sichtbarkeit der Ebenen — eine ausgeblendete Ebene wird nicht befragt. */
  trees: boolean;
  zones: boolean;
}

export interface PickResult {
  /** Popup-Inhalt; `null` = nichts getroffen (oder Abfrage fehlgeschlagen). */
  data: PopupData | null;
  /** Wo das Popup hingehört (EPSG:3857): der gewählte Baum, sonst der Klickpunkt. */
  x: number;
  y: number;
}

interface GeoJsonFeature {
  properties: Record<string, unknown>;
  geometry?: { type: string; coordinates: unknown } | null;
}

type FetchFeatures = (url: string) => Promise<GeoJsonFeature[]>;

async function fetchFeatures(url: string): Promise<GeoJsonFeature[]> {
  const response = await fetch(url);
  if (!response.ok) throw new Error(`GeoServer antwortet mit ${response.status}`);
  return ((await response.json()) as { features?: GeoJsonFeature[] }).features ?? [];
}

export async function queryPopup(q: PickQuery, load: FetchFeatures = fetchFeatures): Promise<PickResult> {
  try {
    let trees: TreeCandidate[] = [];
    if (q.trees && q.resolution <= TREE_PICK_MAX_RESOLUTION) {
      // Die Lage kommt in EPSG:3857 zurück (srsName der Anfrage); der Fangradius
      // kommt über die Auflösung in dieselbe Einheit.
      const candidates = (await load(GeoServerService.treesNearUrl(q.x, q.y, q.resolution, q.cql))).flatMap(
        (f): TreeCandidate[] => {
          const xy = f.geometry?.type === 'Point' ? (f.geometry.coordinates as number[]) : undefined;
          if (!xy) return [];
          const p = f.properties;
          return [{
            id: `${p['city_id']}/${p['id']}`,
            x: xy[0],
            y: xy[1],
            genusDe: (p['genus_de'] as string) ?? 'Unbekannt',
            genusEn: (p['genus_en'] as string) ?? null,
            speciesDe: (p['species_de'] as string) ?? null,
            speciesEn: (p['species_en'] as string) ?? null,
          }];
        },
      );
      trees = nearestTrees(candidates, q.x, q.y, PICK_RADIUS_PX * q.resolution);
    }
    // Zonen dort suchen, wo der Baum steht — nicht dort, wo geklickt wurde.
    const [x, y] = trees.length > 0 ? [trees[0].x, trees[0].y] : [q.x, q.y];

    let zones: ZoneCandidate[] = [];
    if (q.zones) {
      const [lon, lat] = toLonLat(x, y);
      zones = (await load(GeoServerService.zonesAtUrl(lon, lat, q.cql))).map((f): ZoneCandidate => {
        const p = f.properties;
        return {
          id: `${p['city_id']}/${p['id']}`,
          genusDe: (p['genus_de'] as string) ?? 'Unbekannt',
          treeCount: Number(p['tree_count'] ?? 0),
          radiusM: Number(p['radius_m'] ?? 0),
        };
      });
    }
    return { data: buildPopup(trees, zones), x, y };
  } catch {
    return { data: null, x: q.x, y: q.y };
  }
}
