#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The licence items the owner has already reviewed (`release/licence-reviews.json`), and the split of a candidate's
licence review into those items and new ones (docs/release-candidates.md). An item is reviewed only when its
component, without the scanner's per-scan `package-id` qualifier, is an entry's component exactly. Every entry names
one version, so another version of a component is new again."""
import datetime
import re

from candidate_manifest import loads

PATH = 'release/licence-reviews.json'
ENTRY = {'component', 'licence', 'obligations', 'reviewedOn', 'decidedBy'}
DATE = re.compile(r'\d{4}-\d{2}-\d{2}')


def subject(component):
    """The component without its `package-id` qualifier; any other qualifier and the subpath stay as written."""
    rest, mark, subpath = component.partition('#')
    path, _, query = rest.partition('?')
    kept = [q for q in query.split('&') if q and q.split('=', 1)[0] != 'package-id']
    return path + ('?' + '&'.join(kept) if kept else '') + mark + subpath


def versioned(component):
    name, _, version = component.partition('#')[0].partition('?')[0].rpartition('@')
    return bool(name) and bool(version)


def dated(text):
    try:
        return bool(DATE.fullmatch(text)) and datetime.date.fromisoformat(text).isoformat() == text
    except ValueError:
        return False


def entries(register):
    """The register's entries, refusing any other shape, an unversioned or duplicated component, or a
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
                or subject(entry['component']) != entry['component'] or not versioned(entry['component'])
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
