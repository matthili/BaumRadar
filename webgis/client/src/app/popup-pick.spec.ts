import { GeoServerService } from './geoserver.service';
import { TreeCandidate, ZoneCandidate, buildPopup, nearestTrees, otherZonesLabel } from './popup-pick';
import { queryPopup, toLonLat, toMercator } from './popup-query';

const tree = (id: string, x: number, y: number, genusDe = 'Pappel'): TreeCandidate => ({
  id, x, y, genusDe, genusEn: null, speciesDe: null, speciesEn: null,
});
const zone = (id: string, genusDe: string, treeCount: number, radiusM = 50): ZoneCandidate => ({
  id, genusDe, treeCount, radiusM,
});

describe('nearestTrees', () => {
  it('wählt den nächsten Baum, egal in welcher Reihenfolge die Kandidaten kommen', () => {
    const a = tree('a', 3, 0);
    const b = tree('b', 8, 0);
    expect(nearestTrees([b, a], 0, 0, 10).map((t) => t.id)).toEqual(['a']);
    expect(nearestTrees([a, b], 0, 0, 10).map((t) => t.id)).toEqual(['a']);
  });

  it('liefert nichts, wenn kein Baum im Fangradius liegt', () => {
    expect(nearestTrees([tree('a', 11, 0)], 0, 0, 10)).toEqual([]);
  });

  it('zeigt Bäume auf derselben Koordinate gemeinsam, Nachbarn daneben nicht', () => {
    const got = nearestTrees([tree('b', 2, 2), tree('c', 2.5, 2), tree('a', 2, 2)], 0, 0, 10);
    expect(got.map((t) => t.id)).toEqual(['a', 'b']);
  });

  it('zählt denselben Baum aus zwei Nachbarkacheln nur einmal', () => {
    expect(nearestTrees([tree('a', 1, 1), tree('a', 1, 1)], 0, 0, 10).length).toBe(1);
  });
});

describe('buildPopup', () => {
  // Der Messfall vom 12.12.2026: eine Pappel in Zug, die in drei Zonen steht.
  const zones = [zone('z1', 'Platane', 4, 50), zone('z2', 'Pappel', 15, 138), zone('z3', 'Ahorn', 9, 104)];

  it('nimmt die Zone der eigenen Gattung als Hauptzone, unabhängig von der Reihenfolge', () => {
    for (const order of [zones, [...zones].reverse()]) {
      const popup = buildPopup([tree('t', 0, 0, 'Pappel')], order)!;
      expect(popup.zone).toEqual({ genusDe: 'Pappel', treeCount: 15, radiusM: 138 });
      expect(popup.otherZones).toEqual({ count: 2, genera: ['Ahorn', 'Platane'] });
    }
  });

  it('nimmt die eigene Zone auch dann, wenn eine fremde größer ist', () => {
    const popup = buildPopup([tree('t', 0, 0, 'Platane')], zones)!;
    expect(popup.zone?.genusDe).toBe('Platane');
    expect(popup.otherZones.genera).toEqual(['Pappel', 'Ahorn']);
  });

  it('nimmt bei mehreren Zonen der eigenen Gattung die größte und zählt die andere mit', () => {
    const popup = buildPopup([tree('t', 0, 0, 'Pappel')], [zone('k', 'Pappel', 3), zone('g', 'Pappel', 15)])!;
    expect(popup.zone?.treeCount).toBe(15);
    expect(popup.otherZones).toEqual({ count: 1, genera: ['Pappel'] });
  });

  it('zeigt ohne Baum die größte Zone am Klickpunkt', () => {
    const popup = buildPopup([], zones)!;
    expect(popup.trees).toEqual([]);
    expect(popup.zone?.genusDe).toBe('Pappel');
    expect(popup.otherZones.count).toBe(2);
  });

  it('zählt dieselbe Zone aus zwei Nachbarkacheln nur einmal', () => {
    const popup = buildPopup([], [zone('z1', 'Ahorn', 9), zone('z1', 'Ahorn', 9)])!;
    expect(popup.otherZones.count).toBe(0);
  });

  it('zeigt einen Baum auch ohne Zone und nichts, wenn nichts getroffen wurde', () => {
    expect(buildPopup([tree('t', 0, 0)], [])).toEqual({
      trees: [{ genusDe: 'Pappel', genusEn: null, speciesDe: null, speciesEn: null }],
      zone: null,
      otherZones: { count: 0, genera: [] },
    });
    expect(buildPopup([], [])).toBeNull();
  });
});

describe('otherZonesLabel', () => {
  it('unterscheidet Einzahl und Mehrzahl und kürzt lange Listen', () => {
    expect(otherZonesLabel({ count: 0, genera: [] })).toBe('');
    expect(otherZonesLabel({ count: 1, genera: ['Ahorn'] })).toBe('Außerdem 1 weitere Zone hier: Ahorn');
    expect(otherZonesLabel({ count: 2, genera: ['Ahorn', 'Platane'] })).toBe('Außerdem 2 weitere Zonen hier: Ahorn, Platane');
    expect(otherZonesLabel({ count: 9, genera: ['A', 'B', 'C', 'D', 'E'] })).toBe('Außerdem 9 weitere Zonen hier: A, B, C, D u. a.');
  });
});

describe('GeoServerService.zonesAtUrl', () => {
  const filterOf = (url: string) => new URL(url, 'http://x').searchParams.get('cql_filter');

  it('fragt per WFS 1.0.0 mit dem Punkt als (Länge Breite)', () => {
    const url = new URL(GeoServerService.zonesAtUrl(8.4939631, 47.1783931, 'INCLUDE'), 'http://x');
    expect(url.searchParams.get('version')).toBe('1.0.0');
    expect(url.searchParams.get('cql_filter')).toBe('INTERSECTS(geom, POINT(8.4939631 47.1783931))');
  });

  it('hängt den aktiven Gattungs-/Stadtfilter an', () => {
    expect(filterOf(GeoServerService.zonesAtUrl(8.5, 47.2, "genus_de IN ('Ahorn') AND city_id = 'zug'")))
      .toBe("INTERSECTS(geom, POINT(8.5 47.2)) AND (genus_de IN ('Ahorn') AND city_id = 'zug')");
  });
});

describe('GeoServerService.treesNearUrl', () => {
  it('fragt per WFS den Fangkasten in EPSG:3857 ab und hängt den Filter an', () => {
    const p = new URL(GeoServerService.treesNearUrl(1000, 2000, 2, "city_id = 'zug'"), 'http://x').searchParams;
    expect(p.get('request')).toBe('GetFeature');
    expect(p.get('srsName')).toBe('EPSG:3857');
    expect(p.get('cql_filter')).toBe("BBOX(geom, 980, 1980, 1020, 2020, 'EPSG:3857') AND (city_id = 'zug')");
  });
});

describe('queryPopup', () => {
  const treeFeature = (id: string, x: number, y: number, genus: string) => ({
    properties: { id, city_id: 'zug', genus_de: genus, genus_en: null, species_de: null, species_en: null },
    geometry: { type: 'Point', coordinates: [x, y] },
  });
  const zoneFeature = (id: string, genus: string, count: number) => ({
    properties: { id, city_id: 'zug', genus_de: genus, tree_count: count, radius_m: 50 },
  });
  const query = { x: 0, y: 0, resolution: 1, cql: 'INCLUDE', trees: true, zones: true };

  it('sucht die Zonen am Standort des nächsten Baums, nicht am Klickpunkt', async () => {
    const urls: string[] = [];
    const result = await queryPopup(query, async (url) => {
      urls.push(url);
      return url.includes('baumradar%3Atrees')
        ? [treeFeature('fern', 9, 0, 'Ahorn'), treeFeature('nah', 3, 4, 'Pappel')]
        : [zoneFeature('z1', 'Ahorn', 9), zoneFeature('z2', 'Pappel', 2)];
    });
    expect([result.x, result.y]).toEqual([3, 4]);
    expect(result.data?.trees.map((t) => t.genusDe)).toEqual(['Pappel']);
    expect(result.data?.zone?.genusDe).toBe('Pappel');
    expect(result.data?.otherZones).toEqual({ count: 1, genera: ['Ahorn'] });
    const [lon, lat] = toLonLat(3, 4);
    expect(new URL(urls[1], 'http://x').searchParams.get('cql_filter')).toBe(`INTERSECTS(geom, POINT(${lon} ${lat}))`);
  });

  it('befragt eine ausgeblendete Ebene nicht', async () => {
    const urls: string[] = [];
    const result = await queryPopup({ ...query, trees: false }, async (url) => {
      urls.push(url);
      return [zoneFeature('z1', 'Ahorn', 9)];
    });
    expect(urls.length).toBe(1);
    expect(urls[0]).toContain('allergy_zones');
    expect(result.data?.trees).toEqual([]);
  });

  it('wählt weit herausgezoomt keinen Einzelbaum mehr, nur noch Zonen', async () => {
    const urls: string[] = [];
    const zoom13 = 156543.03392804097 / 2 ** 13;
    const result = await queryPopup({ ...query, resolution: zoom13 }, async (url) => {
      urls.push(url);
      return [zoneFeature('z1', 'Ahorn', 9)];
    });
    expect(urls.length).toBe(1);
    expect(result.data?.trees).toEqual([]);
    expect(result.data?.zone?.genusDe).toBe('Ahorn');
    // Zoom 14 selbst zählt noch dazu — auch als MapLibre-Zoom 13 gerechnet.
    const mlZoom13 = (2 * Math.PI * 6378137) / (512 * 2 ** 13);
    await queryPopup({ ...query, resolution: mlZoom13 }, async (url) => { urls.push(url); return []; });
    expect(urls.length).toBe(3);
  });

  it('zeigt bei einem Serverfehler nichts statt eines halben Popups', async () => {
    const result = await queryPopup(query, async () => { throw new Error('502'); });
    expect(result.data).toBeNull();
  });

  it('rechnet zwischen WGS84 und EPSG:3857 hin und zurück', () => {
    const [x, y] = toMercator(8.4939631, 47.1783931);
    expect(x).toBeCloseTo(945543.65, 1);
    const [lon, lat] = toLonLat(x, y);
    expect(lon).toBeCloseTo(8.4939631, 9);
    expect(lat).toBeCloseTo(47.1783931, 9);
  });
});
