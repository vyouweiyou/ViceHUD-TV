"""Prepare standalone reviewed police HUD updates with upstream Veyra's reducer."""

import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys
import tempfile


FIELDS = {
    'visual', 'search', 'location', 'displayLocation', 'mobility', 'threat',
    'appearance', 'appearances', 'clothing', 'deployments', 'suspects',
    'tracker', 'wantedStyle', 'action', 'majorEvent',
}


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument('game_sub', type=Path)
    args.add_argument('output', type=Path)
    options = args.parse_args()
    upstream = Path(__file__).resolve().parents[2] / 'upstream/Veyra-LocalizationPlus/scripts/gamesub/python'
    sys.path.insert(0, str(upstream))
    from gamesub.police_metadata import PoliceCatalog, PoliceState

    police = options.game_sub.resolve() / 'police'
    catalog = PoliceCatalog(police / 'police-metadata.sqlite')
    tracks = sqlite3.connect((police / 'unified.tracks.sqlite').as_uri() + '?mode=ro', uri=True)
    output = options.output.resolve()
    try:
        revision, = tracks.execute("SELECT value FROM meta WHERE key='audio_revision'").fetchone()
        with tempfile.TemporaryDirectory(dir=output.parent) as stage:
            staged = Path(stage) / output.name
            with closing(sqlite3.connect(staged)) as db:
                db.executescript('''
                    CREATE TABLE meta(key TEXT PRIMARY KEY,value TEXT NOT NULL);
                    CREATE TABLE projection(audio_id TEXT PRIMARY KEY,status TEXT NOT NULL,reset INTEGER NOT NULL);
                ''')
                db.execute('INSERT INTO meta VALUES (?,?)', ('audio_revision', revision))
                aliases = {}
                for canonical, group in tracks.execute('''
                    SELECT canonical_source_id, group_concat(source_asset_id) FROM source_aliases
                    GROUP BY canonical_source_id HAVING count(*) > 1
                '''):
                    aliases[canonical] = (canonical, *(a for a in group.split(',') if a != canonical))
                rows = tracks.execute('SELECT DISTINCT canonical_source_id FROM source_aliases ORDER BY canonical_source_id')
                for i, (canonical,) in enumerate(rows, 1):
                    if i % 100000 == 0:
                        print(f'Processed {i:,} audio IDs', flush=True)
                    report = catalog.resolve(aliases.get(canonical, (canonical,)))
                    if not report or not (report['updates'] or report.get('pursuit_reset')):
                        continue
                    reducer = PoliceState()
                    reducer.apply(dict(report, occurrence=canonical, updatedAt=0))
                    projected = reducer.snapshot() or {}
                    fields = {k: v for k, v in projected.items() if k in FIELDS}
                    reset = report.get('pursuit_reset') == 'suspect_down' or report['updates'].get('clear') is True
                    if fields or reset:
                        db.execute('INSERT INTO projection VALUES (?,?,?)', (
                            canonical, json.dumps(fields, ensure_ascii=False, separators=(',', ':')), int(reset)))
                count, = db.execute('SELECT count(*) FROM projection').fetchone()
                db.commit()
            staged.replace(output)
        print(f'Wrote {count:,} reviewed police HUD projections to {output}', flush=True)
    finally:
        tracks.close()
        catalog.close()


if __name__ == '__main__':
    main()
