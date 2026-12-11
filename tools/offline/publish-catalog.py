#!/usr/bin/env python3
"""Rebuild the mutable discovery index from immutable regional release fragments."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time

# GitHub's API returns transient 5xx and briefly misses releases created by parallel jobs.
RETRY_DELAYS = (10, 30, 90)


def run_with_retries(command, delays=RETRY_DELAYS):
    for delay in (*delays, None):
        try:
            return subprocess.run(command, check=True, stdout=subprocess.PIPE, text=True).stdout
        except subprocess.CalledProcessError:
            if delay is None:
                raise
            print(f'{command[:3]} failed; retrying in {delay}s', flush=True)
        time.sleep(delay)


def main():
    repository = os.environ['GITHUB_REPOSITORY']
    # gh --paginate --slurp preserves page boundaries; avoid the default 30-release limit.
    pages = json.loads(run_with_retries(['gh', 'api', '--paginate', '--slurp',
                                         f'repos/{repository}/releases?per_page=100']))
    releases = [release for page in pages for release in page]
    with tempfile.TemporaryDirectory() as temporary:
        root = Path(temporary)
        fragments = []
        for release in releases:
            tag = release['tag_name']
            if release['draft'] or not tag.startswith('offline-gf-'):
                continue
            destination = root / str(release['id'])
            run_with_retries(['gh', 'release', 'download', tag, '--repo', repository, '--clobber',
                              '--pattern', 'regional-catalog.json', '--dir', str(destination)])
            fragments.append(destination / 'regional-catalog.json')
        if not fragments:
            raise ValueError('No published regional packages')
        spec = importlib.util.spec_from_file_location('global_regions', Path(__file__).with_name('global-regions.py'))
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        combined = module.merge(fragments)
        # Browser catalog shows the newest publication per region; old URLs remain usable.
        newest = {}
        for entry in combined['regions']:
            identifier = entry['manifest']['id']
            version = entry['manifest']['version']
            key = tuple(int(part) for part in version.split('.'))
            if identifier not in newest or key > newest[identifier][0]:
                newest[identifier] = (key, entry)
        combined['regions'] = [newest[key][1] for key in sorted(newest)]
        output = root / 'regional-catalog.json'
        payload = (json.dumps(combined, ensure_ascii=False, separators=(',', ':')) + '\n').encode()
        if len(payload) > 32 * 1024 * 1024 or len(combined['regions']) > 4096:
            raise ValueError('Catalog exceeds Android discovery limits; split the catalog before publication')
        output.write_bytes(payload)
        existing = subprocess.run(['gh', 'release', 'view', 'offline-catalog', '--repo', repository],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if existing.returncode:
            run_with_retries(['gh', 'release', 'create', 'offline-catalog', str(output), '--repo', repository,
                              '--title', 'Offline regional catalog', '--notes',
                              'Mutable package discovery index. Regional package releases are immutable.', '--latest=false'])
        else:
            run_with_retries(['gh', 'release', 'upload', 'offline-catalog', str(output), '--repo', repository,
                              '--clobber'])


if __name__ == '__main__':
    main()
