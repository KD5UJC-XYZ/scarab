# SPDX-License-Identifier: Apache-2.0
import io
import json
from pathlib import Path
import sys
import tarfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import licence_reviews

ROOT = Path(__file__).resolve().parents[2]
# The scanner's references of the three items a candidate on the pinned Temurin noble base leaves for review, as
# pinned Syft 1.55.0 wrote them for that base on 2026-12-04.
SCANNED = ['pkg:maven/jrt-fs/jrt-fs@25.0.4.1?package-id=9cd75ba2274d4861',
           'pkg:generic/oracle/openjdk@25.0.4.1%2B1-LTS?package-id=f9b9cb73bd37084f'
           '&repository_url=https%3A%2F%2Fgithub.com%2Fadoptium%2Fjdk25u.git',
           'os:ubuntu@24.04']


def entry(component, **changes):
    return dict(dict(component=component, licence='SYNTHETIC', obligations='Synthetic.', reviewedOn='2026-12-04',
                     decidedBy='owner'), **changes)


def item(component):
    return dict(component=component, reason='component licence interpretation requires review')


def archive(files):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode='w') as tree:
        for name, raw in files.items():
            member = tarfile.TarInfo(name)
            if raw is None:
                member.type, member.linkname = tarfile.SYMTYPE, 'elsewhere.json'
                tree.addfile(member)
            else:
                member.size = len(raw)
                tree.addfile(member, io.BytesIO(raw))
    output.seek(0)
    return tarfile.open(fileobj=output)


class LicenceReviewsTest(unittest.TestCase):
    def test_only_the_package_id_qualifier_is_removed(self):
        for component, expected in [
                ('pkg:maven/jrt-fs/jrt-fs@25.0.4.1?package-id=9cd75ba2274d4861', 'pkg:maven/jrt-fs/jrt-fs@25.0.4.1'),
                (SCANNED[1], 'pkg:generic/oracle/openjdk@25.0.4.1%2B1-LTS'
                             '?repository_url=https%3A%2F%2Fgithub.com%2Fadoptium%2Fjdk25u.git'),
                ('pkg:deb/ubuntu/libc6@2.39-0ubuntu8?arch=amd64&package-id=1&distro=ubuntu-24.04',
                 'pkg:deb/ubuntu/libc6@2.39-0ubuntu8?arch=amd64&distro=ubuntu-24.04'),
                ('pkg:maven/a/b@1?package-id=2#sub/path', 'pkg:maven/a/b@1#sub/path'),
                ('os:ubuntu@24.04', 'os:ubuntu@24.04'), ('libc6', 'libc6'),
                ('os:ubuntu@24.04?', 'os:ubuntu@24.04?'), ('pkg:maven/a/b@1?x=1&&package-id=2', 'pkg:maven/a/b@1?x=1&'),
                ('os:ubuntu@24.04?package-id', 'os:ubuntu@24.04?package-id'),
                ('os:ubuntu@24.04?package-id=', 'os:ubuntu@24.04?package-id=')]:
            with self.subTest(component=component):
                self.assertEqual(licence_reviews.subject(component), expected)

    def test_the_committed_register_covers_the_recorded_scan_of_the_pinned_base(self):
        register = licence_reviews.entries(json.loads((ROOT / licence_reviews.PATH).read_text(encoding='utf-8')))
        unresolved, reviewed = licence_reviews.split([item(c) for c in SCANNED], register)
        self.assertEqual(unresolved, [])
        self.assertEqual([row['entry'] for row in reviewed], [next(e for e in register if e['component'] ==
                                                                   licence_reviews.subject(c)) for c in SCANNED])

    def test_rows_are_derived_from_the_evidence(self):
        jvm = [dict(component='pkg:maven/a/b@1', reason='resolver has no licence declaration')]
        packages = [dict(name='with', copyrightSha256='a' * 64), dict(name='without', copyrightSha256='unavailable')]
        bom = dict(components=[dict(type='library', **{'bom-ref': 'pkg:maven/a/b@1'}),
                               dict(type='library', licenses=[dict(license=dict(id='MIT'))], **{'bom-ref': 'pkg:maven/c/d@1'}),
                               dict(type='file', **{'bom-ref': 'native:x'}), dict(type='operating-system', **{'bom-ref': 'os:ubuntu@24.04'})])
        self.assertEqual(licence_reviews.items(jvm, packages, bom),
                         jvm + [dict(component='without', reason='installed package has no retained copyright file'),
                                item('pkg:maven/a/b@1'),
                                item('os:ubuntu@24.04')])

    def test_rows_compare_in_any_order_but_by_count(self):
        rows = [item('a@1'), item('b@1')]
        self.assertTrue(licence_reviews.same(rows, rows[::-1]))
        self.assertFalse(licence_reviews.same(rows, rows + rows[:1]))
        self.assertFalse(licence_reviews.same(rows, [rows[0], dict(rows[1], reason='other')]))

    def test_another_version_or_spelling_of_a_reviewed_component_is_new(self):
        register = [entry('pkg:maven/jrt-fs/jrt-fs@25.0.4.1'), entry('os:ubuntu@24.04'),
                    entry('pkg:generic/oracle/openjdk@25.0.4.1%2B1-LTS')]
        new = ['pkg:maven/jrt-fs/jrt-fs@25.0.5?package-id=1', 'os:ubuntu@26.04', 'pkg:maven/jrt-fs/jrt-fs@25.0.4.1.1',
               'pkg:generic/oracle/openjdk@25.0.4.1+1-LTS?package-id=2',
               'pkg:generic/oracle/openjdk@25.0.4.1%2B1-LTS?package-id=3&repository_url=https%3A%2F%2Fexample.org',
               'pkg:deb/ubuntu/jrt-fs@25.0.4.1?package-id=4', 'jrt-fs', 'os:ubuntu@24.04?', 'os:ubuntu@24.04#',
               'os:ubuntu@24.04?package-id', 'os:ubuntu@24.04?package-id=',
               'pkg:maven/jrt-fs/jrt-fs@25.0.4.1?package-id=%GG',
               'pkg:maven/jrt-fs/jrt-fs@25.0.4.1?package-id=1&package-id=2']
        unresolved, reviewed = licence_reviews.split([item(c) for c in new], register)
        self.assertEqual((unresolved, reviewed), ([item(c) for c in new], []))

    def test_order_is_kept_and_each_match_carries_its_entry(self):
        register = [entry('pkg:maven/a/b@1'), entry('pkg:maven/c/d@2')]
        items = [item('pkg:maven/c/d@2?package-id=1'), item('pkg:maven/x/y@1'), item('pkg:maven/a/b@1?package-id=2'),
                 item('pkg:maven/z/z@1')]
        unresolved, reviewed = licence_reviews.split(items, register)
        self.assertEqual(unresolved, [items[1], items[3]])
        self.assertEqual(reviewed, [dict(items[0], entry=register[1]), dict(items[2], entry=register[0])])

    def test_items_are_review_rows_without_an_entry(self):
        for bad in ['pkg:maven/a/b@1', dict(reason='no component'), dict(item('pkg:maven/a/b@1'), entry={})]:
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, 'invalid licence review item'):
                licence_reviews.split([bad], [])

    def test_register_refuses_any_other_shape(self):
        good = entry('pkg:maven/a/b@1')
        for bad in [[good], dict(schemaVersion=True, entries=[good]), dict(schemaVersion=2, entries=[good]),
                    dict(schemaVersion=1, entries=[good], extra=1), dict(schemaVersion=1, entries={})]:
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, 'invalid licence review register'):
                licence_reviews.entries(bad)
        for bad in [entry('libc6'), entry('pkg:maven/a/b'), entry('pkg:maven/a/b@'), entry('pkg:maven/a/b@1?package-id=2'),
                    entry('pkg:maven/a/b@1?'), entry('pkg:maven/group/@1'), entry('os:@1'), entry('pkg:maven/a/b@1?x'),
                    entry('pkg:maven/a/b@1?x=1&&y=2'), entry('pkg:maven/a/b@1#'), entry('pkg:maven/a/b@1', decidedBy='agent'),
                    entry('pkg:maven/a/b@1', reviewedOn='2026-12-4'), entry('pkg:maven/a/b@1', reviewedOn='2026-02-30'),
                    entry('pkg:maven/a/b@1', licence=' '), entry('pkg:maven/a/b@1', obligations=None),
                    entry('pkg:maven/a/b@1', versions='*'), {k: v for k, v in good.items() if k != 'licence'}, 'x']:
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, 'invalid licence review register entry'):
                licence_reviews.entries(dict(schemaVersion=1, entries=[bad]))
        with self.assertRaisesRegex(ValueError, 'invalid licence review register entry'):
            licence_reviews.entries(dict(schemaVersion=1, entries=[good, entry('pkg:maven/a/b@1', licence='MIT')]))

    def test_register_is_read_from_the_source_archive(self):
        register = dict(schemaVersion=1, entries=[entry('pkg:maven/a/b@1')])
        with archive({licence_reviews.PATH: json.dumps(register).encode()}) as source:
            self.assertEqual(licence_reviews.register(source), register['entries'])
        with archive({'README.md': b'no register'}) as source:
            self.assertEqual(licence_reviews.register(source), [])
        with archive({licence_reviews.PATH: None}) as source, self.assertRaisesRegex(ValueError, 'not a regular file'):
            licence_reviews.register(source)
        duplicated = b'{"schemaVersion": 1, "entries": [], "entries": []}'
        with archive({licence_reviews.PATH: duplicated}) as source, self.assertRaisesRegex(ValueError, 'duplicate JSON field'):
            licence_reviews.register(source)


if __name__ == '__main__':
    unittest.main()
