"""Split an oversized Geofabrik region into smaller packages along compass lines."""
import json
import math
import shutil
import sqlite3

# Seven decimals is the precision PMTiles keeps for bounds (E7 integers).
PRECISION = 1e-7


def polygonal(geometry):
    """Keep only the polygonal parts of a clipped geometry, snapped to E7 precision."""
    from shapely import set_precision
    from shapely.geometry import MultiPolygon, Polygon
    geometry = set_precision(geometry, PRECISION)
    parts = [part for part in getattr(geometry, 'geoms', [geometry]) if isinstance(part, (Polygon, MultiPolygon))]
    polygons = [polygon for part in parts for polygon in getattr(part, 'geoms', [part]) if not polygon.is_empty]
    if not polygons:
        return None
    return polygons[0] if len(polygons) == 1 else MultiPolygon(polygons)


def bisect(geometry):
    """Cut a coverage in two across the middle of its longer side; returns (label, part) pairs."""
    from shapely.geometry import box
    west, south, east, north = geometry.bounds
    width = (east - west) * math.cos(math.radians((south + north) / 2))
    if width >= north - south:
        middle = (west + east) / 2
        halves = (('west', box(west, south, middle, north)), ('east', box(middle, south, east, north)))
    else:
        middle = (south + north) / 2
        halves = (('south', box(west, south, east, middle)), ('north', box(west, middle, east, north)))
    result = []
    for label, half in halves:
        part = polygonal(geometry.intersection(half))
        if part is not None:
            result.append((label, part))
    return result


def part_labels(paths):
    """Readable, unique labels such as 'north-west' or 'far-east' for bisection paths."""
    def axis(path, directions):
        steps = [step for step in path if step in directions]
        if not steps:
            return None
        if len(steps) == 1:
            return steps[0]
        return ('far-' if steps[1] == steps[0] else 'central-') + steps[0]

    labels = ['-'.join(part for part in (axis(path, ('north', 'south')), axis(path, ('west', 'east'))) if part)
              for path in paths]
    result = []
    for index, value in enumerate(labels):
        if labels.count(value) > 1:
            value += f'-{labels[:index + 1].count(value)}'
        result.append(value)
    return result


def write_poly(geometry, path, name):
    """Write a (Multi)Polygon in Geofabrik's Osmosis .poly format."""
    lines, ring_number = [name], 1
    for polygon in getattr(geometry, 'geoms', [geometry]):
        for hole, ring in [(False, polygon.exterior)] + [(True, interior) for interior in polygon.interiors]:
            lines.append(('!' if hole else '') + str(ring_number))
            lines.extend(f'{x:.7f} {y:.7f}' for x, y in ring.coords)
            lines.append('END')
            ring_number += 1
    lines.append('END')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('\n'.join(lines) + '\n')


def subset_pois(source, target, coverage, region):
    """Copy a POI catalog keeping only rows inside `coverage`, with matching metadata."""
    from shapely.geometry import Point
    from shapely.prepared import prep
    staging = target.with_suffix(target.suffix + '.part')
    shutil.copyfile(source, staging)
    inside = prep(coverage)
    db = sqlite3.connect(staging)
    try:
        counts = {}
        for table in ('places', 'speed_cameras'):
            rows = db.execute(f'SELECT id, latitude, longitude FROM {table}').fetchall()
            outside = [(identifier,) for identifier, lat, lon in rows if not inside.covers(Point(lon, lat))]
            db.executemany(f'DELETE FROM {table} WHERE id = ?', outside)
            counts[table] = len(rows) - len(outside)
        west, south, east, north = coverage.bounds
        db.executemany('UPDATE metadata SET value = ? WHERE key = ?', [
            (str(counts['places']), 'count'), (str(counts['speed_cameras']), 'camera_count'), (region, 'region'),
            (json.dumps([south, west, north, east], separators=(',', ':')), 'bounds')])
        db.commit()
        db.execute('VACUUM')
    finally:
        db.close()
    staging.replace(target)
    return counts
