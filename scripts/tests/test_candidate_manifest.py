# SPDX-License-Identifier: Apache-2.0
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import candidate_manifest as contract
from candidate_fixture import LAUNCHER, REGISTER, RUNTIME, make_candidate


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

    def test_an_sbom_without_a_serial_number_is_evidence_still_and_no_new_release(self):
        for subject in self.manifest['subjects']:
            path = self.root / subject['bom']['file']['path']
            bom = contract.read_json(path)
            self.assertRegex(bom.pop('serialNumber'), r'^urn:uuid:[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$')
            path.write_text(json.dumps(bom))
            subject['bom']['file'] = contract.file_record(self.root, path)
        self.save()
        self.assertEqual(contract.validate(self.root, launcher=LAUNCHER)['status'], 'verified')
        with self.assertRaisesRegex(ValueError, 'SBOM'):
            contract.validate(self.root, require_release=True, launcher=LAUNCHER)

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
        # the reason as builders have always written it, so that retained reports still validate
        reason = 'component licence interpretation requires review'
        self.assertEqual(review['unresolved'], [dict(component='os:synthetic', reason=reason)])
        self.assertEqual(review['reviewed'], [dict(component=RUNTIME, reason=reason, entry=REGISTER['entries'][0])])
        self.assertEqual(self.manifest['assurance']['licenceReview'], dict(status='review-required', unresolvedCount=1))

    def test_a_new_licence_item_cannot_be_listed_or_counted_as_reviewed(self):
        def claimed(value):
            item = value['unresolved'].pop()
            value['reviewed'].append(dict(item, entry=dict(value['reviewed'][0]['entry'], component='os:synthetic@1')))
        self.replace_evidence('licence-review', claimed)
        self.manifest['assurance']['licenceReview']['unresolvedCount'] = 0
        self.save()
        with self.assertRaisesRegex(ValueError, 'reviewed licences its source records'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_no_licence_review_row_can_be_left_out_added_or_changed(self):
        changes = {'omitted': (lambda value: value['unresolved'].pop(), 0),
                   'substituted': (lambda value: value['unresolved'][0].update(component='os:other'), 1),
                   'duplicated': (lambda value: value['unresolved'].append(dict(value['unresolved'][0])), 2),
                   'reason changed': (lambda value: value['unresolved'][0].update(reason='reviewed elsewhere'), 1),
                   'field added': (lambda value: value['reviewed'][0].update(note='approved'), 1),
                   'reviewed dropped': (lambda value: value.update(reviewed=[]), 1)}
        for name, (change, count) in changes.items():
            with self.subTest(name), tempfile.TemporaryDirectory() as temporary:
                self.root = Path(temporary)
                self.manifest = make_candidate(self.root)
                self.replace_evidence('licence-review', change)
                self.manifest['assurance']['licenceReview']['unresolvedCount'] = count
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

    def test_a_package_leaves_the_review_only_by_its_retained_copyright_file(self):
        for name, change in {'another digest': lambda package: package.update(copyrightSha256='f' * 64),
                             'no digest': lambda package: package.pop('copyrightSha256'),
                             'another name': lambda package: package.update(name='other')}.items():
            with self.subTest(name), tempfile.TemporaryDirectory() as temporary:
                self.root = Path(temporary)
                self.manifest = make_candidate(self.root)
                self.replace_evidence('image-inventory', lambda value: change(value['os']['packages'][0]))
                with self.assertRaisesRegex(ValueError, 'copyright evidence'):
                    contract.validate(self.root, launcher=LAUNCHER)

    def test_the_count_is_of_the_new_licence_items(self):
        self.manifest['assurance']['licenceReview']['unresolvedCount'] = 2
        self.save()
        with self.assertRaisesRegex(ValueError, 'contradicts manifest'):
            contract.validate(self.root, launcher=LAUNCHER)

    def test_the_report_must_be_an_object_with_its_list_of_new_items(self):
        for name, report in {'array': [], 'null': None, 'no unresolved list': dict(status='review-required'),
                             'reviewed not a list': dict(status='review-required', unresolved=[], reviewed={})}.items():
            with self.subTest(name):
                path = self.root / 'evidence/licence-review.json'
                path.write_text(json.dumps(report))
                next(e for e in self.manifest['evidence'] if e['kind'] == 'licence-review')['file'] = contract.file_record(self.root, path)
                self.manifest['assurance']['licenceReview']['unresolvedCount'] = 0
                self.save()
                with self.assertRaisesRegex(ValueError, 'contradicts manifest'):
                    contract.validate(self.root, launcher=LAUNCHER)

    def test_a_candidate_of_a_source_from_before_the_register_still_validates(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            manifest = make_candidate(root, register=False)
            self.assertEqual(manifest['assurance']['licenceReview']['unresolvedCount'], 2)
            review = contract.read_json(root / 'evidence/licence-review.json')
            self.assertNotIn('reviewed', review)
            # its rows in another order, as an earlier builder wrote them
            self.root, self.manifest = root, manifest
            self.replace_evidence('licence-review', lambda value: value['unresolved'].reverse())
            self.assertEqual(contract.validate(root, launcher=LAUNCHER)['status'], 'verified')

    def test_pre_phase4a_jblst_only_candidate_still_validates_with_scalus_pins_in_source(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            manifest = make_candidate(root, scalus_crypto=False)
            self.assertEqual(manifest['status'], 'verified')
            receipt = contract.read_json(root / 'evidence/native/receipt.json')
            self.assertNotIn('plutusCrypto', receipt)

    def test_sbom_requires_all_scalus_native_resources_from_receipt(self):
        import candidate_sbom
        coverage = contract.read_json(self.root / 'evidence/assembly-coverage.json')
        receipt = contract.read_json(self.root / 'evidence/native/receipt.json')
        jar = self.root / next(s for s in self.manifest['subjects'] if s['kind'] == 'jar')['file']['path']
        identity = self.manifest['source']['buildIdentity']
        extra = 'natives/osx_arm64/libscalus_crypto.dylib'
        receipt['plutusCrypto']['resources'][extra] = {'pinned': '9' * 64, 'packaged': '9' * 64}
        with self.assertRaisesRegex(ValueError, 'all packaged Plutus crypto JNI bytes'):
            candidate_sbom.jvm(jar, coverage, identity, receipt, require_scalus=True)

    def test_scalus_startup_smoke_requires_exit_zero_and_started_without_errors(self):
        import publication_common
        import verify_published_release as verifier
        base = "\n".join([
            json.dumps({"event": "blst"}),
            json.dumps({"event": "plutusCrypto", "platform": "linux_64"}),
            json.dumps({"event": "plutusVm", "vm": "scalus"}),
        ])
        with self.assertRaises(publication_common.PublicationError):
            verifier._check_scalus_startup_log(
                1, base + "\n" + json.dumps({"event": "error", "message": "startup failed"}), "failed"
            )
        with self.assertRaises(publication_common.PublicationError):
            verifier._check_scalus_startup_log(0, base, "missing started")
        verifier._check_scalus_startup_log(
            0, base + "\n" + json.dumps({"event": "started"}), "should pass"
        )

    def test_boolean_is_not_an_integer_schema_version(self):
        self.manifest['schemaVersion'] = True
        self.save()
        with self.assertRaisesRegex(ValueError, 'unsupported'):
            contract.validate(self.root, launcher=LAUNCHER)
