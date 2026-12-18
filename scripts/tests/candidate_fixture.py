# SPDX-License-Identifier: Apache-2.0
"""Synthetic transport fixture only: no native execution, source-build or publisher evidence."""
import hashlib
import io
import json
from pathlib import Path
import tarfile
import zipfile

import candidate_manifest as contract
import candidate_oci
import candidate_sbom
import check_native_identity
import licence_reviews

# The fixture JAR holds synthetic bytes, not a library objdump can read: its ISA analysis is a gated one.
SYNTHETIC_ISA = dict(instructions={'mulx': 1}, extensionFunctions=1, gatedRegion=1, ungatedEntries=[])
check_native_identity.analyse_library = lambda path, member=None: SYNTHETIC_ISA
import release_identity


LAUNCHER = candidate_oci.LAUNCHER.read_bytes()
# The synthetic runtime as the scanner names it, and a synthetic register of reviewed licences in the source that names
# it: of the two unlicensed scanner components, the runtime is reviewed and `os:synthetic` is new.
RUNTIME = 'pkg:generic/example/runtime@21.0.11%2B10-LTS?package-id=0123&repository_url=https%3A%2F%2Fexample.org'
REGISTER = dict(schemaVersion=1, entries=[dict(component='pkg:generic/example/runtime@21.0.11%2B10-LTS?repository_url=https%3A%2F%2Fexample.org',
                                               licence='SYNTHETIC-LICENCE', obligations='Synthetic obligations.',
                                               reviewedOn='2026-12-04', decidedBy='owner')])


def application_layer(files):
    """A layer as the image recipe writes it: `opt` and `opt/scarab` root's and 0755, then the files."""
    return tar_bytes(files, ['opt', 'opt/scarab'])


def tar_bytes(files, directories=()):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode='w') as archive:
        for name in directories:
            item = tarfile.TarInfo(name)
            item.type = tarfile.DIRTYPE
            item.mode = 0o755
            archive.addfile(item)
        for name, raw in files.items():
            raw, mode = raw if isinstance(raw, tuple) else (raw, 0o644)
            item = tarfile.TarInfo(name)
            item.size = len(raw)
            item.mode = mode
            archive.addfile(item, io.BytesIO(raw))
    return output.getvalue()


def make_candidate(root: Path, release=True, register=True, scalus_crypto=True) -> dict:
    """`register=False` is a candidate of a source from before the register, whose report has no `reviewed` list.
    `scalus_crypto=False` is a frozen pre-Phase-4a candidate whose source already holds `ScalusNativeCrypto.scala`
    but whose `licenses/index.json` and assembly package only `jblst`."""
    root.mkdir(parents=True, exist_ok=True)
    def put(path, raw):
        target = root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(raw)
        return target
    def write(path, value):
        return put(path, (json.dumps(value, sort_keys=True) + '\n').encode())
    def record(path):
        return contract.file_record(root, root / path)
    identity = dict.fromkeys(release_identity.KEYS, '')
    identity.update(schemaVersion='1', mode='release' if release else 'development', gitCommit='a' * 40,
                    version='1.2.3-beta.1' if release else '0.0.0-dev.g' + 'a' * 40,
                    channel='beta' if release else 'development')
    if release:
        identity.update(gitTag='v1.2.3-beta.1', gitTagObject='b' * 40,
                        sourceRef='refs/heads/release/beta', sourceRefCommit='a' * 40)
    source = dict(portable=b'synthetic JNI', scalus=b'synthetic Plutus crypto JNI')
    portable_sha = hashlib.sha256(source['portable']).hexdigest()
    scalus_sha = hashlib.sha256(source['scalus']).hexdigest()
    pins = f'    "Linux/amd64/libblst.so" -> "{portable_sha}",\n'
    scalus_pins = f'        "natives/linux_64/libscalus_crypto.so",\n        LibraryDigest.pinned("{scalus_sha}")\n'
    index_natives = [{'paths': ['supranational/blst/Linux/amd64/libblst.so']}]
    if scalus_crypto:
        index_natives.append({'paths': ['natives/linux_64/libscalus_crypto.so']})
    source_files = {
        check_native_identity.PINS: pins.encode(),
        check_native_identity.SCALUS_PINS: scalus_pins.encode(),
        check_native_identity.LICENCE_INDEX: json.dumps({'natives': index_natives}).encode(),
        'project/Dependencies.scala': b'    val jblst = "0.3.18"\n',
    }
    if register:
        source_files[licence_reviews.PATH] = json.dumps(REGISTER).encode()
    put('source.tar', tar_bytes(source_files))
    source_hashes = {k: hashlib.sha256(v).hexdigest() for k, v in source_files.items()}
    write('evidence/repro/source-manifest.json', dict(gitCommit=identity['gitCommit'], buildIdentity=identity, files=source_hashes))
    metadata = {k: identity[k] for k in ['version', 'gitCommit', 'gitTag', 'gitTagObject', 'sourceRef', 'sourceRefCommit']}
    metadata.update(buildMode=identity['mode'], releaseChannel=identity['channel'])
    jar = root / f'artifacts/scarab-node-{identity["version"]}-assembly.jar'
    jar.parent.mkdir()
    with zipfile.ZipFile(jar, 'w') as archive:
        archive.writestr('META-INF/scarab/build-info.properties', ''.join(f'{k}={v}\n' for k, v in metadata.items()))
        archive.writestr('META-INF/MANIFEST.MF', 'Implementation-Version: ' + identity['version'] + '\n')
        archive.writestr('supranational/blst/Linux/amd64/libblst.so', source['portable'])
        if scalus_crypto:
            archive.writestr('natives/linux_64/libscalus_crypto.so', source['scalus'])
    reports = []
    for index in [1, 2]:
        put(f'evidence/repro/build-{index}.jar', jar.read_bytes())
        reports.append(dict(file=f'build-{index}.jar', assemblyName=jar.name, sha256=contract.sha256(jar)))
    write('evidence/repro/artifact-builds.json', reports)
    repro = dict(gitCommit=identity['gitCommit'], buildIdentity=identity, jdkImage='sha256:' + 'e' * 64, artifacts=reports)
    write('evidence/repro/verified-artifacts.json', repro)
    receipt = check_native_identity.verify_texts(
        jar,
        source_files[check_native_identity.PINS].decode(),
        source_files['project/Dependencies.scala'].decode(),
        scalus_pins_text=source_files[check_native_identity.SCALUS_PINS].decode(),
        require_scalus=scalus_crypto,
    )
    native_library = {k: receipt[k] for k in ('library', 'version', 'blstCommit')}
    write('evidence/native/receipt.json', receipt)
    layer = application_layer({'opt/scarab/scarab.jar': (jar.read_bytes(), 0o444)})
    launcher = application_layer({candidate_oci.LAUNCHER_PATH: (LAUNCHER, 0o555)})
    config = dict(architecture='amd64', os='linux',
                  rootfs=dict(type='layers', diff_ids=['sha256:' + hashlib.sha256(raw).hexdigest() for raw in (layer, launcher)]),
                  config=dict(User='10001:10001', Entrypoint=candidate_oci.ENTRYPOINT,
                              Labels={'org.opencontainers.image.revision': identity['gitCommit'], 'org.opencontainers.image.version': identity['version']}))
    docker_archive = put('docker.tar', tar_bytes({'manifest.json': json.dumps([dict(Config='config.json', Layers=['layer.tar', 'launcher.tar'])]).encode(),
                                                'config.json': json.dumps(config).encode(), 'layer.tar': layer, 'launcher.tar': launcher}))
    oci = root / 'artifacts/image.oci.tar'
    candidate_oci.convert(docker_archive, oci)
    inspected = candidate_oci.verify(oci, jar, identity, launcher=LAUNCHER)
    live = dict(Id=inspected['configDigest'], Architecture='amd64', Os='linux', Config=config['config'],
                RootFS=dict(Type='layers', Layers=inspected['diffIds']))
    binding = candidate_oci.bind_docker_image(docker_archive, live, inspected)
    docker_archive.unlink()
    portable = 'supranational/blst/Linux/amd64/libblst.so'
    with zipfile.ZipFile(jar) as archive:
        entries = [dict(input=name, outputs=[name], policy='deduplicate', contributors=[dict(component='project:0',
                        sha256=hashlib.sha256(archive.read(name)).hexdigest())]) for name in archive.namelist()]
    native_resources = [dict(path=portable, sha256=hashlib.sha256(source['portable']).hexdigest())]
    if scalus_crypto:
        native_resources.append(dict(path='natives/linux_64/libscalus_crypto.so',
                                     sha256=hashlib.sha256(source['scalus']).hexdigest()))
    coverage = dict(artifactSha256=contract.sha256(jar), components=[dict(ref='pkg:maven/example/synthetic@1',
                    coordinate='example:synthetic:1', sha256='3' * 64, licenses=[dict(name='MIT', url='')], callers=[])],
                    nativeResources=native_resources,
                    entries=entries)
    write('evidence/assembly-coverage.json', coverage)
    write('evidence/jvm-resolution.json', {k: v for k, v in coverage.items() if k != 'entries'})
    legal = put('evidence/legal/usr/share/doc/synthetic/copyright', b'SYNTHETIC LEGAL EVIDENCE')
    image = dict(platform='linux/amd64', manifest={k: inspected['manifest'][k] for k in ['digest', 'mediaType']},
                 configDigest=inspected['configDigest'], baseImage='eclipse-temurin@sha256:' + '2' * 64,
                 reproducibility='build-once-from-verified-jar')
    packages = [dict(name='synthetic', version='1', architecture='amd64', copyrightSha256=contract.sha256(legal))]
    scanner = dict(bomFormat='CycloneDX', specVersion='1.6', components=[dict(type='library', name='synthetic',
                   version='1', purl='pkg:deb/ubuntu/synthetic@1?arch=amd64', **{'bom-ref': 'os:synthetic'}),
                   dict(type='application', name='SYNTHETIC-JAVA', version='21.0.11+10-LTS',
                        properties=[dict(name='syft:package:foundBy', value='java-jvm-cataloger')], **{'bom-ref': RUNTIME})])
    java_release = 'JAVA_RUNTIME_VERSION="21.0.11+10-LTS"\n'
    write('evidence/image-scan.cdx.json', scanner)
    write('evidence/image-inventory.json', dict(oci=inspected, baseImage=image['baseImage'], archiveSha256=contract.sha256(oci),
                                               imageId=inspected['configDigest'], dockerBinding=binding,
                                               baseImageId='sha256:' + '4' * 64, baseDiffIds=inspected['diffIds'],
                                               scannerBom=record('evidence/image-scan.cdx.json'),
                                               os=dict(packages=packages, javaRelease=java_release,
                                                       retainedLegalFiles=[contract.file_record(root / 'evidence/legal', legal)])))
    verifier_files = ['evidence/image-verifier/ArtifactResourcesCheck.' + extension for extension in ['java', 'class']]
    for name in verifier_files:
        put(name, b'SYNTHETIC VERIFIER, NOT EXECUTED')
    write('evidence/toolchain.json', dict(jdk=dict(buildIdentity=identity, jdkImage=repro['jdkImage']), baseImage=image['baseImage'], nativeLibrary=native_library,
                                         imageVerifier=[record(name) for name in verifier_files]))
    jvm_bom, jvm_reviews = candidate_sbom.jvm(jar, coverage, identity,
                                              contract.read_json(root / 'evidence/native/receipt.json'),
                                              require_scalus=scalus_crypto)
    image_bom = candidate_sbom.image(scanner, image['manifest']['digest'], jar, jvm_bom, packages, java_release)
    rows = licence_reviews.items(jvm_reviews, packages, image_bom)
    unresolved, reviewed = licence_reviews.split(rows, REGISTER['entries']) if register else (rows, [])
    write('evidence/licence-review.json', dict(status='review-required', unresolved=unresolved,
                                               **(dict(reviewed=reviewed) if register else {})))
    manifest = dict(schemaVersion=1, status='verified', assurance=dict(scope='inventory-hash-coverage-subject-binding',
                    licenceReview=dict(status='review-required', unresolvedCount=len(unresolved))),
                    source=dict(buildIdentity=identity, archive=record('source.tar')),
                    image=image, subjects=[], evidence=[])
    for path, kind, bom_path, subject_kind, digest in [(jar, 'jar', 'sbom/jvm.cdx.json', 'jar', 'sha256:' + contract.sha256(jar)),
                                                     (oci, 'oci-archive', 'sbom/image.cdx.json', 'oci-manifest', image['manifest']['digest'])]:
        bom = jvm_bom if kind == 'jar' else image_bom
        write(bom_path, bom)
        manifest['subjects'].append(dict(name=path.name, kind=kind, file=record(path.relative_to(root)),
                                        bom=dict(file=record(bom_path), subject=dict(kind=subject_kind, digest=digest))))
    paths = {'source-export': 'evidence/repro/source-manifest.json', 'reproducibility': 'evidence/repro/verified-artifacts.json',
             'native-identity': 'evidence/native/receipt.json', 'assembly-coverage': 'evidence/assembly-coverage.json',
             'jvm-resolution': 'evidence/jvm-resolution.json', 'image-inventory': 'evidence/image-inventory.json',
             'toolchain': 'evidence/toolchain.json', 'licence-review': 'evidence/licence-review.json'}
    manifest['evidence'] = [dict(kind=kind, file=record(path)) for kind, path in paths.items()]
    write('candidate.json', manifest)
    return contract.validate(root, require_release=release, launcher=LAUNCHER)
