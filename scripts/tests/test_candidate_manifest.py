# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import candidate_manifest as contract
from candidate_fixture import LAUNCHER, make_candidate


class CandidateManifestTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.manifest = make_candidate(self.root)

    def save(self):
        (self.root / 'candidate.json').write_text(json.dumps(self.manifest))

    def replace_evidence(self, kind, transform):
        descriptor = next(e for e in self.manifest['evidence'] if e['kind'] == kind)
        path = self.root / descriptor['file']['path']
        value = contract.read_json(path)
        transform(value)
        path.write_text(json.dumps(value))
        descriptor['file'] = contract.file_record(self.root, path)
        self.save()

    def test_real_transport_fixture_and_all_signing_subjects_validate(self):
        self.assertEqual(contract.validate(self.root, require_release=True, launcher=LAUNCHER)['status'], 'verified')
        subjects = contract.signing_subjects(self.root, launcher=LAUNCHER)
        self.assertEqual(len(subjects), 6)
        self.assertEqual({s['name'] for s in subjects}, {'candidate.json', 'oci-manifest'} |
                         {item['file']['path'] for item in self.manifest['subjects']} |
                         {item['bom']['file']['path'] for item in self.manifest['subjects']})

    def test_development_candidates_cannot_become_release_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            make_candidate(root, release=False)
            self.assertEqual(contract.validate(root, launcher=LAUNCHER)['source']['buildIdentity']['mode'], 'development')
            with self.assertRaisesRegex(ValueError, 'development'):
                contract.validate(root, require_release=True, launcher=LAUNCHER)

    def test_each_missing_mandatory_evidence_kind_fails(self):
        for kind in contract.EVIDENCE:
            with self.subTest(kind=kind):
                original = self.manifest['evidence']
                self.manifest['evidence'] = [item for item in original if item['kind'] != kind]
                self.save()
                with self.assertRaisesRegex(ValueError, 'mandatory'):
                    contract.validate(self.root, launcher=LAUNCHER)
                self.manifest['evidence'] = original

    def test_dropped_bom_component_fails_even_after_updating_transport_hash(self):
        subject = next(s for s in self.manifest['subjects'] if s['kind'] == 'jar')
        path = self.root / subject['bom']['file']['path']
        bom = contract.read_json(path)
        bom['components'].pop()
        path.write_text(json.dumps(bom))
        subject['bom']['file'] = contract.file_record(self.root, path)
        self.save()
        with self.assertRaisesRegex(ValueError, 'resolved/packaged'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_native_identity_must_bind_the_pinned_packaged_library(self):
        # a self-consistent receipt that names other bytes is refused: the validator recomputes it
        def forged(value):
            value['resources']['Linux/amd64/libblst.so'].update(pinned='b' * 64, packaged='b' * 64)
        self.replace_evidence('native-identity', forged)
        with self.assertRaisesRegex(ValueError, 'native identity'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_native_identity_cannot_omit_or_add_a_platform(self):
        def omitted(value):
            value['resources'].pop('Linux/amd64/libblst.so')
        self.replace_evidence('native-identity', omitted)
        with self.assertRaisesRegex(ValueError, 'native identity'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_native_identity_cannot_claim_a_gated_library_that_is_not(self):
        self.replace_evidence('native-identity', lambda value: value['isa'].update(ungatedEntries=0, gatedRegion=99))
        with self.assertRaisesRegex(ValueError, 'native identity'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_os_omission_cannot_be_hidden_by_refreshing_all_descriptor_hashes(self):
        record = next(e for e in self.manifest['evidence'] if e['kind'] == 'image-inventory')
        inventory_path = self.root / record['file']['path']
        inventory = contract.read_json(inventory_path)
        scan = self.root / inventory['scannerBom']['path']
        raw = contract.read_json(scan)
        raw['components'] = [c for c in raw['components'] if c.get('name') != 'synthetic']
        scan.write_text(json.dumps(raw))
        inventory['scannerBom'] = contract.file_record(self.root, scan)
        inventory_path.write_text(json.dumps(inventory))
        record['file'] = contract.file_record(self.root, inventory_path)
        self.save()
        with self.assertRaisesRegex(ValueError, 'installed OS package'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_licence_review_cannot_be_silently_called_approved(self):
        self.manifest['assurance']['licenceReview']['status'] = 'approved'
        self.save()
        with self.assertRaisesRegex(ValueError, 'review boundary'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_reviewed_licence_items_are_split_and_only_new_ones_counted(self):
        review = contract.read_json(self.root / 'evidence/licence-review.json')
        self.assertEqual([item['component'] for item in review['unresolved']], ['pkg:maven/example/new@1?package-id=4567'])
        self.assertEqual([item['entry']['component'] for item in review['reviewed']],
                         ['pkg:generic/example/runtime@1%2B1?repository_url=https%3A%2F%2Fexample.org'])
        self.assertEqual(self.manifest['assurance']['licenceReview'], dict(status='review-required', unresolvedCount=1))

    def test_a_new_licence_item_cannot_be_listed_or_counted_as_reviewed(self):
        def claimed(value):
            item = value['unresolved'].pop()
            value['reviewed'].append(dict(item, entry=dict(value['reviewed'][0]['entry'], component='pkg:maven/example/new@1')))
        self.replace_evidence('licence-review', claimed)
        self.manifest['assurance']['licenceReview']['unresolvedCount'] = 0
        self.save()
        with self.assertRaisesRegex(ValueError, 'reviewed licences its source records'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_a_reviewed_item_must_carry_the_source_register_entry_it_matched(self):
        for change in [lambda entry: entry.update(licence='MIT'), lambda entry: entry.pop('obligations')]:
            with self.subTest(change=change), tempfile.TemporaryDirectory() as temporary:
                self.root = Path(temporary)
                self.manifest = make_candidate(self.root)
                self.replace_evidence('licence-review', lambda value: change(value['reviewed'][0]['entry']))
                with self.assertRaisesRegex(ValueError, 'reviewed licences its source records'):
                    contract.validate(self.root, launcher=LAUNCHER)

    def test_an_item_the_register_names_cannot_stay_among_the_new_ones(self):
        def unsplit(value):
            value['unresolved'] += [{k: v for k, v in row.items() if k != 'entry'} for row in value['reviewed']]
            value['reviewed'] = []
        self.replace_evidence('licence-review', unsplit)
        self.manifest['assurance']['licenceReview']['unresolvedCount'] = 2
        self.save()
        with self.assertRaisesRegex(ValueError, 'reviewed licences its source records'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_the_count_is_of_the_new_licence_items(self):
        self.manifest['assurance']['licenceReview']['unresolvedCount'] = 2
        self.save()
        with self.assertRaisesRegex(ValueError, 'contradicts manifest'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_boolean_is_not_an_integer_schema_version(self):
        self.manifest['schemaVersion'] = True
        self.save()
        with self.assertRaisesRegex(ValueError, 'unsupported'):
            contract.validate(self.root, launcher=LAUNCHER)
