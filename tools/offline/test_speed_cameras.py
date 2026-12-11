import importlib.util
from pathlib import Path
import unittest
spec = importlib.util.spec_from_file_location('pois', Path(__file__).with_name('build-pois.py'))
pois = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pois)
class CameraExtractionTest(unittest.TestCase):
    def test_international_speed_surveillance(self):
        tags = {'man_made': 'surveillance', 'surveillance:type': 'camera', 'surveillance:zone': 'traffic', 'enforcement': 'maxspeed'}
        self.assertIsNotNone(pois.camera_row('n/2', tags, -35, 149, (-36,148,-34,150)))
        self.assertIsNone(pois.camera_row('n/2', {'man_made': 'surveillance', 'surveillance:type': 'camera'}, -35,149,(-36,148,-34,150)))

    def test_fixed_nodes_only(self):
        self.assertEqual(pois.camera_row('n/1', {'highway':'speed_camera','direction':'forward'},43,-5), ('n/1',43,-5,'forward',None))
        self.assertIsNone(pois.camera_row('n/1', {'highway':'speed_camera','disused':'yes'},43,-5))
        self.assertIsNone(pois.camera_row('n/1', {'highway':'speed_display'},43,-5))
        self.assertIsNone(pois.camera_row('n/1', {'highway':'speed_camera'},float('nan'),-5))
        self.assertIsNone(pois.camera_row('n/1', {'highway':'speed_camera'},40,-5))
    def test_speed_limit(self):
        row = pois.camera_row('n/3', {'highway':'speed_camera','maxspeed':'90'},43,-5)
        self.assertEqual(row[4], 90)
        self.assertEqual(pois.camera_limit('50 mph'), 80)
        for value in (None, 'ES:urban', 'none', '90;50', '0', '999'):
            self.assertIsNone(pois.camera_limit(value))
if __name__ == '__main__': unittest.main()
