# SPDX-License-Identifier: Apache-2.0
"""reference_inventory and check_reference_inventory: the generated list, the chain of re-pins, the decisions the
guard requires, and the watch issue, on synthetic repositories (no network)."""
from pathlib import Path
import io
import json
import os
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_reference_inventory as check
import reference_inventory as ri

OLD = 'a' * 40
NEW = 'b' * 40
LEDGER = 'c' * 40
CONSENSUS_OLD = 'd' * 40
CONSENSUS_NEW = 'e' * 40
NETWORK_OLD = '1' * 40
NETWORK_NEW = '2' * 40

PROJECT = '''packages: cardano-node

source-repository-package
  type: git
  location: https://github.com/IntersectMBO/ouroboros-consensus
  tag: {consensus}

source-repository-package
  type: git
  location: https://github.com/IntersectMBO/ouroboros-network
  tag: {network}
  --sha256: sha256-x
  subdir:
    network-mux
    ouroboros-network

-- source-repository-package
--   location: https://github.com/IntersectMBO/cardano-cli

source-repository-package
  type: git
  location: https://github.com/IntersectMBO/cardano-api.git
  tag: {api}
'''

MEMPOOL_OLD = '''module Mempool where

capacity :: Int -> Int
capacity x = x

removedRule :: Int
removedRule = 1
'''
MEMPOOL_NEW = '''module Mempool where

-- | Reworded.
capacity :: Int -> Int
capacity x = if quorum then x else 0

quorum :: Bool
quorum = True
'''
TEST_OLD = '''module Test.Mempool where

tests :: TestTree
tests = testGroup "Mempool" [testCase "capacity" t1]

helper :: Int
helper = 1
'''
TEST_NEW = '''module Test.Mempool where

tests :: TestTree
tests = testGroup "Mempool" [testCase "capacity" t1, testCase "no quorum, no capacity" t2]

helper :: Int
helper = 2
'''

TREES = {
    ('IntersectMBO/cardano-node', OLD): {
        'cabal.project': PROJECT.format(network=NETWORK_OLD, api='f' * 40, consensus=CONSENSUS_OLD)},
    ('IntersectMBO/cardano-node', NEW): {
        'cabal.project': PROJECT.format(network=NETWORK_NEW, api='f' * 40, consensus=CONSENSUS_NEW)},
    ('IntersectMBO/cardano-ledger', LEDGER): {'eras/Rules.hs': 'module Rules where\n\nr :: Int\nr = 1\n'},
    ('IntersectMBO/ouroboros-consensus', CONSENSUS_OLD): {
        'src/Mempool.hs': MEMPOOL_OLD, 'test/Test/Mempool.hs': TEST_OLD, 'tracing/Trace.hs': 'module Trace where\n',
        'README.md': 'not watched'},
    ('IntersectMBO/ouroboros-consensus', CONSENSUS_NEW): {
        'src/Mempool.hs': MEMPOOL_NEW, 'test/Test/Mempool.hs': TEST_NEW,
        'tracing/Trace.hs': 'module Trace where\n\nt :: Int\nt = 1\n', 'cddl/notify.cddl': 'notify = [0]\n',
        'README.md': 'still not watched'},
    ('IntersectMBO/ouroboros-network', NETWORK_OLD): {'mux/Mux.hs': 'module Mux where\n\nm :: Int\nm = 1\n'},
    ('IntersectMBO/ouroboros-network', NETWORK_NEW): {'mux/Mux.hs': 'module Mux where\n\nm :: Int\nm = 1\n'},
}

SCOPE = {
    'repositories': {
        'IntersectMBO/cardano-node': {'watch': ['**/*.hs', 'cabal.project'], 'tests': [], 'rules': []},
        'IntersectMBO/cardano-ledger': {'watch': ['**/*.hs'], 'tests': [], 'rules': []},
        'IntersectMBO/ouroboros-consensus': {
            'watch': ['**/*.hs', '**/*.cddl'], 'tests': ['test/**'],
            'rules': [{'globs': ['tracing/**'], 'reason': 'tracing', 'why': 'what the node reports'}]},
        'IntersectMBO/ouroboros-network': {'watch': ['**/*.hs'], 'tests': [], 'rules': []},
    },
    'builds': {'Leios': {
        'slots': {
            'node': {'repository': 'IntersectMBO/cardano-node', 'from': 'ReferenceBuild'},
            'ledger': {'repository': 'IntersectMBO/cardano-ledger', 'from': 'ReferenceBuild',
                       'excludePaths': ['libs/binary/**']},
            'binary': {'repository': 'IntersectMBO/cardano-ledger', 'from': 'ReferenceBuild',
                       'paths': ['libs/binary/**']},
            'consensus': {'repository': 'IntersectMBO/ouroboros-consensus', 'from': 'ReferenceBuild'},
            'network': {'repository': 'IntersectMBO/ouroboros-network', 'from': 'cabal.project'}},
        'baseline': {'node': OLD, 'ledger': LEDGER, 'binary': LEDGER, 'consensus': CONSENSUS_OLD},
        'unwatched': {'IntersectMBO/cardano-api': 'a client library'},
        'track': {'consensus': 'leios-main'}}},
}
OLD_PINS = {'node': OLD, 'ledger': LEDGER, 'binary': LEDGER, 'consensus': CONSENSUS_OLD}
NEW_PINS = {'node': NEW, 'ledger': LEDGER, 'binary': LEDGER, 'consensus': CONSENSUS_NEW}


def fake_fetch(repository: str, revision: str, target: Path) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(target, 'w:gz') as tar:
        for path, text in TREES[(repository, revision)].items():
            data = text.encode()
            info = tarfile.TarInfo(f'{repository.split("/")[1]}-{revision}/{path}')
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))


class Fixture(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.sources = ri.Sources(Path(self.temporary.name), fake_fetch)

    def units(self) -> ri.Units:
        return ri.generate_units(SCOPE, 'Leios', OLD_PINS, NEW_PINS, self.sources)

    def inventory(self, decisions: dict | None = None, units: ri.Units | None = None) -> ri.Inventory:
        document = {'schema': ri.DECISIONS_SCHEMA, 'build': 'Leios', 'decisions': decisions or {}}
        return ri.Inventory('Leios-aaaaaaaa-bbbbbbbb', units or self.units(), document, ri.decisions_text(document))


class GlobsAndProjectTest(unittest.TestCase):
    def test_globs(self):
        self.assertTrue(ri.matches(['**/test/**'], 'a/test/B.hs'))
        self.assertTrue(ri.matches(['**/test/**'], 'test/B.hs'))
        self.assertFalse(ri.matches(['**/test/**'], 'a/testlib/B.hs'))
        self.assertTrue(ri.matches(['**/*.hs'], 'Setup.hs'))
        self.assertFalse(ri.matches(['src/*.hs'], 'src/a/B.hs'))
        self.assertTrue(ri.matches(['src/unstable-*testlib*/**'], 'src/unstable-cardano-testlib/X.hs'))

    def test_the_source_packages_of_a_cabal_project(self):
        self.assertEqual(ri.source_packages(PROJECT.format(network=NETWORK_NEW, api='f' * 40, consensus=CONSENSUS_NEW)),
                         {'IntersectMBO/ouroboros-network': NETWORK_NEW, 'IntersectMBO/cardano-api': 'f' * 40,
                          'IntersectMBO/ouroboros-consensus': CONSENSUS_NEW})
        with self.assertRaises(ri.InventoryError):
            ri.source_packages('source-repository-package\n  type: git\n  tag: ' + NEW + '\n')

    def test_reference_build_cases_are_read_and_an_unreadable_one_fails(self):
        builds = ri.reference_builds()
        self.assertIn('Leios', builds)
        self.assertEqual(set(builds['Leios']), set(ri.BUILD_SLOTS))

    def test_egress_selection_preserves_pins_and_rejects_an_unrecognised_argument(self):
        prefix = ('case Leios extends ReferenceBuild("leios", ReferenceBuild.Stability.Unstable, '
                  f'ReferenceBuild.Pins("{OLD}", "{LEDGER}", "{LEDGER}", "{CONSENSUS_OLD}")')
        pins = ri.parse_reference_builds(prefix + ')')
        for policy in ('Ordinary', 'W49'):
            self.assertEqual(ri.parse_reference_builds(prefix + f', ReferenceBuild.Egress.{policy})'), pins)
        with self.assertRaises(ri.InventoryError):
            ri.parse_reference_builds(prefix + ', ReferenceBuild.Egress.Unknown)')


class GenerateTest(Fixture):
    def test_the_items_of_a_re_pin(self):
        units = self.units()
        found = {(i.id, i.list, i.change) for i in units.items}
        consensus = 'IntersectMBO/ouroboros-consensus'
        self.assertEqual(found, {
            (f'IntersectMBO/cardano-node:cabal.project:file', 'definitions', 'changed'),
            (f'{consensus}:cddl/notify.cddl:file', 'definitions', 'added'),
            (f'{consensus}:src/Mempool.hs:value capacity', 'definitions', 'changed'),
            (f'{consensus}:src/Mempool.hs:value quorum', 'definitions', 'added'),
            (f'{consensus}:src/Mempool.hs:value removedRule', 'definitions', 'removed'),
            (f'{consensus}:test/Test/Mempool.hs:test no quorum, no capacity', 'tests', 'added'),
            (f'{consensus}:test/Test/Mempool.hs:file', 'tests', 'changed'),
            (f'{consensus}:tracing/Trace.hs:value t', 'definitions', 'added'),
        })
        self.assertEqual(units.header['to']['network']['revision'], NETWORK_NEW)
        self.assertEqual(units.header['start']['consensus']['revisions'], [CONSENSUS_OLD])
        self.assertIn({'repository': 'IntersectMBO/cardano-api', 'revision': 'f' * 40}, units.header['dependencies'])
        self.assertEqual(units.header['digest'], ri.items_digest(units))

    def test_the_list_reads_back_and_an_edited_list_is_refused(self):
        units = self.units()
        text = units.text()
        self.assertEqual(ri.parse_units(text, 'x').items, units.items)
        lines = text.split('\n')
        with self.assertRaises(ri.InventoryError):
            ri.parse_units('\n'.join([lines[0]] + lines[2:]) + 'x', 'x')
        with self.assertRaises(ri.InventoryError):
            ri.parse_units('\n'.join([lines[0], lines[2], lines[1]] + lines[3:]), 'x')

    def test_two_slots_that_overlap_are_refused(self):
        scope = json.loads(json.dumps(SCOPE))
        del scope['builds']['Leios']['slots']['binary']['paths']
        pins = dict(NEW_PINS, ledger=LEDGER, binary=LEDGER)
        old = dict(OLD_PINS)
        TREES[('IntersectMBO/cardano-ledger', 'f' * 40)] = {'eras/Rules.hs': 'module Rules where\n'}
        self.addCleanup(TREES.pop, ('IntersectMBO/cardano-ledger', 'f' * 40))
        with self.assertRaises(ri.InventoryError):
            ri.generate_units(scope, 'Leios', dict(old, ledger='f' * 40, binary='f' * 40), pins, self.sources)


class StartTest(Fixture):
    def test_a_cited_older_revision_of_the_lineage_is_compared_too(self):
        older = '3' * 40
        TREES[('IntersectMBO/ouroboros-consensus', older)] = dict(
            TREES[('IntersectMBO/ouroboros-consensus', CONSENSUS_OLD)],
            **{'src/Mempool.hs': 'module Mempool where\n\nlegacy :: Int\nlegacy = 0\n'})
        self.addCleanup(TREES.pop, ('IntersectMBO/ouroboros-consensus', older))
        units = ri.generate_units(SCOPE, 'Leios', OLD_PINS, NEW_PINS, self.sources, {'consensus': [older]})
        found = {i.key: (i.change, i.before) for i in units.items if i.file == 'src/Mempool.hs'}
        self.assertEqual(found['value legacy'][0], 'removed')
        # a unit that differs from the old pin keeps the change from the old pin
        self.assertEqual(found['value capacity'][1],
                         next(i.before for i in self.units().items if i.key == 'value capacity'))
        self.assertEqual(found['value removedRule'][0], 'removed')
        self.assertEqual(units.header['start']['consensus']['revisions'], [older, CONSENSUS_OLD])

    def test_the_registered_pins_the_code_cites(self):
        root = Path(self.temporary.name) / 'tree'
        source = root / 'node' / 'src' / 'main' / 'scala' / 'A.scala'
        source.parent.mkdir(parents=True)
        source.write_text(f'// `Mempool.hs:10` at ouroboros-consensus {CONSENSUS_OLD[:8]}, and commit 0123abcd\n')
        registry = [{'repository': 'IntersectMBO/ouroboros-consensus', 'revision': CONSENSUS_OLD},
                    {'repository': 'IntersectMBO/ouroboros-consensus', 'revision': CONSENSUS_NEW}]
        cited = ri.cited_revisions(root, SCOPE, registry)
        self.assertEqual(cited, {'IntersectMBO/ouroboros-consensus': {CONSENSUS_OLD: ['node/src/main/scala/A.scala']}})
        scope = json.loads(json.dumps(SCOPE))
        scope['builds']['Leios']['lineage'] = {'consensus': [CONSENSUS_NEW, CONSENSUS_OLD]}
        self.assertEqual(ri.required_starts(scope, 'Leios', cited), {'consensus': [CONSENSUS_OLD]})


class CitedTest(Fixture):
    def test_a_cited_pin_is_accounted_for_and_a_cited_lineage_revision_is_compared_from(self):
        older = '3' * 40
        scope = json.loads(json.dumps(SCOPE))
        scope['builds']['Leios']['lineage'] = {'consensus': [older]}
        pins = [{'repository': 'IntersectMBO/ouroboros-consensus', 'revision': r} for r in (older, '4' * 40)]
        inventory = self.inventory()
        chains = {'Leios': ri.chain('Leios', OLD_PINS, OLD_PINS, [inventory])}
        builds = {'Leios': OLD_PINS}
        stray = {'IntersectMBO/ouroboros-consensus': {'4' * 40: ['a.scala']}}
        self.assertTrue(any('no build\'s pins, lineage or inventory names' in p
                            for p in check.check_cited(scope, builds, pins, chains, stray)))
        scope['repositories']['IntersectMBO/ouroboros-consensus']['otherPins'] = {'4' * 40: 'a corpus\'s pin'}
        self.assertEqual(check.check_cited(scope, builds, pins, chains, stray), [])
        lineage = {'IntersectMBO/ouroboros-consensus': {older: ['a.scala']}}
        self.assertTrue(any('compares its consensus from it' in p
                            for p in check.check_cited(scope, builds, pins, chains, lineage)))
        TREES[('IntersectMBO/ouroboros-consensus', older)] = TREES[('IntersectMBO/ouroboros-consensus', CONSENSUS_OLD)]
        self.addCleanup(TREES.pop, ('IntersectMBO/ouroboros-consensus', older))
        covering = self.inventory({}, ri.generate_units(scope, 'Leios', OLD_PINS, NEW_PINS, self.sources,
                                                         {'consensus': [older]}))
        chains = {'Leios': ri.chain('Leios', OLD_PINS, OLD_PINS, [covering])}
        self.assertEqual(check.check_cited(scope, builds, pins, chains, lineage), [])


class ReviewFindingsTest(Fixture):
    """The findings of the review of #1666 at 89c40e374, each a case that passed there."""

    @staticmethod
    def edge(name: str, old: dict, new: dict) -> ri.Inventory:
        """An inventory of no items from `old` to `new` pins."""
        header = {'build': 'Leios', 'from': {k: {'repository': 'r', 'revision': v} for k, v in old.items()},
                  'to': {k: {'repository': 'r', 'revision': v} for k, v in new.items()}, 'start': {}}
        return ri.Inventory(name, ri.Units(header, ()), {}, '')

    def test_a_registry_only_re_pin_is_a_re_pin_and_passes_with_its_edge(self):
        # The registry moves the commit of a release name; ReferenceBuild still names the release.
        baseline = dict(OLD_PINS, node=OLD)
        registry = [{'repository': 'IntersectMBO/cardano-node', 'version': '11.2.1', 'revision': NEW}]
        current = ri.build_pins(SCOPE, 'Leios', dict(OLD_PINS, node='11.2.1'), registry)
        self.assertEqual(current['node'], NEW)
        found = {'Leios': ri.chain('Leios', baseline, current, [])}
        problems = check.check_movement({'Leios': baseline}, found, [])
        self.assertTrue(any('moved since the base' in p for p in problems), problems)
        edge = self.edge('Leios-aaaaaaaa-bbbbbbbb', baseline, current)
        found = {'Leios': ri.chain('Leios', baseline, current, [edge])}
        self.assertEqual((found['Leios'].binding, found['Leios'].orphans), ((edge,), ()))
        self.assertEqual(check.check_movement({'Leios': baseline}, found, []), [])
        # a base whose registry did not resolve the release name yet: its first resolution is no movement
        self.assertEqual(check.check_movement({'Leios': dict(baseline, node='11.2.1')}, found, []), [])

    def test_a_slot_added_later_keeps_the_earlier_re_pins_on_the_chain(self):
        a, b = OLD_PINS, dict(OLD_PINS, node=NEW)
        ab = self.edge('Leios-a-b', a, b)
        # the conway slot joins at the ledger's revision in force, after A->B, which does not record it
        added = dict(b, conway=LEDGER)
        found = ri.chain('Leios', dict(a, conway=LEDGER), added, [ab])
        self.assertEqual((found.binding, found.orphans, found.reached), ((ab,), (), True))
        # its own re-pin then moves it, from the revision it joined at
        moved = dict(added, conway='7' * 40)
        bc = self.edge('Leios-b-c', added, moved)
        found = ri.chain('Leios', dict(a, conway=LEDGER), moved, [ab, bc])
        self.assertEqual((found.binding, found.orphans), ((ab, bc), ()))
        # a re-pin that names the slot at another revision does not lead from that position
        stray = self.edge('Leios-b-d', dict(b, conway='8' * 40), dict(b, conway='9' * 40))
        self.assertEqual(ri.chain('Leios', dict(a, conway=LEDGER), added, [ab, stray]).orphans, (stray,))

    def test_a_rollback_is_refused(self):
        a, b, c = OLD_PINS, dict(OLD_PINS, node=NEW), dict(OLD_PINS, node='6' * 40)
        ab, bc, cb = self.edge('Leios-a-b', a, b), self.edge('Leios-b-c', b, c), self.edge('Leios-c-b', c, b)
        # C in force at the base, A->B and B->C its records; the change moves back to B, with or without C->B
        for inventories in ([ab, bc], [ab, bc, cb]):
            found = {'Leios': ri.chain('Leios', a, b, inventories)}
            problems = check.check_movement({'Leios': c}, found, [ab, bc])
            self.assertTrue(any('rollbacks are not supported yet' in p and check.ROLLBACKS in p for p in problems),
                            problems)
        # back to the baseline itself, which A->B moved away from
        found = {'Leios': ri.chain('Leios', a, a, [ab])}
        self.assertTrue(check.check_movement({'Leios': b}, found, [ab]))

    def test_the_forward_path_and_the_next_unrelated_run_pass(self):
        a, b, c = OLD_PINS, dict(OLD_PINS, node=NEW), dict(OLD_PINS, node='6' * 40)
        ab, bc = self.edge('Leios-a-b', a, b), self.edge('Leios-b-c', b, c)
        # forward: B in force at the base, A->B its record; the change adds B->C and moves to C
        found = {'Leios': ri.chain('Leios', a, c, [ab, bc])}
        self.assertEqual(check.check_movement({'Leios': b}, found, [ab]), [])
        # the next unrelated change: C at the base and in force, both records kept as they were
        texts = {f'{ri.DIRECTORY}/{i.name}.units.jsonl': i.units.text() for i in (ab, bc)}

        class Same:
            def show(self, path):
                return texts.get(path)

        self.assertEqual(check.check_movement({'Leios': c}, found, [ab, bc]), [])
        self.assertEqual(check.check_frozen(Same(), [ab, bc], found, {'Leios-a-b', 'Leios-b-c'}), [])
        self.assertEqual(found['Leios'].orphans, ())

    def test_the_inventory_runs_the_revisions_the_node_pins(self):
        with self.assertRaises(ri.InventoryError):
            ri.generate_units(SCOPE, 'Leios', OLD_PINS, dict(NEW_PINS, consensus=CONSENSUS_OLD), self.sources)
        units = self.units()
        units.header['to']['consensus']['revision'] = CONSENSUS_OLD
        problems = check.check_inventory(self.inventory({}, units), SCOPE, False, True, set())
        self.assertTrue(any('the node pins IntersectMBO/ouroboros-consensus' in p for p in problems), problems)

    def test_a_release_name_is_never_fetched(self):
        with self.assertRaises(ri.InventoryError):
            self.sources.tree('IntersectMBO/cardano-node', '11.2.1', lambda p: True)

    def test_a_pending_inventory_does_not_cover_a_binding_re_pin(self):
        older = '3' * 40
        middle = dict(NEW_PINS)
        scope = json.loads(json.dumps(SCOPE))
        scope['builds']['Leios']['lineage'] = {'consensus': [older]}
        binding = self.inventory({}, self.units())
        pending_units = ri.Units({'build': 'Leios',
                                  'from': {s: {'repository': 'r', 'revision': v} for s, v in middle.items()},
                                  'to': {s: {'repository': 'r', 'revision': '6' * 40} for s in middle},
                                  'start': {'consensus': {'repository': 'IntersectMBO/ouroboros-consensus',
                                                          'revisions': [older, CONSENSUS_NEW]}}}, ())
        pending = ri.Inventory('Leios-later', pending_units, binding.document, binding.text)
        chains = {'Leios': ri.chain('Leios', OLD_PINS, middle, [binding, pending])}
        self.assertEqual((len(chains['Leios'].binding), len(chains['Leios'].pending)), (1, 1))
        lineage = {'IntersectMBO/ouroboros-consensus': {older: ['a.scala']}}
        pins = [{'repository': 'IntersectMBO/ouroboros-consensus', 'revision': older}]
        problems = check.check_cited(scope, {'Leios': middle}, pins, chains, lineage)
        self.assertTrue(any('on its binding path' in p for p in problems), problems)

    def test_a_commit_cited_by_repository_and_not_registered_needs_a_decision(self):
        root = Path(self.temporary.name) / 'tree'
        source = root / 'node' / 'src' / 'main' / 'scala' / 'A.scala'
        source.parent.mkdir(parents=True)
        source.write_text('// the rule entered at ouroboros-consensus d8eb27ce8 (2026-11-03)\n')
        commits = ri.cited_commits(root, SCOPE, [])
        self.assertEqual(commits, {'IntersectMBO/ouroboros-consensus': {'d8eb27ce8': ['node/src/main/scala/A.scala']}})
        chains = {'Leios': ri.chain('Leios', OLD_PINS, OLD_PINS, [])}
        problems = check.check_cited(SCOPE, {'Leios': OLD_PINS}, [], chains, {}, commits)
        self.assertTrue(any('d8eb27ce8' in p for p in problems), problems)
        scope = json.loads(json.dumps(SCOPE))
        scope['repositories']['IntersectMBO/ouroboros-consensus']['citedCommits'] = {'d8eb27ce8': 'the rule\'s commit'}
        self.assertEqual(check.check_cited(scope, {'Leios': OLD_PINS}, [], chains, {}, commits), [])

    def test_a_changed_test_case_is_its_own_item(self):
        consensus = 'IntersectMBO/ouroboros-consensus'
        old = ('''module Test.Capacity where

import qualified Test.Tasty.QuickCheck as TT

tests :: TestTree
tests = testGroup "Capacity" [TT.testProperty "Dijkstra without a quorum" prop_noQuorum, TT.testProperty "Conway" prop_conway]

prop_noQuorum :: Property
prop_noQuorum = capacityOf emptyCommittee === zero

prop_conway :: Property
prop_conway = True

emptyCommittee :: Committee
emptyCommittee = []
''')
        new = old.replace('emptyCommittee = []', 'emptyCommittee = [Seat 1 Nothing]')
        items = ri.compare_file(consensus, 'test/Test/Capacity.hs', old.encode(), new.encode(), True)
        self.assertEqual([(i.key, i.change) for i in items],
                         [('file', 'changed'), ('test Dijkstra without a quorum', 'changed')])
        unresolved = old.replace('TT.testProperty "Conway"', 'TT.testProperty (show era)')
        items = ri.compare_file(consensus, 'test/Test/Capacity.hs', unresolved.encode(),
                                unresolved.replace('= []', '= [x]').encode(), True)
        self.assertEqual([(i.key, i.change) for i in items], [('file', 'changed')])
        golden = ri.compare_file('IntersectMBO/cardano-ledger', 'libs/x/golden/LeiosSeatPV12.cbor', b'\x01', b'\x02', True)
        self.assertEqual([(i.key, i.change) for i in golden], [('file', 'changed')])

    def test_layout_imports_and_their_cpp_are_code(self):
        consensus = 'IntersectMBO/ouroboros-consensus'
        old = ('module M where\n\n#if X\nimport A\n#endif\n\nleave :: IO ()\nleave = do\n  when m $ do\n'
               '    budget\n    floorLeave\n')
        dedented = old.replace('    floorLeave', '  floorLeave')
        items = ri.compare_file(consensus, 'src/M.hs', old.encode(), dedented.encode(), False)
        self.assertEqual([i.key for i in items], ['value leave'])
        items = ri.compare_file(consensus, 'src/M.hs', old.encode(), old.replace('#if X', '#if Y').encode(), False)
        self.assertEqual([i.key for i in items], ['module'])

    def test_a_slot_below_the_bound_another_slot_requires_is_refused(self):
        scope = json.loads(json.dumps(SCOPE))
        scope['repositories']['IntersectMBO/plutus'] = {'watch': ['**/*.hs'], 'tests': [], 'rules': []}
        scope['builds']['Leios']['slots']['plutus'] = {
            'repository': 'IntersectMBO/plutus', 'from': 'scope',
            'floor': {'slot': 'ledger', 'file': 'core.cabal', 'package': 'plutus-ledger-api',
                      'versionFile': 'api.cabal'}}
        rules = TREES[('IntersectMBO/cardano-ledger', LEDGER)]
        self.addCleanup(TREES.__setitem__, ('IntersectMBO/cardano-ledger', LEDGER), rules)
        self.addCleanup(TREES.pop, ('IntersectMBO/plutus', '7' * 40))
        TREES[('IntersectMBO/plutus', '7' * 40)] = {'api.cabal': 'version: 1.71.0.0\n'}
        for cabal in ('  build-depends:\n    plutus-ledger-api >=1.73,\n',
                      # a comment that names an older bound is not the field
                      '  build-depends:\n    -- previously plutus-ledger-api >=1.71\n    plutus-ledger-api >=1.73,\n'):
            TREES[('IntersectMBO/cardano-ledger', LEDGER)] = dict(rules, **{'core.cabal': cabal})
            sources = ri.Sources(Path(self.temporary.name) / cabal.count('--').__str__(), fake_fetch)
            with self.assertRaises(ri.InventoryError) as raised:
                ri.resolve_slots(scope, 'Leios', dict(OLD_PINS, plutus='7' * 40), sources)
            self.assertIn('plutus-ledger-api 1.71.0.0, below the 1.73', str(raised.exception))
        TREES[('IntersectMBO/plutus', '7' * 40)] = {'api.cabal': 'version: 1.73.0.0\n'}
        sources = ri.Sources(Path(self.temporary.name) / 'met', fake_fetch)
        resolved, _ = ri.resolve_slots(scope, 'Leios', dict(OLD_PINS, plutus='7' * 40), sources)
        self.assertEqual(resolved['plutus']['revision'], '7' * 40)

    def test_a_citation_split_over_a_scaladoc_line_is_read(self):
        root = Path(self.temporary.name) / 'tree'
        source = root / 'network' / 'src' / 'main' / 'scala' / 'Policy.scala'
        source.parent.mkdir(parents=True)
        source.write_text('  *   completion: `policyPeerShareFailureRetryTime` of ouroboros-network\n'
                          '  *   `e0c05c8be` (PR #5439, in 2fb69829).\n')
        self.assertEqual(ri.cited_commits(root, SCOPE, []),
                         {'IntersectMBO/ouroboros-network': {'e0c05c8be': ['network/src/main/scala/Policy.scala']}})

    def test_the_repository_s_own_citations_are_decided(self):
        scope = ri.load_scope()
        commits = ri.cited_commits(ri.ROOT, scope, ri.load_registry())
        self.assertIn('e0c05c8be', commits.get('IntersectMBO/ouroboros-network', {}))
        undecided = json.loads(json.dumps(scope))
        del undecided['repositories']['IntersectMBO/ouroboros-network']['citedCommits']['e0c05c8be']
        problems = check.check_cited(undecided, {}, [], {}, {}, commits)
        self.assertTrue(any('e0c05c8be' in p for p in problems), problems)

    def test_an_earlier_list_is_a_record(self):
        class FakeBase:
            def __init__(self, text):
                self.text = text

            def show(self, path):
                return self.text

        earlier = self.inventory()
        later = ri.Inventory('Leios-later', earlier.units, earlier.document, earlier.text)
        found = {'Leios': ri.Chain('Leios', NEW_PINS, (earlier, later), (), (), True)}
        self.assertEqual(check.check_frozen(FakeBase(earlier.units.text()), [earlier], found), [])
        problems = check.check_frozen(FakeBase('an older text\n'), [earlier], found)
        self.assertTrue(any('earlier re-pin' in p for p in problems), problems)
        self.assertEqual(check.check_frozen(FakeBase('an older text\n'), [later], found), [])
        # replaced: the base's binding records A->B and B->C, the change keeps only a new A->C
        problems = check.check_frozen(FakeBase(None), [later], found, {'Leios-a-b', 'Leios-b-c'})
        self.assertEqual(len([p for p in problems if 'was removed' in p]), 2, problems)


def reference_trees() -> Path:
    """The pinned reference trees: SCARAB_REFERENCE_TREES, or `.workspace/reference` of the main checkout."""
    if os.environ.get('SCARAB_REFERENCE_TREES'):
        return Path(os.environ['SCARAB_REFERENCE_TREES'])
    done = subprocess.run(['git', '-C', str(ri.ROOT), 'rev-parse', '--path-format=absolute', '--git-common-dir'],
                          capture_output=True, text=True, check=False)
    common = Path(done.stdout.strip()) if done.returncode == 0 else ri.ROOT / '.git'
    return common.parent / '.workspace' / 'reference'


REFERENCE = reference_trees()


@unittest.skipUnless((REFERENCE / 'IntersectMBO-cardano-ledger-cf400247').is_dir(),
                     'the pinned reference trees are not here (they are not in the repository)')
class PinnedTreeMutationsTest(unittest.TestCase):
    """Seeded mutations on real files of the pinned reference trees, where those trees are at hand (#1664)."""

    def read(self, tree: str, path: str) -> bytes:
        return (REFERENCE / tree / path).read_bytes()

    def test_sub_utxow_spec_changes_are_an_item(self):
        path = 'eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxowSpec.hs'
        items = ri.compare_file('IntersectMBO/cardano-ledger', path, self.read('IntersectMBO-cardano-ledger-9df9f98c', path),
                                self.read('IntersectMBO-cardano-ledger-cf400247', path), True)
        self.assertEqual([(i.key, i.change) for i in items], [('file', 'changed')])

    def test_a_second_case_does_not_hide_a_changed_operator(self):
        path = 'ouroboros-consensus/test/storage-test/Test/Ouroboros/Storage/LedgerDB/OnDisk.hs'
        old = self.read('IntersectMBO-ouroboros-consensus-d91b3557', path).decode()
        new = (old.replace('env ! r = fromJust (lookup r env)', 'env ! r = fromJust (lookup r (reverse env))')
                  .replace('[ testProperty "LedgerSimple" prop_sequential',
                           '[ testProperty "LedgerSimple" prop_sequential\n    , testProperty "Added" prop_sequential'))
        items = ri.compare_file('IntersectMBO/ouroboros-consensus', path, old.encode(), new.encode(), True)
        keys = {i.key for i in items}
        # The operator is reached through an instance, which a case's walk does not follow: the file item keeps the
        # change, beside the added case.
        self.assertIn('file', keys)
        self.assertIn('test Added', keys)

    def test_a_dedent_in_bucket_is_an_item(self):
        path = 'network-mux/src/Network/Mux/Egress/Bucket.hs'
        old = self.read('IntersectMBO-ouroboros-network-7732e7ec', path).decode()
        new = old.replace('        leaveBudget now key waiters\n        floorLeave fkey_m',
                          '        leaveBudget now key waiters\n      floorLeave fkey_m', 1)
        self.assertNotEqual(old, new)
        items = ri.compare_file('IntersectMBO/ouroboros-network', path, old.encode(), new.encode(), False)
        self.assertEqual([i.key for i in items], ['value awaitGrantWith'])


class LaterRepinTest(Fixture):
    def test_a_later_re_pin_does_not_compare_again_from_what_a_binding_inventory_compared_from(self):
        older = '3' * 40
        binding = self.inventory({}, ri.Units({'start': {'consensus': {'repository': 'IntersectMBO/ouroboros-consensus',
                                                                       'revisions': [older, CONSENSUS_OLD]}}}, ()))
        required = {'consensus': [older]}
        self.assertEqual(ri.uncovered_starts(required, (binding,), 'Leios-later'), {})
        self.assertEqual(ri.uncovered_starts(required, (binding,), binding.name), required)
        self.assertEqual(ri.uncovered_starts(required, (), 'Leios-later'), required)


class WatchItemsTest(Fixture):
    def test_the_watch_lists_what_no_rule_decides_past_the_newest_pins(self):
        newest, _ = ri.resolve_slots(SCOPE, 'Leios', OLD_PINS, self.sources)
        heads = {slot: value['revision'] for slot, value in newest.items()}
        heads['consensus'] = CONSENSUS_NEW
        items = ri.watch_items(SCOPE, 'Leios', newest, self.sources, heads)
        self.assertEqual(sorted(i.key for i in items if i.file == 'src/Mempool.hs'),
                         ['value capacity', 'value quorum', 'value removedRule'])
        self.assertFalse([i for i in items if i.file.startswith('tracing/')])


class ChainTest(Fixture):
    def test_binding_pending_and_orphaned_inventories(self):
        inventory = self.inventory()
        at_baseline = ri.chain('Leios', OLD_PINS, OLD_PINS, [inventory])
        self.assertEqual((at_baseline.binding, at_baseline.pending, at_baseline.reached), ((), (inventory,), True))
        moved = ri.chain('Leios', OLD_PINS, NEW_PINS, [inventory])
        self.assertEqual((moved.binding, moved.pending, moved.reached), ((inventory,), (), True))
        elsewhere = dict(NEW_PINS, consensus='9' * 40)
        missing = ri.chain('Leios', OLD_PINS, elsewhere, [inventory])
        self.assertFalse(missing.reached)
        self.assertEqual(missing.orphans, (inventory,))


class CheckTest(Fixture):
    def problems(self, decisions: dict, binding: bool = True) -> list[str]:
        root = Path(self.temporary.name)
        (root / 'node').mkdir(exist_ok=True)
        (root / 'node' / 'Mempool.scala').write_text('')
        return check.check_inventory(self.inventory(decisions), SCOPE, binding, True,
                                     {'MempoolSuite'}, root)

    def test_a_binding_inventory_needs_a_decision_for_each_item_a_rule_does_not_decide(self):
        problems = self.problems({})
        self.assertIn('7 items have no decision and no module rule', problems[0])
        self.assertEqual(self.problems({}, binding=False), [])

    def test_a_complete_inventory_passes(self):
        consensus = 'IntersectMBO/ouroboros-consensus'
        issue = 'https://github.com/KD5UJC-XYZ/scarab/issues/1573'
        decisions = {
            'IntersectMBO/cardano-node:cabal.project:file':
                {'decision': 'not-applicable', 'reason': 'tooling', 'why': 'the build of the node'},
            f'{consensus}:cddl/notify.cddl:file': {'decision': 'gap', 'issue': issue},
            f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'gap', 'issue': issue, 'note': 'the quorum rule'},
            f'{consensus}:src/Mempool.hs:value removedRule':
                {'decision': 'not-applicable', 'reason': 'not-run', 'why': 'no build runs it'},
            f'{consensus}:src/Mempool.hs:value capacity':
                {'decision': 'mirrored', 'scarab': ['node/Mempool.scala#capacity'], 'tests': ['MempoolSuite']},
            f'{consensus}:test/Test/Mempool.hs:test no quorum, no capacity':
                {'decision': 'covered', 'tests': ['MempoolSuite']},
            f'{consensus}:test/Test/Mempool.hs:file':
                {'decision': 'not-applicable', 'reason': 'test-only', 'why': 'a helper of the tests'},
        }
        self.assertEqual(self.problems(decisions), [])

    def test_decisions_without_their_fields_or_on_unknown_items_are_refused(self):
        consensus = 'IntersectMBO/ouroboros-consensus'
        cases = [
            ({f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'mirrored', 'scarab': ['node/Mempool.scala']}},
             'a mirrored decision has'),
            ({f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'gap', 'issue': 'https://example.org/1'}},
             '`issue` is a link'),
            ({f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'not-applicable', 'reason': 'boring',
                                                           'why': 'x'}}, '`reason` is one of'),
            ({f'{consensus}:src/Mempool.hs': {'decision': 'gap',
                                              'issue': 'https://github.com/KD5UJC-XYZ/scarab/issues/1'}},
             'which the list does not hold'),
            ({f'{consensus}:test/Test/Mempool.hs:test no quorum, no capacity':
              {'decision': 'mirrored', 'scarab': ['node/Mempool.scala'], 'tests': ['MempoolSuite']}},
             'decides a definitions'),
            ({f'{consensus}:src/Gone.hs:value x': {'decision': 'gap',
                                                   'issue': 'https://github.com/KD5UJC-XYZ/scarab/issues/1'}},
             'which the list does not hold'),
            ({f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'mirrored', 'scarab': ['node/Missing.scala'],
                                                           'tests': ['NoSuchSuite']}}, 'no Scarab file'),
        ]
        for decisions, expected in cases:
            with self.subTest(expected=expected):
                self.assertTrue(any(expected in p for p in self.problems(decisions)), self.problems(decisions))

    def test_a_list_edited_by_hand_is_refused(self):
        units = self.units()
        edited = ri.Units(units.header, units.items[1:])
        problems = check.check_inventory(self.inventory({}, edited), SCOPE, False, True, set())
        self.assertTrue(any('regenerate it, never edit it' in p for p in problems))

    def test_a_dependency_neither_watched_nor_unwatched_is_refused(self):
        scope = json.loads(json.dumps(SCOPE))
        scope['builds']['Leios']['unwatched'] = {}
        problems = check.check_inventory(self.inventory(), scope, False, True, set())
        self.assertTrue(any('IntersectMBO/cardano-api' in p for p in problems))

    def test_the_scope_form(self):
        pins = [{'repository': 'IntersectMBO/cardano-node', 'revision': OLD},
                {'repository': 'IntersectMBO/cardano-ledger', 'revision': LEDGER},
                {'repository': 'IntersectMBO/ouroboros-consensus', 'revision': CONSENSUS_OLD}]
        builds = {'Leios': OLD_PINS}
        self.assertEqual(check.check_scope(SCOPE, builds, pins), [])
        self.assertTrue(check.check_scope(SCOPE, dict(builds, Release11_1=OLD_PINS), pins))
        self.assertTrue(check.check_scope(SCOPE, builds, pins[:2]))
        bad = json.loads(json.dumps(SCOPE))
        bad['repositories']['IntersectMBO/ouroboros-consensus']['rules'][0]['reason'] = 'convenient'
        self.assertTrue(check.check_scope(bad, builds, pins))

    def test_the_checked_in_inventories_pass(self):
        self.assertEqual(check.main([]), 0)


class WriteTest(Fixture):
    def test_regenerating_keeps_the_decisions_of_items_still_listed_and_drops_the_others(self):
        directory = Path(self.temporary.name) / 'inventory'
        units = self.units()
        consensus = 'IntersectMBO/ouroboros-consensus'
        issue = 'https://github.com/KD5UJC-XYZ/scarab/issues/1573'
        self.assertEqual(ri.write_inventory(directory, 'Leios-x-y', units), (0, 0, []))
        document = json.loads((directory / 'Leios-x-y.json').read_text())
        document['decisions'] = {f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'gap', 'issue': issue},
                                 f'{consensus}:src/Gone.hs:value g': {'decision': 'gap', 'issue': issue}}
        (directory / 'Leios-x-y.json').write_text(ri.decisions_text(document))
        self.assertEqual(ri.write_inventory(directory, 'Leios-x-y', units),
                         (1, 0, [f'{consensus}:src/Gone.hs:value g']))
        written = ri.load_inventory_files(directory / 'Leios-x-y.json')
        self.assertEqual(list(written.document['decisions']), [f'{consensus}:src/Mempool.hs:value quorum'])
        self.assertEqual(written.text, ri.decisions_text(written.document))

    def test_carry_copies_only_the_decisions_of_items_whose_new_code_is_the_same(self):
        directory = Path(self.temporary.name) / 'inventory'
        consensus = 'IntersectMBO/ouroboros-consensus'
        issue = 'https://github.com/KD5UJC-XYZ/scarab/issues/1573'
        ri.write_inventory(directory, 'Leios-a-b', self.units())
        document = json.loads((directory / 'Leios-a-b.json').read_text())
        document['decisions'] = {f'{consensus}:src/Mempool.hs:value quorum': {'decision': 'gap', 'issue': issue},
                                 f'{consensus}:src/Mempool.hs:value capacity': {'decision': 'gap', 'issue': issue}}
        (directory / 'Leios-a-b.json').write_text(ri.decisions_text(document))
        previous = ri.load_inventory_files(directory / 'Leios-a-b.json')
        recut, node = 'f' * 40, '5' * 40
        TREES[('IntersectMBO/ouroboros-consensus', recut)] = dict(
            TREES[('IntersectMBO/ouroboros-consensus', CONSENSUS_NEW)],
            **{'src/Mempool.hs': MEMPOOL_NEW.replace('else 0', 'else 1')})
        TREES[('IntersectMBO/cardano-node', node)] = {
            'cabal.project': PROJECT.format(network=NETWORK_NEW, api='f' * 40, consensus=recut)}
        self.addCleanup(TREES.pop, ('IntersectMBO/ouroboros-consensus', recut))
        self.addCleanup(TREES.pop, ('IntersectMBO/cardano-node', node))
        units = ri.generate_units(SCOPE, 'Leios', OLD_PINS, dict(NEW_PINS, node=node, consensus=recut), self.sources)
        self.assertEqual(ri.write_inventory(directory, 'Leios-a-c', units, previous), (0, 1, []))
        carried = ri.load_inventory_files(directory / 'Leios-a-c.json')
        self.assertEqual(list(carried.document['decisions']), [f'{consensus}:src/Mempool.hs:value quorum'])


class WholeDiffReviewTest(Fixture):
    """The findings of the review of #1666's whole diff at 5d899202a, each a case that passed there."""
    consensus = 'IntersectMBO/ouroboros-consensus'
    issue = 'https://github.com/KD5UJC-XYZ/scarab/issues/1573'

    def test_an_added_or_removed_test_module_is_an_item_of_its_whole_text_besides_its_cases(self):
        spec = 'module Spec where\nspec :: Spec\nspec = do\n  Rewards.spec\n'
        disabled = spec.replace('Rewards.spec', 'pure ()')
        for old, new, change in ((None, spec, 'added'), (spec, None, 'removed')):
            items = ri.compare_file(self.consensus, 'test/Spec.hs', old and spec.encode(), new and spec.encode(), True)
            self.assertEqual([(i.id, i.change) for i in items], [(f'{self.consensus}:test/Spec.hs:file', change)])
        # a module that registers cases keeps them as items of their own, added or removed
        for old, new, change in ((None, TEST_NEW, 'added'), (TEST_NEW, None, 'removed')):
            items = ri.compare_file(self.consensus, 'test/Test/Mempool.hs', old and old.encode(), new and new.encode(),
                                    True)
            self.assertEqual([(i.id.split(':', 2)[2], i.change) for i in items],
                             [('file', change), ('test capacity', change), ('test no quorum, no capacity', change)])
        # the spec's call disabled: the added module's one item has another digest, so no decision carries over
        enabled = ri.compare_file(self.consensus, 'test/Spec.hs', None, spec.encode(), True)
        emptied = ri.compare_file(self.consensus, 'test/Spec.hs', None, disabled.encode(), True)
        self.assertNotEqual(enabled[0].after, emptied[0].after)

    def test_a_re_cut_keeps_a_decision_only_for_an_item_whose_code_is_the_same(self):
        directory = Path(self.temporary.name) / 'inventory'
        ri.write_inventory(directory, 'Leios-x-y', self.units())
        document = json.loads((directory / 'Leios-x-y.json').read_text())
        quorum, capacity = (f'{self.consensus}:src/Mempool.hs:value {v}' for v in ('quorum', 'capacity'))
        document['decisions'] = {k: {'decision': 'gap', 'issue': self.issue} for k in (quorum, capacity)}
        (directory / 'Leios-x-y.json').write_text(ri.decisions_text(document))
        recut, node = 'f' * 40, '5' * 40
        TREES[(self.consensus, recut)] = dict(TREES[(self.consensus, CONSENSUS_NEW)],
                                              **{'src/Mempool.hs': MEMPOOL_NEW.replace('else 0', 'else 1')})
        TREES[('IntersectMBO/cardano-node', node)] = {
            'cabal.project': PROJECT.format(network=NETWORK_NEW, api='f' * 40, consensus=recut)}
        self.addCleanup(TREES.pop, (self.consensus, recut))
        self.addCleanup(TREES.pop, ('IntersectMBO/cardano-node', node))
        units = ri.generate_units(SCOPE, 'Leios', OLD_PINS, dict(NEW_PINS, node=node, consensus=recut), self.sources)
        self.assertEqual(ri.write_inventory(directory, 'Leios-x-y', units), (1, 0, [capacity]))
        written = ri.load_inventory_files(directory / 'Leios-x-y.json')
        self.assertEqual(list(written.document['decisions']), [quorum])

    def test_an_interrupted_write_leaves_no_stale_decision_to_keep(self):
        directory = Path(self.temporary.name) / 'inventory'
        ri.write_inventory(directory, 'Leios-x-y', self.units())
        document = json.loads((directory / 'Leios-x-y.json').read_text())
        capacity = f'{self.consensus}:src/Mempool.hs:value capacity'
        document['decisions'] = {capacity: {'decision': 'gap', 'issue': self.issue}}
        (directory / 'Leios-x-y.json').write_text(ri.decisions_text(document))
        units = self.units()
        changed = ri.Units(units.header, tuple(
            ri.Item(i.id, i.list, i.change, i.before, '0' * 16, i.line) if i.id == capacity else i for i in units.items))

        class Interrupted(ri.Units):
            def text(self):
                raise KeyboardInterrupt

        with self.assertRaises(KeyboardInterrupt):
            ri.write_inventory(directory, 'Leios-x-y', Interrupted(changed.header, changed.items))
        self.assertEqual(json.loads((directory / 'Leios-x-y.json').read_text())['decisions'], {})

    def test_an_interrupted_carry_leaves_no_carried_decision_on_the_old_list(self):
        directory = Path(self.temporary.name) / 'inventory'
        units = self.units()
        ri.write_inventory(directory, 'Leios-a-b', units)
        quorum = f'{self.consensus}:src/Mempool.hs:value quorum'
        document = json.loads((directory / 'Leios-a-b.json').read_text())
        document['decisions'] = {quorum: {'decision': 'gap', 'issue': self.issue}}
        (directory / 'Leios-a-b.json').write_text(ri.decisions_text(document))
        carry = ri.load_inventory_files(directory / 'Leios-a-b.json')
        old = ri.Units(units.header, tuple(
            ri.Item(i.id, i.list, i.change, i.before, '0' * 16, i.line) if i.id == quorum else i for i in units.items))
        ri.write_inventory(directory, 'Leios-a-c', old)

        class Interrupted(ri.Units):
            def text(self):
                raise KeyboardInterrupt

        with self.assertRaises(KeyboardInterrupt):
            ri.write_inventory(directory, 'Leios-a-c', Interrupted(units.header, units.items), carry)
        self.assertEqual(json.loads((directory / 'Leios-a-c.json').read_text())['decisions'], {})
        self.assertEqual(ri.write_inventory(directory, 'Leios-a-c', units, carry), (0, 1, []))

    def test_a_carry_whose_last_write_fails_keeps_the_saved_decisions(self):
        directory = Path(self.temporary.name) / 'inventory'
        units = self.units()
        quorum, capacity = (f'{self.consensus}:src/Mempool.hs:value {v}' for v in ('quorum', 'capacity'))
        ri.write_inventory(directory, 'Leios-a-b', units)
        document = json.loads((directory / 'Leios-a-b.json').read_text())
        document['decisions'] = {quorum: {'decision': 'gap', 'issue': self.issue}}
        (directory / 'Leios-a-b.json').write_text(ri.decisions_text(document))
        carry = ri.load_inventory_files(directory / 'Leios-a-b.json')
        ri.write_inventory(directory, 'Leios-a-c', units)
        document['decisions'] = {capacity: {'decision': 'gap', 'issue': self.issue}}
        (directory / 'Leios-a-c.json').write_text(ri.decisions_text(document))
        os.chmod(directory / 'Leios-a-c.json', 0o664)
        replace, calls = os.replace, []

        def third_fails(source, target):
            calls.append(target)
            if len(calls) == 3:
                raise OSError('no space left on device')
            replace(source, target)

        with mock.patch.object(ri.os, 'replace', side_effect=third_fails):
            with self.assertRaises(OSError):
                ri.write_inventory(directory, 'Leios-a-c', units, carry)
        self.assertEqual(json.loads((directory / 'Leios-a-c.json').read_text())['decisions'],
                         {capacity: {'decision': 'gap', 'issue': self.issue}})
        self.assertEqual(sorted(p.name for p in directory.iterdir()),
                         ['Leios-a-b.json', 'Leios-a-b.units.jsonl', 'Leios-a-c.json', 'Leios-a-c.units.jsonl'])
        self.assertEqual(ri.write_inventory(directory, 'Leios-a-c', units, carry), (1, 1, []))
        self.assertEqual(sorted(json.loads((directory / 'Leios-a-c.json').read_text())['decisions']),
                         [capacity, quorum])
        self.assertEqual((directory / 'Leios-a-c.json').stat().st_mode & 0o777, 0o664)

    def test_a_slot_newly_watched_does_not_block_regeneration(self):
        directory = Path(self.temporary.name) / 'inventory'
        units = self.units()
        ri.write_inventory(directory, 'Leios-x-y', units)
        wider = ri.Units(dict(units.header, **{'from': dict(units.header['from'], api={
            'repository': 'IntersectMBO/cardano-api', 'revision': 'f' * 40})}), units.items)
        self.assertEqual(ri.write_inventory(directory, 'Leios-x-y', wider), (0, 0, []))

    def test_a_re_pin_from_other_pins_never_replaces_an_inventory(self):
        directory = Path(self.temporary.name) / 'inventory'
        units = self.units()
        ri.write_inventory(directory, 'Leios-x-y', units)
        before = (directory / 'Leios-x-y.units.jsonl').read_text()
        other = ri.Units(dict(units.header, **{'from': dict(units.header['from'], consensus={
            'repository': self.consensus, 'revision': '9' * 40})}), units.items)
        with self.assertRaisesRegex(ri.InventoryError, 'holds the re-pin from other pins'):
            ri.write_inventory(directory, 'Leios-x-y', other)
        self.assertEqual((directory / 'Leios-x-y.units.jsonl').read_text(), before)

    def test_dependency_only_re_pins_have_names_of_their_own(self):
        p1, p2, p3 = OLD_PINS, dict(OLD_PINS, consensus=CONSENSUS_NEW), dict(OLD_PINS, consensus='9' * 40)
        first, second = ri.inventory_name('Leios', p1, p2), ri.inventory_name('Leios', p2, p3)
        self.assertNotEqual(first, second)
        self.assertTrue(first.startswith('Leios-aaaaaaaa-aaaaaaaa-') and second.startswith('Leios-aaaaaaaa-aaaaaaaa-'))
        self.assertEqual(ri.inventory_name('Leios', OLD_PINS, NEW_PINS), 'Leios-aaaaaaaa-bbbbbbbb')

    def test_a_build_renamed_under_its_public_name_is_refused(self):
        case = 'case {} extends ReferenceBuild("11.1", ReferenceBuild.Stability.Stable, ' \
               'ReferenceBuild.Pins("{}", "{}", "{}", "{}"))\n'
        leios = 'case Leios extends ReferenceBuild("leios", ReferenceBuild.Stability.Experimental, ' \
                f'ReferenceBuild.Pins("{OLD}", "{LEDGER}", "{LEDGER}", "{CONSENSUS_OLD}"))\n'
        base = case.format('Release11_1', OLD, LEDGER, LEDGER, CONSENSUS_OLD) + leios
        renamed = case.format('Release_11_1', NEW, LEDGER, LEDGER, CONSENSUS_OLD) + leios
        problems = check.check_renamed(base, renamed)
        self.assertEqual(len(problems), 1)
        self.assertIn('was ReferenceBuild.Release11_1 at the base', problems[0])
        self.assertEqual(check.check_renamed(base, base), [])
        self.assertEqual(check.check_renamed(base, leios), [])
        # the old case kept under another public name while a new case takes its name
        kept = case.format('Release11_1', OLD, LEDGER, LEDGER, CONSENSUS_OLD).replace('"11.1"', '"11.1.3"')
        moved = kept + case.format('Release_11_1', NEW, LEDGER, LEDGER, CONSENSUS_OLD) + leios
        problems = check.check_renamed(base, moved)
        self.assertEqual(len(problems), 1)
        self.assertIn('ReferenceBuild.Release_11_1: build "11.1" was ReferenceBuild.Release11_1', problems[0])
        self.assertEqual(check.check_renamed(None, renamed), [])

    def test_a_pending_inventory_s_evidence_is_checked(self):
        root = Path(self.temporary.name)
        (root / 'node').mkdir(exist_ok=True)
        (root / 'node' / 'Mempool.scala').write_text('')
        quorum = f'{self.consensus}:src/Mempool.hs:value quorum'
        decisions = {quorum: {'decision': 'mirrored', 'scarab': ['node/Mempool.scala', 'node/Gone.scala'],
                              'tests': ['NoSuchSuite']}}
        problems = check.check_inventory(self.inventory(decisions), SCOPE, False, True, {'MempoolSuite'}, root)
        self.assertTrue(any('no test source defines NoSuchSuite' in p for p in problems), problems)
        self.assertTrue(any('no Scarab file node/Gone.scala' in p for p in problems), problems)

    def test_a_rule_s_except_globs_leave_their_files_to_decisions(self):
        scope = json.loads(json.dumps(SCOPE))
        rule = scope['repositories'][self.consensus]['rules'][0]
        trace = next(i for i in self.units().items if i.id.startswith(f'{self.consensus}:tracing/Trace.hs:'))
        self.assertIs(ri.ruled(scope, trace), rule)
        rule['except'] = ['tracing/Trace.hs']
        self.assertIsNone(ri.ruled(scope, trace))
        pins = [{'repository': 'IntersectMBO/cardano-node', 'revision': OLD},
                {'repository': 'IntersectMBO/cardano-ledger', 'revision': LEDGER},
                {'repository': self.consensus, 'revision': CONSENSUS_OLD}]
        self.assertEqual(check.check_scope(scope, {'Leios': OLD_PINS}, pins), [])
        for bad in ([], 'tracing/Trace.hs', [1]):
            rule['except'] = bad
            self.assertTrue(check.check_scope(scope, {'Leios': OLD_PINS}, pins), bad)


class BaselineTest(unittest.TestCase):
    def test_a_baseline_never_moves(self):
        moved = json.loads(json.dumps(SCOPE))
        moved['builds']['Leios']['baseline'] = NEW_PINS
        self.assertEqual(check.check_baselines(SCOPE, SCOPE), [])
        self.assertEqual(len(check.check_baselines(moved, SCOPE)), 1)
        self.assertEqual(check.check_baselines(moved, {'builds': {}}), [])

    def test_a_slot_added_to_a_build_joins_its_baseline_and_the_others_stay(self):
        grown = json.loads(json.dumps(SCOPE))
        grown['builds']['Leios']['baseline'] = {**SCOPE['builds']['Leios']['baseline'], 'added': 'a' * 40}
        self.assertEqual(check.check_baselines(grown, SCOPE), [])
        dropped = json.loads(json.dumps(SCOPE))
        slot = sorted(SCOPE['builds']['Leios']['baseline'])[0]
        del dropped['builds']['Leios']['baseline'][slot]
        self.assertEqual(len(check.check_baselines(dropped, SCOPE)), 1, "a slot of the baseline is never dropped")

    def test_a_slot_split_from_another_starts_at_that_slots_revision_in_force(self):
        in_force = {'Leios': {**OLD_PINS, 'ledger': 'b' * 40}}

        def split(revision):
            scope = json.loads(json.dumps(SCOPE))
            leios = scope['builds']['Leios']
            leios['slots']['ledger']['excludePaths'] = ['libs/binary/**', 'eras/conway/**']
            leios['slots']['conway'] = {'repository': 'IntersectMBO/cardano-ledger', 'from': 'scope',
                                        'paths': ['eras/conway/**']}
            leios['baseline']['conway'] = revision
            return scope

        # the paths the ledger slot watched at the base: from the ledger's revision in force there
        self.assertEqual(check.check_baselines(split('b' * 40), SCOPE, in_force), [])
        # from any other, the re-pin of those paths would have no inventory
        problems = check.check_baselines(split('c' * 40), SCOPE, in_force)
        self.assertEqual(len(problems), 1)
        self.assertIn('takes over paths slot ledger', problems[0])
        # a slot of a repository the build did not watch has no revision to check against
        fresh = json.loads(json.dumps(SCOPE))
        fresh['repositories']['IntersectMBO/cardano-base'] = {'watch': ['**/*.hs'], 'tests': [], 'rules': []}
        fresh['builds']['Leios']['slots']['base'] = {'repository': 'IntersectMBO/cardano-base', 'from': 'scope'}
        fresh['builds']['Leios']['baseline']['base'] = 'd' * 40
        self.assertEqual(check.check_baselines(fresh, SCOPE, in_force), [])


class WatchTest(unittest.TestCase):
    def test_one_issue_created_then_updated_reopened_and_closed(self):
        calls = []
        issues = []

        def run(arguments, text=None):
            calls.append((arguments[:2], text))
            if arguments[0] == 'api':
                return json.dumps([issues])
            return 'https://github.com/KD5UJC-XYZ/scarab/issues/9\n'

        body = ri.WATCH_MARKER + '\nitems\n'
        self.assertEqual(ri.apply_watch(SCOPE, body, 0, run), 'nothing unclassified, and no watch issue: none created')
        self.assertTrue(ri.apply_watch(SCOPE, body, 2, run).startswith('created'))
        issues.append({'number': 9, 'title': ri.WATCH_TITLE, 'body': body, 'state': 'closed'})
        self.assertEqual(ri.apply_watch(SCOPE, body, 2, run), 'reopened and updated #9')
        issues[0]['state'] = 'open'
        self.assertEqual(ri.apply_watch(SCOPE, body.replace('items', 'none'), 0, run), 'updated and closed #9')
        edits = [c for c in calls if c[0] == ['issue', 'edit']]
        self.assertEqual(len(edits), 1)

    def test_the_report_stays_under_the_issue_limit(self):
        items = [ri.Item(f'IntersectMBO/ouroboros-consensus:src/F{n}.hs:value v{k}', 'definitions', 'added', None,
                         'f' * 16, 1) for n in range(400) for k in range(30)]
        slots = [{'slot': 'consensus', 'repository': 'IntersectMBO/ouroboros-consensus', 'from': OLD,
                  'branch': 'leios-main', 'head': NEW, 'count': len(items)}]
        report = ri.watch_report([{'build': 'Leios', 'items': items, 'slots': slots}])
        self.assertLess(len(report), 65536)
        self.assertIn("artifact holds all of them", report)


if __name__ == '__main__':
    unittest.main()
