import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
CHECKER = runpy.run_path(str(ROOT / 'engine/pytorch/python/check_server_dependencies.py'))
CANDIDATES = runpy.run_path(str(ROOT / 'script/ci/candidate-wheels.py'))


class ReleasePipelineTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.directory = Path(self.tmp.name)
        self.bin = self.directory / 'bin'
        self.bin.mkdir()
        self.log = self.directory / 'commands'
        self.env = os.environ | {'PATH': f'{self.bin}:{os.environ["PATH"]}', 'COMMAND_LOG': str(self.log)}
        for key in ('IFED_DOCKER_CACHE', 'IFED_DEPS_GCS_BUCKET', 'FEDOR_PUBLISH_TOKEN'):
            self.env.pop(key, None)

    def executable(self, name, body):
        path = self.bin / name
        path.write_text('#!/usr/bin/env python3\n' + body)
        path.chmod(0o755)

    def recorder(self, name):
        self.executable(name, 'import json,os,sys\n'
                        'with open(os.environ["COMMAND_LOG"],"a") as f: f.write(json.dumps(sys.argv)+"\\n")\n')

    def commands(self):
        return [json.loads(line) for line in self.log.read_text().splitlines()] if self.log.exists() else []

    def contract(self, names, dependencies):
        abi = self.directory / CHECKER['ABI']
        abi.parent.mkdir(parents=True, exist_ok=True)
        abi.write_text(f'BY_REFERENCE = frozenset({names!r})\nraise RuntimeError("never import the ABI")\n')
        project = self.directory / CHECKER['PROJECT']
        project.parent.mkdir(parents=True, exist_ok=True)
        project.write_text(f'[project]\ndependencies={json.dumps(dependencies)}\n')

    def test_server_dependency_names_normalize_without_importing_code(self):
        self.contract({'ifed_server_abi', 'torch'}, ['ifed-server-abi==2.0.1', 'Torch==2.14.0'])
        CHECKER['check'](self.directory)

    def test_missing_extra_and_conditional_server_dependencies_fail(self):
        for dependencies, message in [(['torch==2.14.0'], 'missing='),
                                      (['torch==2.14.0', 'numpy==2.4.4', 'ifed-server-abi==2.0.1'], 'extra='),
                                      (['torch==2.14.0;sys_platform=="linux"'], 'unconditional exact')]:
            with self.subTest(dependencies=dependencies):
                self.contract({'torch', 'ifed_server_abi'}, dependencies)
                with self.assertRaisesRegex(ValueError, message):
                    CHECKER['check'](self.directory)

    def test_repository_server_contract_matches(self):
        CHECKER['check'](ROOT)

    def test_cache_scope_and_export_mode_reach_buildx(self):
        self.recorder('docker')
        self.env['IFED_DOCKER_CACHE'] = '1'
        subprocess.run(['bash', str(ROOT / 'script/common/docker-build.sh'), 'wheels-linux-amd64',
                        '--output', 'type=local,dest=/tmp/a b', '.'], env=self.env, check=True)
        args = self.commands()[0][1:]
        self.assertEqual(args[:2], ['buildx', 'build'])
        self.assertIn('type=gha,scope=cd-wheels-linux-amd64', args)
        self.assertIn('type=gha,scope=cd-wheels-linux-amd64,mode=max', args)
        self.assertIn('type=local,dest=/tmp/a b', args)
        self.assertNotIn('--load', args)

    def test_image_recipe_comes_from_manifest_without_a_target_name_map(self):
        manifest = self.directory / 'manifest.json'
        manifest.write_text(json.dumps({'deployables': {'new-driver-name': {'stgn': 'driver/stgn/upgrade.sh'}}}))
        self.env['IFED_DEPLOYABLES_JSON'] = str(manifest)
        self.recorder('gcloud')
        result = subprocess.run(['bash', str(ROOT / 'script/ci/build-cd-image.sh'), 'new-driver-name', 'candidate'],
                                env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('Image found in registry', result.stdout)
        self.assertEqual(self.commands()[0][1:4], ['container', 'images', 'describe'])
        self.assertTrue(self.commands()[0][-1].endswith('/driver:candidate'))

    def test_local_builds_omit_remote_cache(self):
        self.recorder('docker')
        subprocess.run(['bash', str(ROOT / 'script/common/docker-build.sh'), 'service', '--load', '.'],
                       env=self.env, check=True)
        self.assertNotIn('--cache-to', self.commands()[0])

    def test_candidate_overrides_use_exact_linux_and_pure_wheels(self):
        names = ['ifed_sdk-6.0.4-py3-none-any.whl', 'ifed_server_abi-2.0.1-py3-none-any.whl',
                 'ifed_agent_abi-3.0.2-py3-none-linux_x86_64.whl',
                 'ifed_agent_abi-3.0.2-py3-none-linux_aarch64.whl',
                 'ifed_agent_abi-3.0.2-py3-none-macosx_11_0_arm64.whl']
        for name in names:
            (self.directory / name).touch()
        output = CANDIDATES['requirements'](self.directory)
        self.assertEqual(len(output.splitlines()), 3)
        self.assertIn('ifed-sdk @ file:', output)
        self.assertNotIn('aarch64', output)
        self.assertNotIn('macosx', output)
        (self.directory / names[0]).unlink()
        with self.assertRaisesRegex(ValueError, 'required'):
            CANDIDATES['requirements'](self.directory)

    def test_missing_candidates_fail_examples_without_running_remote_tasks(self):
        self.env['IFED_CANDIDATE_WHEELS'] = str(self.directory)
        result = subprocess.run(['bash', str(ROOT / 'examples/test.sh'), 'stgn', '--filter', 'pytorch-builder'],
                                env=self.env, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Mode preparation failed: stgn', result.stdout)
        self.assertIn('0 passed', result.stdout)
        self.assertNotIn('Submitting tasks', result.stdout)

    def test_candidate_example_sync_uses_wheels_instead_of_published_lock(self):
        project = self.directory / 'example'
        project.mkdir()
        lock = project / 'uv.lock'
        wheels = self.directory / 'wheels'
        wheels.mkdir()
        self.env['IFED_CANDIDATE_WHEELS'] = str(wheels)
        self.env['IFED_LOCAL_SDK'] = 'false'
        self.executable('uv', 'import json,os,sys\n'
                        'with open(os.environ["COMMAND_LOG"],"a") as f:\n'
                        ' f.write(json.dumps({"args":sys.argv[1:],"find_links":os.environ.get("UV_FIND_LINKS"),'
                        '"lock_exists":os.path.exists("uv.lock")})+"\\n")\n')
        command = ['bash', '-c', 'cd "$1"; source "$2"; prepare_env "$3"', 'bash', str(project),
                   str(ROOT / 'examples/local-wheels.sh')]

        lock.write_text('published lock')
        result = subprocess.run(command + ['stgn'], env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(self.log.read_text().splitlines()[0]), {
            'args': ['sync', '--quiet', '--reinstall-package', 'ifed-sdk', '--reinstall-package',
                     'ifed-server-abi', '--reinstall-package', 'ifed-agent-abi'],
            'find_links': str(wheels), 'lock_exists': False,
        })

        lock.write_text('published lock')
        result = subprocess.run(command + ['prod'], env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(self.log.read_text().splitlines()[1])['find_links'], None)
        self.assertTrue(lock.exists())

    def test_staging_candidates_resolve_published_abi_before_pypi(self):
        repo = self.directory / 'repo'
        examples = repo / 'examples'
        project = examples / 'pytorch-text-session'
        scripts = repo / 'script/ci'
        project.mkdir(parents=True)
        scripts.mkdir(parents=True)
        (examples / 'kotlin-counter').mkdir()
        shutil.copy(ROOT / 'examples/test.sh', examples / 'test.sh')
        shutil.copy(ROOT / 'script/ci/candidate-wheels.py', scripts / 'candidate-wheels.py')
        runner = project / 'run.sh'
        runner.write_text('#!/usr/bin/env bash\nset -e\nsource "$TEST_LOCAL_WHEELS"\n'
                          'prepare_env "$1"\necho "Result: candidate example ran"\n')
        runner.chmod(0o755)
        wheels = self.directory / 'wheels'
        wheels.mkdir()
        for name in ('ifed_sdk-6.0.7-py3-none-any.whl', 'ifed_server_abi-2.0.1-py3-none-any.whl'):
            (wheels / name).touch()
        archive = self.directory / 'cli.tar.gz'
        with tarfile.open(archive, 'w:gz') as contents:
            data = b'#!/usr/bin/env bash\nexit 99\n'
            entry = tarfile.TarInfo('candidate/ifed')
            entry.size = len(data)
            contents.addfile(entry, io.BytesIO(data))
        self.executable('curl', '''
import os, pathlib, sys
if sys.argv[-1].endswith('/latest.txt'):
    print('candidate')
elif sys.argv[-1].endswith('/ifed.tar.gz'):
    sys.stdout.buffer.write(pathlib.Path(os.environ['TEST_CLI_ARCHIVE']).read_bytes())
else:
    raise SystemExit('unexpected network request')
''')
        self.executable('uv', 'import json,os\n'
                        'with open(os.environ["COMMAND_LOG"],"a") as f:\n'
                        ' f.write(json.dumps(os.environ["UV_INDEX"].split())+"\\n")\n')
        self.env.update(IFED_CANDIDATE_WHEELS=str(wheels), IFED_LOCAL_SDK='false',
                        TEST_LOCAL_WHEELS=str(ROOT / 'examples/local-wheels.sh'),
                        TEST_CLI_ARCHIVE=str(archive), TMPDIR=str(self.directory))
        result = subprocess.run(['bash', str(examples / 'test.sh'), 'stgn', '--filter', 'pytorch-text-session'],
                                env=self.env, capture_output=True, text=True, timeout=20)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        indexes = self.commands()[0]
        self.assertLess(indexes.index('https://download.pytorch.org/whl/cpu'),
                        indexes.index('https://packages.jetbrains.team/pypi/p/fed/python/simple/'))
        self.assertLess(indexes.index('https://packages.jetbrains.team/pypi/p/fed/python/simple/'),
                        indexes.index('https://pypi.org/simple'))
        self.assertIn('1 passed', result.stdout)

    def test_bridge_build_only_needs_no_cloud_or_upload_credentials(self):
        repo = self.directory / 'repo'
        module = repo / 'engine/pytorch/agent'
        common = repo / 'script/common'
        module.mkdir(parents=True)
        common.mkdir(parents=True)
        for name in ['gcloud-account.sh', 'publish-curl.sh']:
            shutil.copy(ROOT / 'script/common' / name, common / name)
        shutil.copy(ROOT / 'engine/pytorch/agent/deploy.sh', module / 'deploy.sh')
        gradle = repo / 'gradlew'
        gradle.write_text('''#!/usr/bin/env bash
set -eu
mkdir -p engine/pytorch/agent/build/{generated-resources,native-libs}
printf '12345678' > engine/pytorch/agent/build/generated-resources/bridge-version.txt
printf 'jni' > engine/pytorch/agent/build/native-libs/libbridge.dylib
printf 'play' > engine/pytorch/agent/build/native-libs/libbridge_play-osx-aarch64.dylib
''')
        gradle.chmod(0o755)
        self.executable('uname', 'import sys\nprint("Darwin" if sys.argv[1] == "-s" else "arm64")\n')
        for name in ['gcloud', 'gsutil', 'curl']:
            self.executable(name, 'raise SystemExit("unexpected network publication")\n')
        output = self.directory / 'output'
        self.env['IFED_BRIDGE_OUTPUT_DIR'] = str(output)
        result = subprocess.run(['bash', str(module / 'deploy.sh'), 'macos', '--force'], env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        archive = output / 'osx-aarch64-cpu.tar.gz'
        with tarfile.open(archive) as contents:
            self.assertTrue(any('libbridge.dylib' in name for name in contents.getnames()))
            self.assertFalse(any('_play' in name for name in contents.getnames()))
        self.assertEqual((output / (archive.name + '.sha256')).read_text().strip(), hashlib.sha256(archive.read_bytes()).hexdigest())
        self.assertTrue((module / 'build/native-libs/libbridge_play-osx-aarch64.dylib').exists())

    def test_published_bridge_reuse_preserves_existing_archive_bytes(self):
        repo = self.directory / 'repo'
        module = repo / 'engine/pytorch/agent'
        common = repo / 'script/common'
        module.mkdir(parents=True)
        common.mkdir(parents=True)
        for name in ['gcloud-account.sh', 'publish-curl.sh']:
            shutil.copy(ROOT / 'script/common' / name, common / name)
        shutil.copy(ROOT / 'engine/pytorch/agent/deploy.sh', module / 'deploy.sh')
        gradle = repo / 'gradlew'
        gradle.write_text('#!/usr/bin/env bash\nset -eu\n'
                          '[[ "$*" != *copyLibtorchDeps* ]] || exit 42\n'
                          'mkdir -p engine/pytorch/agent/build/generated-resources\n'
                          'printf 12345678 > engine/pytorch/agent/build/generated-resources/bridge-version.txt\n')
        gradle.chmod(0o755)
        archive = self.directory / 'published.tar.gz'
        archive.write_bytes(b'existing immutable archive')
        Path(str(archive) + '.sha256').write_text(hashlib.sha256(archive.read_bytes()).hexdigest())
        self.env['TEST_ARCHIVE'] = str(archive)
        self.env['IFED_BRIDGE_OUTPUT_DIR'] = str(self.directory / 'reused')
        self.executable('uname', 'import sys\nprint("Darwin" if sys.argv[1] == "-s" else "arm64")\n')
        self.executable('curl', '''
import os, pathlib, shutil, sys
args = sys.argv[1:]
if '--head' in args:
    print('200', end='')
else:
    url = args[-3]
    suffix = '.sha256' if url.endswith('.sha256') else ''
    shutil.copyfile(os.environ['TEST_ARCHIVE'] + suffix, args[-1])
''')
        result = subprocess.run(['bash', str(module / 'deploy.sh'), 'macos'], env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('Reused published bridge', result.stdout)
        self.assertEqual((self.directory / 'reused/osx-aarch64-cpu.tar.gz').read_bytes(), archive.read_bytes())

    def test_secret_migration_preserves_payloads_and_merges_iam_on_retry(self):
        state = self.directory / 'state'
        state.mkdir()
        self.env.update(CLOUDSDK_CORE_ACCOUNT='test-service-account', MIGRATE_STATE=str(state))
        self.executable('gcloud', '''
import json, os, pathlib, sys
args = sys.argv[1:]
state = pathlib.Path(os.environ['MIGRATE_STATE'])
if args[:2] == ['secrets', 'list']:
    for secret in state.glob('*.exists'):
        print(secret.name.removesuffix('.exists'))
elif args[:3] == ['secrets', 'versions', 'access']:
    name = next(arg.split('=', 1)[1] for arg in args if arg.startswith('--secret='))
    output = next(arg.split('=', 1)[1] for arg in args if arg.startswith('--out-file='))
    data = (state / name).read_bytes() if name.startswith('ifed-') else b'private-test-payload'
    pathlib.Path(output).write_bytes(data)
elif args[:2] == ['secrets', 'create']:
    (state / (args[2] + '.exists')).touch()
elif args[:3] == ['secrets', 'versions', 'list']:
    if (state / args[3]).exists(): print('enabled')
elif args[:3] == ['secrets', 'versions', 'add']:
    source = next(arg.split('=', 1)[1] for arg in args if arg.startswith('--data-file='))
    (state / args[3]).write_bytes(pathlib.Path(source).read_bytes())
    count = state / (args[3] + '.add-count')
    count.write_text(str(int(count.read_text()) + 1 if count.exists() else 1))
elif args[:2] == ['secrets', 'get-iam-policy']:
    member = 'serviceAccount:new' if args[2].startswith('ifed-') else 'serviceAccount:legacy'
    print(json.dumps({'bindings': [{'role': 'roles/secretmanager.secretAccessor', 'members': [member]}]}))
elif args[:2] == ['secrets', 'set-iam-policy']:
    policy = json.loads(pathlib.Path(args[3]).read_text())
    assert set(policy['bindings'][0]['members']) == {'serviceAccount:new', 'serviceAccount:legacy'}
    (state / (args[2] + '.policy')).write_text(json.dumps(policy))
else:
    raise SystemExit('unexpected gcloud call: ' + repr(args))
''')
        command = ['bash', str(ROOT / 'script/infra/migrate-secret-names.sh')]
        for attempt in range(2):
            result = subprocess.run(command, env=self.env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.count('retained'), 4)
            self.assertNotIn('private-test-payload', result.stdout + result.stderr)
        for env in ('stgn', 'prod'):
            for component in ('temporal-postgres-password', 'grafana-admin'):
                name = f'ifed-{env}-{component}'
                self.assertEqual((state / name).read_bytes(), b'private-test-payload')
                self.assertEqual((state / (name + '.add-count')).read_text(), '1')
                self.assertTrue((state / (name + '.policy')).exists())
        (state / 'ifed-stgn-grafana-admin').write_bytes(b'different')
        result = subprocess.run(command, env=self.env, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('different payload', result.stderr)
        self.assertEqual((state / 'ifed-stgn-grafana-admin').read_bytes(), b'different')

    def test_invalid_bridge_checksum_stops_before_uploads(self):
        (self.directory / 'bridge-version.txt').write_text('12345678')
        archive = self.directory / 'linux-x86_64-cpu.tar.gz'
        archive.write_bytes(b'candidate')
        Path(str(archive) + '.sha256').write_text('0' * 64)
        for name in ['gsutil', 'curl']:
            self.recorder(name)
        result = subprocess.run(['bash', str(ROOT / 'script/ci/bridge-artifacts.sh'), 'stage', str(self.directory)],
                                env=self.env, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('checksum mismatch', result.stderr)
        self.assertEqual(self.commands(), [])

    def test_publication_refuses_to_overwrite_existing_bridge(self):
        (self.directory / 'bridge-version.txt').write_text('12345678')
        archive = self.directory / 'linux-x86_64-cpu.tar.gz'
        archive.write_bytes(b'candidate')
        Path(str(archive) + '.sha256').write_text(hashlib.sha256(archive.read_bytes()).hexdigest())
        self.executable('curl', '''
import sys
if '--head' in sys.argv: print('200', end='')
elif '-T' in sys.argv: raise SystemExit('unexpected upload')
else: print('0' * 64)
''')
        result = subprocess.run(['bash', str(ROOT / 'script/ci/bridge-artifacts.sh'), 'publish', str(self.directory)],
                                env=self.env, capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('immutable', result.stderr)

    def test_publication_uses_candidate_bytes_without_rebuilding(self):
        (self.directory / 'bridge-version.txt').write_text('12345678')
        archive = self.directory / 'linux-x86_64-cpu.tar.gz'
        archive.write_bytes(b'candidate')
        Path(str(archive) + '.sha256').write_text(hashlib.sha256(archive.read_bytes()).hexdigest())
        self.executable('curl', '''
import json, os, sys
if '--head' in sys.argv:
    print('404', end='')
else:
    with open(os.environ['COMMAND_LOG'], 'a') as log: log.write(json.dumps(sys.argv) + '\\n')
''')
        self.env['FEDOR_PUBLISH_TOKEN'] = 'test-credential'
        result = subprocess.run(['bash', str(ROOT / 'script/ci/bridge-artifacts.sh'), 'publish', str(self.directory)],
                                env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(self.commands()), 2)
        self.assertIn(str(archive), self.commands()[0])
        self.assertNotIn('test-credential', json.dumps(self.commands()))


if __name__ == '__main__':
    unittest.main()
