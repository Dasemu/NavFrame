import importlib.util
import json
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from coverage import read_geojson
import split

spec = importlib.util.spec_from_file_location('global_regions', Path(__file__).with_name('global-regions.py'))
global_regions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(global_regions)


def poly_text(west, south, east, north):
    return f'x\n1\n{west} {south}\n{east} {south}\n{east} {north}\n{west} {north}\n{west} {south}\nEND\nEND\n'


class SplitGeometryTest(unittest.TestCase):
    def test_bisects_across_longer_side(self):
        from shapely.geometry import box
        wide = split.bisect(box(0, 40, 10, 42))
        self.assertEqual([label for label, _ in wide], ['west', 'east'])
        self.assertEqual(wide[0][1].bounds, (0, 40, 5, 42))
        tall = split.bisect(box(0, 0, 2, 10))
        self.assertEqual([label for label, _ in tall], ['south', 'north'])

    def test_longitude_is_scaled_by_latitude(self):
        from shapely.geometry import box
        # 10 degrees of longitude at 70N are narrower than 6 degrees of latitude.
        self.assertEqual([label for label, _ in split.bisect(box(0, 67, 10, 73))], ['south', 'north'])

    def test_empty_half_is_dropped(self):
        from shapely.geometry import MultiPolygon, box
        # Two islands with nothing in the middle strip still produce two non-empty halves.
        islands = MultiPolygon([box(0, 0, 1, 1), box(9, 0, 10, 1)])
        self.assertEqual(len(split.bisect(islands)), 2)
        self.assertEqual(split.polygonal(box(0, 0, 1, 1).intersection(box(2, 2, 3, 3))), None)

    def test_labels_are_readable_and_unique(self):
        self.assertEqual(split.part_labels([('west',), ('east',)]), ['west', 'east'])
        self.assertEqual(split.part_labels([('east',), ('west', 'north'), ('west', 'south')]),
                         ['east', 'north-west', 'south-west'])
        self.assertEqual(split.part_labels([('west', 'west'), ('west', 'east'), ('east',)]),
                         ['far-west', 'central-west', 'east'])
        # Three cuts on one axis fall back to numbering.
        self.assertEqual(split.part_labels([('west', 'west', 'west'), ('west', 'west', 'east')]),
                         ['far-west-1', 'far-west-2'])

    def test_poly_round_trip_keeps_islands_and_holes(self):
        from shapely.geometry import MultiPolygon, Polygon, shape
        geometry = MultiPolygon([Polygon([(0, 0), (4, 0), (4, 4), (0, 4)], [[(1, 1), (2, 1), (2, 2), (1, 2)]]),
                                 Polygon([(10, 10), (11, 10), (11, 11), (10, 11)])])
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / 'part.poly'
            split.write_poly(geometry, path, 'test')
            restored = shape(read_geojson(path))
        self.assertAlmostEqual(restored.area, geometry.area)
        self.assertTrue(restored.equals(geometry))


class SubsetPoisTest(unittest.TestCase):
    def test_keeps_rows_inside_coverage_and_updates_metadata(self):
        from shapely.geometry import box
        with tempfile.TemporaryDirectory() as temporary:
            source, target = Path(temporary) / 'full.sqlite', Path(temporary) / 'part.sqlite'
            with sqlite3.connect(source) as db:
                db.executescript('''
                    CREATE TABLE metadata(key TEXT PRIMARY KEY, value TEXT);
                    CREATE TABLE places(id TEXT PRIMARY KEY, latitude REAL, longitude REAL);
                    CREATE TABLE speed_cameras(id TEXT PRIMARY KEY, latitude REAL, longitude REAL);
                    INSERT INTO metadata VALUES ('count','3'),('camera_count','2'),('region','gf-x'),('bounds','[]'),('license','ODbL-1.0');
                    INSERT INTO places VALUES ('n1',1,1),('n2',1,6),('n3',4,4);
                    INSERT INTO speed_cameras VALUES ('c1',2,2),('c2',2,8);
                ''')
            counts = split.subset_pois(source, target, box(0, 0, 5, 5), 'gf-x-west')
            with sqlite3.connect(target) as db:
                self.assertEqual(sorted(r[0] for r in db.execute('SELECT id FROM places')), ['n1', 'n3'])
                self.assertEqual([r[0] for r in db.execute('SELECT id FROM speed_cameras')], ['c1'])
                metadata = dict(db.execute('SELECT key, value FROM metadata'))
        self.assertEqual(counts, {'places': 2, 'speed_cameras': 1})
        self.assertEqual((metadata['count'], metadata['camera_count'], metadata['region']), ('2', '1', 'gf-x-west'))
        self.assertEqual(json.loads(metadata['bounds']), [0, 0, 5, 5])
        self.assertEqual(metadata['license'], 'ODbL-1.0')


class SplitRegionTest(unittest.TestCase):
    """Package size is simulated as proportional to the part's area."""

    def run_split(self, width, height, budget_mib, bytes_per_square_degree):
        selected = {'id': 'us/texas', 'name': 'Texas', 'coverage': 'https://download.geofabrik.de/x/texas.poly'}
        built = []

        def fake_build(args, selected, identifier, name, poly, source_url, archive, work, map_pmtiles=None, pois=None):
            from shapely.geometry import shape
            area = shape(read_geojson(poly)).area
            work.mkdir(parents=True, exist_ok=True)
            (work / 'map.pmtiles').write_bytes(b'map')
            archive.parent.mkdir(parents=True, exist_ok=True)
            with archive.open('wb') as stream:
                stream.truncate(int(area * bytes_per_square_degree))
            entry = {'manifest': {'id': identifier, 'name': name}, 'archive': {'path': archive.name}}
            (archive.parent / 'regional-catalog.json').write_text(json.dumps({'schemaVersion': 1, 'regions': [entry]}))
            built.append((identifier, name, map_pmtiles is not None))
            return entry

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            work = root / 'output' / 'work'
            work.mkdir(parents=True)
            (work / 'region.poly').write_text(poly_text(0, 0, width, height))
            (work / 'map.pmtiles').write_bytes(b'whole map')
            with sqlite3.connect(work / 'pois.sqlite') as db:
                db.executescript('CREATE TABLE metadata(key TEXT PRIMARY KEY, value TEXT);'
                                 'CREATE TABLE places(id TEXT PRIMARY KEY, latitude REAL, longitude REAL);'
                                 'CREATE TABLE speed_cameras(id TEXT PRIMARY KEY, latitude REAL, longitude REAL);')
            args = SimpleNamespace(output=root / 'output', version='1.1')
            with patch.object(global_regions, 'build_package', side_effect=fake_build):
                results = global_regions.split_region(args, selected, work / 'region.poly', 'https://x', budget_mib * 1024 * 1024, work)
            names = [archive.name for archive, _, _ in results]
            self.assertFalse((work / 'parts').exists() and any((work / 'parts').rglob('map.pmtiles')))
        return names, built

    def test_two_parts_when_halves_fit(self):
        names, built = self.run_split(10, 4, 500, 15 * 1024 * 1024)
        self.assertEqual(names, ['gf-us-texas-east-1.1.navframe', 'gf-us-texas-west-1.1.navframe'])
        finals = [item for item in built if item[2]]
        self.assertEqual([name for _, name, _ in finals], ['Texas (east)', 'Texas (west)'])

    def test_oversized_half_is_split_again(self):
        # Each half (32 square degrees) is still too big; quarters fit.
        names, _ = self.run_split(16, 4, 500, 20 * 1024 * 1024)
        self.assertEqual(len(names), 4)
        self.assertEqual(len(set(names)), 4)

    def test_gives_up_beyond_max_parts(self):
        with self.assertRaises(ValueError):
            self.run_split(10, 10, 1, 1024 * 1024 * 1024)


if __name__ == '__main__':
    unittest.main()
