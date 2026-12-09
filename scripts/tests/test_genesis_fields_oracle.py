# SPDX-License-Identifier: Apache-2.0
"""Guard the genesis-fields corpus: the generated cases, the base files and the verdicts' shape (#497)."""
import importlib.util
import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
HERE = ROOT / 'scripts/oracle/genesis-fields'
SPEC = importlib.util.spec_from_file_location('genesis_fields_run', HERE / 'run.py')
RUN = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUN)


class GenesisFieldsOracleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rows = RUN.recorded()

    def test_the_fixture_holds_the_generated_cases(self):
        self.assertEqual([RUN.strip(r) for r in self.rows], RUN.generate())

    def test_the_base_files_are_the_recorded_ones(self):
        self.assertEqual(json.loads(RUN.PROVENANCE.read_text())['bases'], RUN.bases_hashes(RUN.base_contents()))

    def test_every_whole_file_is_accepted(self):
        whole = [r for r in self.rows if r['op'] == 'none']
        self.assertEqual(len(whole), len(RUN.bases()))
        self.assertTrue(all(r['reference']['accepted'] for r in whole))

    def test_every_top_level_field_of_the_mutated_files_is_removed_once(self):
        for era in RUN.ERAS:
            removed = {tuple(r['path']) for r in self.rows
                       if r['op'] == 'remove' and r['base'] == RUN.base_path(RUN.MUTATED, era)}
            self.assertTrue({(k,) for k in RUN.load(RUN.MUTATED, era)} <= removed, era)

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
                    RUN.verify_recorded(metadata, len(self.rows), RUN.base_contents())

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

    def test_recording_runs_and_reports_the_same_resolved_image(self):
        image = 'sha256:' + '1' * 64
        cases = [RUN.strip(self.rows[0])]
        digest = RUN.sha256(RUN.PROGRAM)
        metadata = RUN.provenance(image, len(cases), 'local:original-tag', digest, RUN.base_contents())
        rows = [{'id': name, 'pkg-name': name, 'pkg-version': version,
                 'pkg-src-sha256': digest, 'component-name': 'lib'}
                for name, (version, _, digest) in RUN.PACKAGES.items()]
        interface = 'direct package dependencies: ' + ' '.join(RUN.PACKAGES)
        outputs = [image, (ROOT / RUN.PROGRAM).read_bytes(), interface.encode(), json.dumps({'install-plan': rows}),
                   json.dumps([self.rows[0]])]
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
            self.assertEqual(verdict[verdict.index('--entrypoint') + 1], '/usr/local/bin/scarab-genesis-fields')
            for command in runs:
                self.assertIn(image, command)
                self.assertNotIn('local:original-tag', command)

    def test_a_changed_case_is_detected(self):
        changed = RUN.generate()
        changed[0]['op'] = 'remove'
        self.assertNotEqual([RUN.strip(r) for r in self.rows], changed)


if __name__ == '__main__':
    unittest.main()
