# SPDX-License-Identifier: Apache-2.0
"""Guard the genesis-fields corpus: the generated cases, the base files and the verdicts' shape (#497)."""
import hashlib
from contextlib import nullcontext
import importlib.util
import json
from decimal import Decimal
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'scripts/oracle/genesis-fields'
SPEC = importlib.util.spec_from_file_location('genesis_fields_run', HERE / 'run.py')
RUN = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUN)


def generated_as_recorded(inputs):
    return json.loads(RUN.json_text(RUN.generate(inputs)), parse_float=Decimal)


class GenesisFieldsOracleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rows = RUN.recorded()
        cls.inputs = RUN.GenesisInputs()

    def test_the_fixture_holds_the_generated_cases(self):
        self.assertEqual([RUN.strip(r) for r in self.rows], generated_as_recorded(self.inputs))

    def test_copied_numeric_field_in_a_mutation_matches_its_recorded_value(self):
        delegates = self.inputs.load(RUN.MUTATED, 'shelley')['genDelegs']
        delegate = next(iter(delegates.values()))
        with patch.dict(delegate, annotation=RUN.NumberToken('1.0000000000000001')):
            cases = generated_as_recorded(self.inputs)
        copied = next(c for c in cases if c['name'] == 'shelley/preview/shortKey:genDelegs')
        self.assertEqual(copied['value']['00']['annotation'], Decimal('1.0000000000000001'))

    def test_the_base_files_are_the_recorded_ones(self):
        self.assertEqual(json.loads(RUN.PROVENANCE.read_text())['bases'], self.inputs.hashes)

    def test_every_whole_file_is_accepted(self):
        whole = [r for r in self.rows if r['op'] == 'none']
        self.assertEqual(len(whole), len(self.inputs.paths))
        self.assertTrue(all(r['reference']['accepted'] for r in whole))

    def test_every_top_level_field_of_the_mutated_files_is_removed_once(self):
        for era in RUN.ERAS:
            removed = {tuple(r['path']) for r in self.rows
                       if r['op'] == 'remove' and r['base'] == self.inputs.paths[RUN.MUTATED, era]}
            self.assertTrue({(k,) for k in self.inputs.load(RUN.MUTATED, era)} <= removed, era)

    def test_only_the_optional_fields_may_be_removed(self):
        accepted = {(r['kind'], tuple(r['path'])) for r in self.rows
                    if r['op'] == 'remove' and r['reference']['accepted']}
        self.assertEqual(accepted, {
            ('shelleyGenesis', ('protocolParams', 'minUTxOValue')),
            ('shelleyGenesis', ('protocolParams', 'minPoolCost')),
            ('shelleyGenesis', ('staking',)),
            ('shelleyGenesis', ('extraConfig',)),
            ('alonzoGenesis', ('extraConfig',)),
            ('conwayGenesis', ('extraConfig',)),
            ('conwayGenesis', ('constitution', 'script')),
        })

    def test_offline_check_rejects_changed_shelley_revision_and_program_digest(self):
        for field in ('ledger', 'programSha256'):
            with self.subTest(field=field):
                metadata = json.loads(RUN.PROVENANCE.read_text())
                if field == 'ledger':
                    metadata[field]['packages']['cardano-ledger-shelley']['revision'] = 'f649f975'
                else:
                    metadata[field] = '0' * 64
                with self.assertRaisesRegex(ValueError, field):
                    RUN.verify_recorded(metadata, len(self.rows), self.inputs)

    def test_only_linked_libraries_with_the_pinned_archive_and_version_qualify(self):
        rows = [{'id': name + '-unit', 'pkg-name': name, 'pkg-version': version,
                 'pkg-src-sha256': digest, 'component-name': 'lib'}
                for name, (version, _, digest) in RUN.PACKAGES.items()]
        interface = 'direct package dependencies: ' + '\n    '.join(row['id'] for row in rows) + '\nnext field:'
        RUN.verify_packages(interface, {'install-plan': rows})
        for field, wrong in [('id', 'other-unit'), ('pkg-version', '0.0'), ('pkg-src-sha256', '0' * 64)]:
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, rows[0]['pkg-name']):
                RUN.verify_packages(interface, {'install-plan': [dict(rows[0], **{field: wrong}), *rows[1:]]})

    def test_a_stale_image_fails_before_recording(self):
        image = 'sha256:' + '2' * 64
        with (
            patch('sys.argv', ['run.py', '--record']),
            patch.object(RUN, 'generate', return_value=[]),
            patch.object(RUN.subprocess, 'check_output', side_effect=[image, b'stale program']) as docker,
            patch.object(RUN, 'run_image') as run,
            self.assertRaisesRegex(ValueError, 'Main.hs'),
        ):
            RUN.main()
        self.assertEqual(docker.call_count, 2)
        self.assertIn(image, docker.call_args.args[0])
        run.assert_not_called()

    def test_compiled_interface_for_a_stale_program_cannot_produce_verdicts(self):
        source = (ROOT / RUN.PROGRAM).read_bytes()
        units = ' '.join(RUN.PACKAGES)
        interface = f'  src_hash: {"0" * 32}\ndirect package dependencies: {units}'.encode()
        plan = {'install-plan': [{'id': name, 'pkg-name': name, 'pkg-version': version,
                                  'component-name': 'lib', 'pkg-src-sha256': digest}
                                 for name, (version, _, digest) in RUN.PACKAGES.items()]}
        with (
            patch.object(RUN.subprocess, 'check_output', side_effect=['sha256:' + '2' * 64, source,
                                                                      json.dumps(plan), interface]),
            patch('sys.argv', ['run.py', '--record']),
            patch.object(RUN, 'run_image') as run,
            self.assertRaisesRegex(ValueError, 'compiled Main.hi'),
        ):
            RUN.main()
        run.assert_not_called()

    def test_recording_runs_and_reports_the_same_resolved_image(self):
        image = 'sha256:' + '1' * 64
        cases = [RUN.strip(self.rows[0])]
        digest = RUN.sha256(RUN.PROGRAM)
        metadata = RUN.provenance(image, len(cases), 'local:original-tag', digest, self.inputs)
        rows = [{'id': name, 'pkg-name': name, 'pkg-version': version,
                 'pkg-src-sha256': digest, 'component-name': 'lib'}
                for name, (version, _, digest) in RUN.PACKAGES.items()]
        source = (ROOT / RUN.PROGRAM).read_bytes()
        fingerprint = hashlib.md5(source, usedforsecurity=False).hexdigest()
        interface = f'  src_hash: {fingerprint}\ndirect package dependencies: ' + ' '.join(RUN.PACKAGES)
        outputs = [image, source, json.dumps({'install-plan': rows}), interface.encode(),
                   RUN.json_text([self.rows[0]])]
        with tempfile.TemporaryDirectory() as scratch:
            dest = Path(scratch)
            with (
                patch.object(RUN, 'FIXTURE', dest),
                patch.object(RUN, 'CASES_FILE', dest / 'cases.jsonl'),
                patch.object(RUN, 'PROVENANCE', dest / 'provenance.json'),
                patch.object(RUN, 'generate', return_value=cases),
                # A second checkout read during recording would see a different program.
                patch.object(RUN, 'sha256', side_effect=[digest, '0' * 64]),
                patch('sys.argv', ['run.py', '--record', '--image', 'local:original-tag']),
                patch.object(RUN.subprocess, 'check_output', side_effect=outputs) as docker,
            ):
                self.assertEqual(RUN.main(), 0)
                self.assertEqual(json.loads(RUN.PROVENANCE.read_text()), metadata)
            inspect, *runs = (call.args[0] for call in docker.call_args_list)
            self.assertIn('local:original-tag', inspect)
            verdict = runs[-1]
            compile_command = runs[-2]
            self.assertIn('-fforce-recomp', compile_command[-1])
            self.assertIn('-o /build/genesis-fields', compile_command[-1])
            self.assertIn('ghc --show-iface /build/Main.hi', compile_command[-1])
            mount = compile_command[compile_command.index('-v') + 1]
            self.assertIn(mount + ':ro', verdict)
            self.assertEqual(verdict[verdict.index('--entrypoint') + 1], '/build/genesis-fields')
            for command in runs:
                self.assertIn(image, command)
                self.assertNotIn('local:original-tag', command)

    def test_snapshot_rejects_colliding_input_labels(self):
        first = RUN.bases()[0]
        with patch.object(RUN, 'bases', return_value=[first, first]), self.assertRaisesRegex(ValueError, 'duplicate'):
            RUN.GenesisInputs()

    def test_generation_and_execution_use_the_captured_inventory_and_documents(self):
        selected = self.inputs.paths[RUN.MUTATED, 'shelley']
        with tempfile.TemporaryDirectory() as scratch:
            # Add staking to the captured file, then remove it from disk before case generation.
            root = Path(scratch)
            base = root / selected
            base.parent.mkdir(parents=True)
            original = self.inputs.documents[selected]
            changed = dict(original, staking={})
            base.write_text(RUN.json_text(changed))
            read_bytes = Path.read_bytes
            with patch.object(Path, 'read_bytes', lambda p: read_bytes(base if p == ROOT / selected else p)):
                inputs = RUN.GenesisInputs()
            base.write_text(RUN.json_text(original))
            with patch.object(RUN, 'bases', side_effect=AssertionError('inventory reread')), \
                 patch.object(Path, 'read_bytes', side_effect=AssertionError('base reread')):
                cases = RUN.generate(inputs)
                self.assertEqual(len(cases), len(self.rows) + 2)
                whole = next(c for c in cases if c['base'] == selected and c['op'] == 'none')
                self.assertEqual(RUN.oracle_input(whole, inputs.documents)['input'], changed)
                self.assertEqual(inputs.hashes[selected], hashlib.sha256(RUN.json_text(changed).encode()).hexdigest())

    def test_whole_and_mutated_inputs_and_verdicts_preserve_precise_numbers(self):
        base = self.inputs.paths[RUN.MUTATED, 'shelley']
        token = '3.0000000000000001'
        source = ('{"updateQuorum": ' + token + ', "examples": ["3.0000000000000001", -0, 1e+02], "field": 1}').encode()
        with patch.object(RUN, 'bases', return_value=[(RUN.MUTATED, 'shelley', base)]), \
             patch.object(Path, 'read_bytes', return_value=source):
            inputs = RUN.GenesisInputs()
        whole = inputs.case('shelley', RUN.MUTATED, 'none', [])
        removed = inputs.case('shelley', RUN.MUTATED, 'remove', ['field'])
        self.assertEqual(inputs.hashes[base], hashlib.sha256(source).hexdigest())
        ratio = '0.20000000000000001'

        def oracle(command):
            mount = command[command.index('-v') + 1].removesuffix(':/in:ro')
            payload = (Path(mount) / 'in.json').read_text()
            self.assertEqual(payload.count('"updateQuorum": ' + token), 2)
            self.assertEqual(payload.count('["' + token + '", -0, 1e+02]'), 2)
            docs = json.loads(payload, parse_float=Decimal)
            self.assertIn('field', docs[0]['input'])
            self.assertNotIn('field', docs[1]['input'])
            self.assertEqual(docs[1]['input']['updateQuorum'], Decimal(token))
            return RUN.json_text([dict(c, reference={'accepted': True, 'result': {'monetaryExpansion': Decimal(ratio)}})
                                  for c in (whole, removed)]).encode()

        with patch.object(RUN.subprocess, 'check_output', side_effect=oracle):
            rows = RUN.run_image([whole, removed], 'image', inputs, '/unused')
        with tempfile.TemporaryDirectory() as scratch:
            path = Path(scratch) / 'cases.jsonl'
            path.write_text(''.join(RUN.json_text(r, sort_keys=True) + '\n' for r in rows))
            self.assertEqual(path.read_text().count('"monetaryExpansion": ' + ratio), 2)
            with patch.object(RUN, 'CASES_FILE', path):
                exact = RUN.recorded()
                self.assertEqual(exact, rows)
                path.write_text(path.read_text().replace(ratio, '0.2'))
                self.assertNotEqual(RUN.recorded(), rows)

    def test_replay_requires_the_image_program_digest_from_the_fixture(self):
        with (
            patch('sys.argv', ['run.py', '--replay']),
            patch.object(RUN, 'verified_image', return_value=nullcontext(('sha256:' + '1' * 64, '0' * 64, '/unused'))),
            patch.object(RUN, 'run_image') as run,
            self.assertRaisesRegex(ValueError, 'replay image program digest'),
        ):
            RUN.main()
        run.assert_not_called()

    def test_a_changed_case_is_detected(self):
        changed = generated_as_recorded(self.inputs)
        changed[0]['op'] = 'remove'
        self.assertNotEqual([RUN.strip(r) for r in self.rows], changed)


if __name__ == '__main__':
    unittest.main()
