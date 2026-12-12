import { PopupData, TreeHit, ZoneHit } from './models';

/**
 * Auswahlregel für die Karten-Sprechblase — eine Regel für beide Karten-Motoren.
 *
 * Vorher zeigte jeder Motor, was seine Abfrage gerade lieferte: OpenLayers bis zu
 * sechs Bäume im 10-Pixel-Umkreis (bei wenig Zoom lauter Nachbarn), MapLibre nur
 * Bäume exakt unter dem Mauszeiger, und von allen Zonen an der Stelle die zufällig
 * erste. Derselbe Baum ergab so je nach Zoomstufe und Ansicht ein anderes Popup.
 *
 * Jetzt gilt:
 * - Gezeigt wird der eine Baum, der dem Klick am nächsten liegt (Fangradius
 *   {@link PICK_RADIUS_PX}); mehrere nur, wenn sie auf derselben Koordinate stehen.
 * - Zonen werden dort gesucht, wo der Baum steht — nicht dort, wo geklickt wurde.
 * - Hauptzone ist die Zone der eigenen Gattung (bei mehreren die größte); alle
 *   übrigen Zonen an der Stelle schrumpfen auf eine Hinweiszeile.
 */

/** Fangradius um den Klickpunkt, in Bildschirm-Pixeln (beide Motoren). */
export const PICK_RADIUS_PX = 10;

/**
 * Gröbste Kartenauflösung (EPSG:3857-Einheiten je Pixel), bei der ein Klick noch
 * einen Einzelbaum wählt: Zoomstufe 14 in OpenLayers-Zählung — ab dort zeichnet die
 * Browser-Ansicht Einzelbäume statt Rasterzellen. Weiter draußen decken 10 Pixel
 * Hunderte Meter ab; „der nächste Baum" wäre dort beliebig, und in der Browser-
 * Ansicht ist er nicht einmal zu sehen. Dort zeigt das Popup nur die Zonen.
 */
export const TREE_PICK_MAX_RESOLUTION = (156543.03392804097 / 2 ** 14) * 1.0001;

/**
 * Obergrenze für die Baum-Abfrage. Gemessen liegen im dichtesten 20-Pixel-Kasten der
 * Zoomstufe 14 rund 270 Bäume (Wien 246, Zug 269); fehlt der nächste Baum in einer
 * gekappten Antwort, wäre die Auswahl falsch.
 */
export const PICK_MAX_FEATURES = 1000;

/** Baum mit Lage in einem ebenen System — die Einheit bestimmt der Aufrufer (Pixel oder Meter). */
export interface TreeCandidate extends TreeHit {
  id: string;
  x: number;
  y: number;
}

export interface ZoneCandidate extends ZoneHit {
  id: string;
}

/**
 * Der dem Punkt nächste Baum innerhalb von `maxDistance`, dazu alle Bäume auf exakt
 * derselben Koordinate. Leer, wenn kein Baum im Fangradius liegt. Doppelte Einträge
 * (derselbe Baum aus zwei Nachbarkacheln) zählen einmal.
 */
export function nearestTrees(candidates: TreeCandidate[], x: number, y: number, maxDistance: number): TreeCandidate[] {
  const unique = [...new Map(candidates.map((c) => [c.id, c])).values()];
  const inReach = unique
    .map((c) => ({ c, d: Math.hypot(c.x - x, c.y - y) }))
    .filter((e) => e.d <= maxDistance)
    .sort((a, b) => a.d - b.d || a.c.id.localeCompare(b.c.id));
  if (inReach.length === 0) return [];
  const nearest = inReach[0].c;
  return inReach
    .map((e) => e.c)
    .filter((c) => c.x === nearest.x && c.y === nearest.y)
    .sort((a, b) => a.id.localeCompare(b.id));
}

/** Größte Zone zuerst; die weiteren Kriterien machen die Reihenfolge eindeutig. */
function byZoneSize(a: ZoneCandidate, b: ZoneCandidate): number {
  return b.treeCount - a.treeCount || b.radiusM - a.radiusM || a.genusDe.localeCompare(b.genusDe, 'de') || a.id.localeCompare(b.id);
}

/**
 * Baut den Popup-Inhalt aus den gewählten Bäumen und allen Zonen an deren Standort
 * (bzw. am Klickpunkt, wenn kein Baum getroffen wurde). `null` = nichts zu zeigen.
 */
export function buildPopup(trees: TreeCandidate[], zones: ZoneCandidate[]): PopupData | null {
  if (trees.length === 0 && zones.length === 0) return null;
  const sorted = [...new Map(zones.map((z) => [z.id, z])).values()].sort(byZoneSize);
  const genus = trees[0]?.genusDe;
  const main = (genus !== undefined ? sorted.find((z) => z.genusDe === genus) : undefined) ?? sorted[0] ?? null;
  const others = sorted.filter((z) => z !== main);
  const strip = ({ genusDe, treeCount, radiusM }: ZoneHit): ZoneHit => ({ genusDe, treeCount, radiusM });
  return {
    trees: trees.map(({ genusDe, genusEn, speciesDe, speciesEn }): TreeHit => ({ genusDe, genusEn, speciesDe, speciesEn })),
    zone: main ? strip(main) : null,
    otherZones: { count: others.length, genera: [...new Set(others.map((z) => z.genusDe))] },
  };
}

/** Hinweiszeile zu den übrigen Zonen, z. B. „Außerdem 2 weitere Zonen hier: Ahorn, Platane". */
export function otherZonesLabel(other: PopupData['otherZones'], maxGenera = 4): string {
  if (other.count === 0) return '';
  const head = other.count === 1 ? 'Außerdem 1 weitere Zone hier' : `Außerdem ${other.count} weitere Zonen hier`;
  const shown = other.genera.slice(0, maxGenera).join(', ');
  return `${head}: ${shown}${other.genera.length > maxGenera ? ' u. a.' : ''}`;
}
