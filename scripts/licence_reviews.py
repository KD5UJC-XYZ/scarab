#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The licence items the owner has already reviewed (`release/licence-reviews.json`), and the split of a candidate's
licence review into those items and new ones (docs/release-candidates.md). An item is reviewed only when its
component, without the scanner's per-scan `package-id` qualifier, is an entry's component exactly. Every entry names
one version, so another version of a component is new again."""
import datetime
import json
import re

from candidate_manifest import loads

PATH = 'release/licence-reviews.json'
ENTRY = {'component', 'licence', 'obligations', 'reviewedOn', 'decidedBy'}
DATE = re.compile(r'\d{4}-\d{2}-\d{2}')
SCAN_ID = re.compile(r'[0-9A-Za-z]+')
NO_COPYRIGHT = 'installed package has no retained copyright file'
UNINTERPRETED = 'component licence interpretation requires review'


def items(jvm_reviews, packages, image_bom):
    """The rows a candidate's evidence puts up for review, in the builder's order: the JVM components the resolver
    declares no licence for (`candidate_sbom.jvm`), the installed packages without a copyright file, by name alone,
    and every image component other than a file that carries no licence, the JVM ones among them again."""
    return (list(jvm_reviews)
            + [dict(component=p['name'], reason=NO_COPYRIGHT) for p in packages if p['copyrightSha256'] == 'unavailable']
            + [dict(component=c['bom-ref'], reason=UNINTERPRETED) for c in image_bom['components']
               if c.get('type') != 'file' and not c.get('licenses')])


def scan_id(segment):
    key, _, value = segment.partition('=')
    return key == 'package-id' and bool(value)


def subject(component):
    """The component without its `package-id=<id>` qualifier, removed only when it occurs once with a plain
    alphanumeric id as the scanner writes it; everything else stays as written, so a malformed or repeated
    `package-id`, and empty segments, keep a component from matching an entry."""
    rest, mark, subpath = component.partition('#')
    path, question, query = rest.partition('?')
    if question:
        segments = query.split('&')
        ids = [i for i, q in enumerate(segments) if q.partition('=')[0] == 'package-id']
        if len(ids) == 1 and SCAN_ID.fullmatch(segments[ids[0]].partition('=')[2]):
            kept = segments[:ids[0]] + segments[ids[0] + 1:]
            path += '?' + '&'.join(kept) if kept else ''
        else:
            path += '?' + query
    return path + mark + subpath


def well_formed(component):
    """`name@version` with neither empty, then `key=value` qualifiers after `?` and a subpath after `#`, if any, none
    of them empty."""
    rest, mark, subpath = component.partition('#')
    path, question, query = rest.partition('?')
    name, at, version = path.rpartition('@')
    return (bool(at) and bool(name) and name[-1] not in '/:' and bool(version)
            and (not question or all(key and value for key, _, value in (q.partition('=') for q in query.split('&'))))
            and (not mark or bool(subpath)))


def dated(text):
    try:
        return bool(DATE.fullmatch(text)) and datetime.date.fromisoformat(text).isoformat() == text
    except ValueError:
        return False


def entries(register):
    """The register's entries, refusing any other shape, an unversioned, malformed or duplicated component, or a
    component that still carries a `package-id`."""
    if (not isinstance(register, dict) or set(register) != {'schemaVersion', 'entries'}
            or type(register['schemaVersion']) is not int or register['schemaVersion'] != 1
            or not isinstance(register['entries'], list)):
        raise ValueError('invalid licence review register')
    seen = set()
    for entry in register['entries']:
        if (not isinstance(entry, dict) or set(entry) != ENTRY
                or any(not isinstance(entry[k], str) or not entry[k].strip() for k in ENTRY)
                or entry['decidedBy'] != 'owner' or not dated(entry['reviewedOn'])
                or not well_formed(entry['component']) or subject(entry['component']) != entry['component']
                or entry['component'] in seen):
            raise ValueError('invalid licence review register entry')
        seen.add(entry['component'])
    return register['entries']


def register(archive):
    """The entries of the register in an open source archive; a source without one has none, so every item is new."""
    try:
        member = archive.getmember(PATH)
    except KeyError:
        return []
    if not member.isfile():
        raise ValueError('licence review register is not a regular file')
    with archive.extractfile(member) as stream:
        return entries(loads(stream.read().decode('utf-8')))


def split(items, reviews):
    """The items no entry matches, and the matched ones, each with the entry it matched; order is kept."""
    by_component = {entry['component']: entry for entry in reviews}
    unresolved, reviewed = [], []
    for item in items:
        if not isinstance(item, dict) or not isinstance(item.get('component'), str) or 'entry' in item:
            raise ValueError('invalid licence review item')
        entry = by_component.get(subject(item['component']))
        if entry is None:
            unresolved.append(item)
        else:
            reviewed.append(dict(item, entry=entry))
    return unresolved, reviewed


def same(rows, others):
    """The same rows the same number of times, in any order."""
    def key(row):
        return json.dumps(row, sort_keys=True)
    return sorted(map(key, rows)) == sorted(map(key, others))
