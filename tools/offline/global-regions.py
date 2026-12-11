#!/usr/bin/env python3
"""Discover/build bounded Geofabrik regions and merge immutable catalog fragments."""
import argparse
import hashlib
from datetime import date
from html.parser import HTMLParser
from http.client import HTTPException
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import time
from urllib.request import urlopen
from urllib.error import HTTPError, URLError
from urllib.parse import urljoin

INDEX = 'https://download.geofabrik.de/index-v1-nogeom.json'
ROOT = Path(__file__).resolve().parents[2]
# Oversized regions are bisected into at most this many packages.
MAX_PARTS = 8
# Room for the longer final ID and name in a part's manifest compared with its trial build.
PART_MARGIN = 1024 * 1024
# Geofabrik and GitHub runners fail transiently (503s under load, read timeouts, resets).
RETRY_STATUS = {429, 500, 502, 503, 504}
RETRY_DELAYS = (15, 60, 180)


class UnofficialRedirectError(ValueError):
    """A request was redirected outside the official Geofabrik download tree."""


def official_url(url):
    if not re.fullmatch(r'https://download\.geofabrik\.de/[a-z0-9._/-]+', url) or '..' in url or '//' in url[8:]:
        raise ValueError('Expected official Geofabrik HTTPS URL')
    return url


def retrying(action, description, delays=RETRY_DELAYS):
    """Run a network action, retrying transient failures with growing delays."""
    for delay in (*delays, None):
        try:
            return action()
        except (URLError, TimeoutError, ConnectionError, HTTPException) as error:
            permanent = isinstance(error, HTTPError) and error.code not in RETRY_STATUS
            if permanent or delay is None:
                raise
            if isinstance(error, HTTPError):
                error.close()
            print(f'{description} failed ({error}); retrying in {delay}s', file=sys.stderr)
        time.sleep(delay)


def download(url, path, maximum):
    official_url(url)
    retrying(lambda: download_once(url, path, maximum), f'Download of {url}')


def download_once(url, path, maximum):
    path.parent.mkdir(parents=True, exist_ok=True)
    staging = path.with_suffix(path.suffix + '.part')
    try:
        with urlopen(url, timeout=120) as source, staging.open('wb') as target:
            try:
                official_url(source.geturl())
            except ValueError:
                raise UnofficialRedirectError(f'{url} redirected to {source.geturl()}') from None
            if int(source.headers.get('Content-Length', 0)) > maximum:
                raise ValueError('Extract exceeds input budget; select a smaller region or larger runner')
            total = 0
            while block := source.read(1024 * 1024):
                total += len(block)
                if total > maximum:
                    raise ValueError('Download exceeds configured size budget')
                target.write(block)
        staging.replace(path)
    finally:
        staging.unlink(missing_ok=True)


class ExtractChecksumError(ValueError):
    """Upstream bytes and their paired checksum do not agree."""


def verify_extract(pbf, checksum):
    fields = checksum.read_text().split()
    expected = fields[0] if fields else ''
    digest = hashlib.md5()
    with pbf.open('rb') as stream:
        while block := stream.read(1024 * 1024):
            digest.update(block)
    if not re.fullmatch(r'[a-fA-F0-9]{32}', expected) or digest.hexdigest() != expected.lower():
        raise ExtractChecksumError('Geofabrik PBF checksum mismatch')


def dated_extract(latest, html):
    """Choose newest valid dated PBF/checksum pair linked on this region's page."""
    official_url(latest)
    if not latest.endswith('-latest.osm.pbf'):
        raise ValueError('Expected latest extract URL')
    if len(html.encode('utf-8')) > 2 * 1024 * 1024:
        raise ValueError('Region HTML exceeds discovery budget')
    stem = latest.removesuffix('-latest.osm.pbf')
    page = stem + '.html'
    links = set()

    class Links(HTMLParser):
        def handle_starttag(self, tag, attributes):
            if tag.lower() != 'a':
                return
            for key, value in attributes:
                if key.lower() == 'href' and value and '..' not in value:
                    links.add(urljoin(page, value))

    parser = Links()
    parser.feed(html)
    candidates = []
    pattern = re.compile(re.escape(stem) + r'-(\d{6})\.osm\.pbf')
    for link in links:
        match = pattern.fullmatch(link)
        if match is None or link + '.md5' not in links:
            continue
        stamp = match[1]
        try:
            when = date(2000 + int(stamp[:2]), int(stamp[2:4]), int(stamp[4:6]))
        except ValueError:
            continue
        candidates.append((when, official_url(link)))
    if not candidates:
        raise ValueError('Official region page has no dated PBF/checksum pair')
    return max(candidates)[1]


def download_extract(latest, pbf, checksum, maximum):
    try:
        download(latest, pbf, maximum)
        download(latest + '.md5', checksum, 4096)
        verify_extract(pbf, checksum)
        return latest
    except (URLError, TimeoutError, ConnectionError, HTTPException, ExtractChecksumError,
            UnofficialRedirectError) as error:
        print(f'Latest extract unavailable ({error}); resolving official dated extract', file=sys.stderr)
        if isinstance(error, HTTPError):
            error.close()
    page = pbf.parent / 'region-source.html'
    download(latest.removesuffix('-latest.osm.pbf') + '.html', page, 2 * 1024 * 1024)
    source = dated_extract(latest, page.read_text(encoding='utf-8'))
    download(source, pbf, maximum)
    download(source + '.md5', checksum, 4096)
    verify_extract(pbf, checksum)
    return source


def regions(index):
    properties = {f['properties']['id']: f['properties'] for f in index['features']}
    result = []
    for identifier, props in sorted(properties.items()):
        source = props.get('urls', {}).get('pbf')
        if not source:
            continue
        official_url(source)
        if not source.endswith('-latest.osm.pbf'):
            raise ValueError('Unsupported Geofabrik PBF URL')
        ancestor, seen = props, set()
        while not ancestor.get('iso3166-1:alpha2') and ancestor.get('parent') in properties:
            if ancestor['id'] in seen:
                raise ValueError('Cycle in region ancestry')
            seen.add(ancestor['id'])
            ancestor = properties[ancestor['parent']]
        codes = ancestor.get('iso3166-1:alpha2', [])
        result.append({'id': identifier, 'name': props['name'], 'parent': props.get('parent'),
                       'source': source, 'coverage': source.removesuffix('-latest.osm.pbf') + '.poly',
                       'countryCode': codes[0] if len(codes) == 1 else None,
                       'country': ancestor['name'] if codes else None})
    return result


def matrix(value):
    ids = [item.strip() for item in value.split(',') if item.strip()]
    if not ids or len(ids) > 32 or len(ids) != len(set(ids)):
        raise ValueError('Select 1–32 distinct region IDs per batch')
    if any(not re.fullmatch(r'[a-z0-9]+(?:[-/][a-z0-9]+)*', item) for item in ids):
        raise ValueError('Invalid region ID')
    return {'region': ids}


def merge(paths):
    entries = {}
    for path in paths:
        catalog = json.loads(path.read_text())
        if catalog['schemaVersion'] != 1:
            raise ValueError('Unsupported catalog')
        for entry in catalog['regions']:
            key = (entry['manifest']['id'], entry['manifest']['version'])
            if key in entries and entries[key] != entry:
                raise ValueError('Conflicting immutable catalog entries')
            url = entry['archive'].get('url', '')
            if not re.fullmatch(r'https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/releases/download/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\.navframe', url):
                raise ValueError('Missing immutable GitHub package URL')
            entries[key] = entry
    return {'schemaVersion': 1, 'regions': [entries[key] for key in sorted(entries)]}


def build_package(args, selected, identifier, name, poly, source_url, archive, work, map_pmtiles=None, pois=None):
    """Run build-region.py and return the catalog entry it wrote beside the archive."""
    command = [sys.executable, str(ROOT / 'tools/offline/build-region.py'),
               '--id', identifier, '--name', name, '--version', args.version,
               '--pbf', str(args.pbf), '--coverage-poly', str(poly),
               '--coverage-url', selected['coverage'],
               '--planetiler-jar', str(args.planetiler_jar), '--java-heap', args.java_heap,
               '--python', sys.executable,
               '--source-url', source_url, '--output', str(archive), '--work', str(work)]
    if map_pmtiles:
        command += ['--map-pmtiles', str(map_pmtiles)]
    if pois:
        command += ['--pois-sqlite', str(pois)]
    subprocess.run(command, check=True)
    return json.loads((archive.parent / 'regional-catalog.json').read_text())['regions'][0]


def region_geometry(poly):
    from coverage import read_geojson
    from shapely import make_valid
    from shapely.geometry import shape
    geometry = shape(read_geojson(poly))
    return geometry if geometry.is_valid else make_valid(geometry, method='structure', keep_collapsed=False)


def split_region(args, selected, poly, source_url, budget, work):
    """Bisect an oversized region until every part fits the budget; returns (archive, entry, pois)."""
    import split
    slug = selected['id'].replace('/', '-')
    full_pois = work / 'pois-full.sqlite'
    shutil.move(work / 'pois.sqlite', full_pois)
    (work / 'map.pmtiles').unlink(missing_ok=True)
    pending = [((label,), part) for label, part in split.bisect(region_geometry(poly))]
    accepted = []
    while pending:
        path, geometry = pending.pop(0)
        node = work / 'parts' / '-'.join(path)
        trial_id = f"gf-{slug}-trial-{'-'.join(path)}"
        split.write_poly(geometry, node / 'region.poly', selected['id'])
        split.subset_pois(full_pois, node / 'pois-trial.sqlite', geometry, trial_id)
        trial = node / 'trial.navframe'
        build_package(args, selected, trial_id, selected['name'], node / 'region.poly', source_url, trial, node,
                      pois=node / 'pois-trial.sqlite')
        size = trial.stat().st_size
        trial.unlink()
        shutil.rmtree(node / 'tmp', ignore_errors=True)
        print(f"Part {'-'.join(path)} of {selected['id']}: {size} bytes", file=sys.stderr)
        if size < budget - PART_MARGIN:
            accepted.append((path, geometry, node))
            continue
        (node / 'map.pmtiles').unlink(missing_ok=True)
        halves = split.bisect(geometry)
        if len(accepted) + len(pending) + len(halves) > MAX_PARTS:
            raise ValueError(f'Package exceeds publication budget even when split into {MAX_PARTS} parts')
        pending.extend(((*path, label), part) for label, part in halves)
    accepted.sort(key=lambda item: item[0])
    results = []
    for (path, geometry, node), label in zip(accepted, split.part_labels([item[0] for item in accepted])):
        identifier = f'gf-{slug}-{label}'
        pois = node / 'pois-final.sqlite'
        split.subset_pois(full_pois, pois, geometry, identifier)
        archive = args.output / f'{identifier}-{args.version}.navframe'
        entry = build_package(args, selected, identifier, f"{selected['name']} ({label})", node / 'region.poly',
                              source_url, archive, node / 'final', map_pmtiles=node / 'map.pmtiles', pois=pois)
        results.append((archive, entry, pois))
        shutil.rmtree(node / 'final')
        (node / 'map.pmtiles').unlink()
    return results


def build(args, selected):
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]*', args.version):
        raise ValueError('Invalid immutable version')
    if not re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', args.repository):
        raise ValueError('Invalid repository')
    work = args.output / 'work'
    work.mkdir(parents=True, exist_ok=True)
    pbf, poly = work / 'region.osm.pbf', work / 'region.poly'
    checksum = work / 'region.osm.pbf.md5'
    source_url = download_extract(selected['source'], pbf, checksum, args.max_input_mib * 1024 * 1024)
    download(selected['coverage'], poly, 16 * 1024 * 1024)
    args.pbf = pbf
    slug = selected['id'].replace('/', '-')
    archive = args.output / f"gf-{slug}-{args.version}.navframe"
    budget = args.max_package_mib * 1024 * 1024
    entry = build_package(args, selected, f'gf-{slug}', selected['name'], poly, source_url, archive, work)
    if archive.stat().st_size < budget:
        packages = [(archive, entry, work / 'pois.sqlite')]
    else:
        print(f"{selected['id']} is {archive.stat().st_size} bytes; splitting it into parts", file=sys.stderr)
        archive.unlink()
        packages = split_region(args, selected, poly, source_url, budget, work)
    tag = f"offline-gf-{slug}-{args.version}"
    regions = []
    for archive, entry, pois in packages:
        entry['archive']['url'] = f'https://github.com/{args.repository}/releases/download/{tag}/{archive.name}'
        entry.update({key: selected[key] for key in ('countryCode', 'country') if selected[key]})
        entry['region'] = selected['id']
        with sqlite3.connect(pois) as db:
            entry['cameraCount'] = db.execute('SELECT count(*) FROM speed_cameras').fetchone()[0]
        regions.append(entry)
    catalog_path = args.output / 'regional-catalog.json'
    catalog_path.write_text(json.dumps({'schemaVersion': 1, 'regions': regions}, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'archives': [str(item[0]) for item in packages], 'catalog': str(catalog_path), 'tag': tag}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='command', required=True)
    discover = sub.add_parser('discover')
    discover.add_argument('--index', type=Path)
    discover.add_argument('--output', type=Path, required=True)
    plan = sub.add_parser('matrix')
    plan.add_argument('regions')
    combine = sub.add_parser('merge')
    combine.add_argument('catalogs', type=Path, nargs='+')
    combine.add_argument('--output', type=Path, required=True)
    builder = sub.add_parser('build')
    builder.add_argument('--region', required=True)
    builder.add_argument('--version', required=True)
    builder.add_argument('--repository', default=os.environ.get('GITHUB_REPOSITORY', 'Dasemu/NavFrame'))
    builder.add_argument('--planetiler-jar', type=Path, required=True)
    builder.add_argument('--output', type=Path, required=True)
    builder.add_argument('--index', type=Path)
    builder.add_argument('--max-input-mib', type=int, default=2048)
    builder.add_argument('--max-package-mib', type=int, default=500)
    builder.add_argument('--java-heap', default='4g')
    args = parser.parse_args()
    if args.command == 'matrix':
        print(json.dumps(matrix(args.regions)))
        return
    if args.command == 'merge':
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(merge(args.catalogs), ensure_ascii=False, indent=2) + '\n')
        return
    if args.index:
        index = json.loads(args.index.read_text())
    else:
        def load_index():
            with urlopen(INDEX, timeout=60) as response:
                return json.load(response)
        index = retrying(load_index, 'Geofabrik index download')
    available = regions(index)
    if args.command == 'discover':
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps({'schemaVersion': 1, 'sourceIndex': INDEX, 'regions': available}, ensure_ascii=False, indent=2) + '\n')
    else:
        selected = next((r for r in available if r['id'] == args.region), None)
        if selected is None:
            raise ValueError('Region not present in official Geofabrik index')
        build(args, selected)


if __name__ == '__main__':
    main()
