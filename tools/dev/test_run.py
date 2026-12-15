"""本地启动工具的进程、互斥和秘密输出回归；不连接Docker或业务库。"""
from contextlib import ExitStack, redirect_stdout
import importlib.util
import io
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import json
import migrate_wsl as migration
from unittest.mock import patch, Mock

spec = importlib.util.spec_from_file_location('local_dev', Path(__file__).with_name('run.py'))
dev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dev)


def local_os(name):
    # 只模拟启动模块的平台分支，避免改变 pathlib 在宿主系统上的路径类型。
    proxy = Mock(wraps=dev.os)
    proxy.name = name
    proxy.environ = dev.os.environ
    return patch.object(dev, 'os', proxy)


class LocalDevTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(dir=dev.ROOT / '.local')
        self.local = Path(self.directory.name)
        self.patch = patch.object(dev, 'LOCAL', self.local)
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.directory.cleanup()

    def import_source(self):
        source = self.local / 'source'
        source.mkdir()
        passwords = {key: 'fixture-' + key for key, _ in dev.ROLE_CREDENTIALS}
        passwords['login'] = 'fixture-login'
        state = {'workspace': 'windows-workspace-fixture', 'environment_id': 'environment-fixture',
                 'settings': dev.SETTINGS, 'passwords': passwords}
        dev.write_json(source / 'environment.json', state)
        (source / 'accounts.txt').write_text('源账号说明，不打印秘密\n', encoding='utf-8')
        (source / 'mail-credential-key.json').write_text('{"version":1,"key":"fixture"}\n', encoding='utf-8')
        (source / 'storage.json').write_text('{"endpoint":"fixture"}\n', encoding='utf-8')
        # 这些文件即使存在于源目录也不得进入目标状态。
        (source / 'running.json').write_text('{"should":"not-copy"}', encoding='utf-8')
        (source / 'build.json').write_text('{"should":"not-copy"}', encoding='utf-8')
        (source / 'backend.log').write_text('should not copy', encoding='utf-8')
        return source, state

    def test_wsl_management_uses_wsl_exe_and_shared_root_prefix(self):
        self.enterContext(local_os('posix'))
        with patch.dict(dev.os.environ, {'WSL_DISTRO_NAME': dev.SETTINGS['wsl_distribution']}):
            argv = dev.wsl_args('psql', '-X', '-qAt', '-d', 'postgres')
        self.assertEqual(argv, ['wsl.exe', '-d', dev.SETTINGS['wsl_distribution'], '-u', 'root', '--',
                                'runuser', '-u', 'postgres', '--', 'psql', '--host=/var/run/postgresql',
                                '-X', '-qAt', '-d', 'postgres'])
        with patch.object(dev, 'command') as command, patch.dict(
                dev.os.environ, {'WSL_DISTRO_NAME': dev.SETTINGS['wsl_distribution']}):
            dev.start_wsl_service({'passwords': {}})
        command.assert_called_once_with(
            ['wsl.exe', '-d', dev.SETTINGS['wsl_distribution'], '-u', 'root', '--',
             'systemctl', 'start', 'postgresql'], {'passwords': {}}, timeout=60)

    def test_windows_management_keeps_wsl_and_does_not_require_wsl_distro_name(self):
        with local_os('nt'), patch.dict(dev.os.environ, {}, clear=False):
            argv = dev.wsl_args('psql', '-X')
        self.assertEqual(argv[:7], ['wsl', '-d', dev.SETTINGS['wsl_distribution'], '-u', 'root', '--', 'runuser'])
        self.assertEqual(argv[7:], ['-u', 'postgres', '--', 'psql', '--host=/var/run/postgresql', '-X'])

    def test_wsl_rejects_other_distribution_before_management_command(self):
        self.enterContext(local_os('posix'))
        with patch.dict(dev.os.environ, {'WSL_DISTRO_NAME': 'Debian'}):
            with self.assertRaisesRegex(RuntimeError, '发行版'):
                dev.wsl_args('psql', '-X')

    def test_wsl_prefers_corepack_and_rejects_windows_appdata_pnpm(self):
        windows_pnpm = '/mnt/c/Users/fixture/AppData/Roaming/npm/pnpm'
        with local_os('posix'), patch.object(
                dev.shutil, 'which', side_effect=lambda name: {
                    'corepack': '/usr/bin/corepack', 'pnpm': windows_pnpm}.get(name)):
            self.assertEqual(dev.pnpm_tool(), ['corepack', 'pnpm'])
        with local_os('posix'), patch.object(
                dev.shutil, 'which', side_effect=lambda name: windows_pnpm if name == 'pnpm' else None):
            with self.assertRaisesRegex(RuntimeError, '原生 pnpm'):
                dev.pnpm_tool()

    def test_java_accepts_openjdk_25_version_lines_and_reports_oserror(self):
        jdk = self.local / 'jdk'
        (jdk / 'bin').mkdir(parents=True)
        (jdk / 'bin/java').write_text('', encoding='utf-8')
        with local_os('posix'), patch.dict(dev.os.environ, {'JAVA_HOME': str(jdk)}):
            for output in ['openjdk version "25" 2025-09-16',
                           'openjdk version "25.0.1" 2025-10-21',
                           'openjdk 25.0.9']:
                with patch.object(dev, 'command', return_value=output):
                    self.assertEqual(dev.java_tool(), str(jdk / 'bin/java'))
            with patch.object(dev, 'command', side_effect=OSError('missing')):
                with self.assertRaisesRegex(RuntimeError, '无法运行 Java 25'):
                    dev.java_tool()
            with patch.object(dev, 'command', return_value='openjdk version "21.0.5" 2024-10-15'):
                with self.assertRaisesRegex(RuntimeError, '不是 JDK 25'):
                    dev.java_tool()

    def test_import_preserves_matching_state_and_copies_only_known_files(self):
        source, original = self.import_source()
        state_path = self.local / 'environment.json'
        with patch.object(dev, 'STATE', state_path), patch.object(dev, 'assert_wsl_database') as check:
            output = io.StringIO()
            with redirect_stdout(output):
                imported = dev.import_state(source)
        self.assertEqual(imported['workspace'], dev.WORKSPACE)
        self.assertEqual(imported['environment_id'], 'environment-fixture')
        self.assertEqual(imported['settings'], dev.SETTINGS)
        self.assertEqual(imported['passwords'], original['passwords'])
        self.assertEqual(json.loads(state_path.read_text(encoding='utf-8')), imported)
        self.assertEqual((self.local / 'accounts.txt').read_bytes(),
                         (source / 'accounts.txt').read_bytes())
        self.assertEqual((self.local / 'mail-credential-key.json').read_bytes(),
                         (source / 'mail-credential-key.json').read_bytes())
        self.assertEqual((self.local / 'storage.json').read_bytes(),
                         (source / 'storage.json').read_bytes())
        for name in ['running.json', 'build.json', 'backend.log']:
            self.assertFalse((self.local / name).exists())
        self.assertEqual(json.loads((source / 'environment.json').read_text())['workspace'],
                         'windows-workspace-fixture')
        check.assert_called_once_with(imported, start_service=True)
        self.assertEqual(check.call_args.args[0]['environment_id'], 'environment-fixture')
        self.assertNotIn('fixture-login', output.getvalue())

    def test_import_refuses_foreign_database_marker_without_writing(self):
        source, _ = self.import_source()
        state_path = self.local / 'environment.json'
        with patch.object(dev, 'STATE', state_path), \
                patch.object(dev, 'assert_wsl_database', side_effect=RuntimeError('WSL项目库标记不匹配')):
            with self.assertRaisesRegex(RuntimeError, '标记不匹配'):
                dev.import_state(source)
        self.assertFalse(state_path.exists())
        self.assertFalse((self.local / 'accounts.txt').exists())
        self.assertFalse((self.local / 'mail-credential-key.json').exists())

    def test_import_reports_connection_error_after_one_service_start(self):
        source, _ = self.import_source()
        state_path = self.local / 'environment.json'
        with patch.object(dev, 'STATE', state_path), \
                patch.object(dev, 'wsl_admin', side_effect=RuntimeError('连接失败')) as admin, \
                patch.object(dev, 'start_wsl_service') as start:
            with self.assertRaisesRegex(RuntimeError, '连接失败'):
                dev.import_state(source)
        self.assertEqual(admin.call_count, 2)
        start.assert_called_once()
        self.assertFalse(state_path.exists())

    def test_import_refuses_settings_mismatch_before_database_check(self):
        source, original = self.import_source()
        dev.write_json(source / 'environment.json',
                       dict(original, settings=dict(dev.SETTINGS, database_port=5433)))
        with patch.object(dev, 'STATE', self.local / 'environment.json'), \
                patch.object(dev, 'assert_wsl_database') as check:
            with self.assertRaisesRegex(RuntimeError, 'settings'):
                dev.import_state(source)
            check.assert_not_called()
        self.assertFalse((self.local / 'environment.json').exists())

    def test_import_refuses_foreign_destination_state_and_files(self):
        source, original = self.import_source()
        state_path = self.local / 'environment.json'
        dev.write_json(state_path, dict(original, workspace=dev.WORKSPACE, environment_id='other-environment'))
        with patch.object(dev, 'STATE', state_path), patch.object(dev, 'assert_wsl_database') as check:
            with self.assertRaisesRegex(RuntimeError, '已有不同'):
                dev.import_state(source)
            check.assert_not_called()
        self.assertEqual(json.loads(state_path.read_text())['environment_id'], 'other-environment')

        state_path.unlink()
        (self.local / 'accounts.txt').write_text('不同内容', encoding='utf-8')
        with patch.object(dev, 'STATE', state_path), patch.object(dev, 'assert_wsl_database') as check:
            with self.assertRaisesRegex(RuntimeError, '不一致'):
                dev.import_state(source)
            check.assert_not_called()
        self.assertFalse(state_path.exists())
        self.assertFalse((self.local / 'mail-credential-key.json').exists())

    def test_import_retries_after_interrupted_identical_file_copy(self):
        source, _ = self.import_source()
        # 模拟上次导入已复制文件但尚未提交 state 时中断。
        for name in ['accounts.txt', 'mail-credential-key.json']:
            (self.local / name).write_bytes((source / name).read_bytes())
        state_path = self.local / 'environment.json'
        with patch.object(dev, 'STATE', state_path), patch.object(dev, 'assert_wsl_database'):
            imported = dev.import_state(source)
        self.assertEqual(json.loads(state_path.read_text()), imported)
        self.assertEqual((self.local / 'accounts.txt').read_bytes(), (source / 'accounts.txt').read_bytes())

    def test_missing_wsl_state_with_existing_database_requires_import(self):
        self.enterContext(local_os('posix'))
        with patch.object(dev, 'operation_lock'), patch.object(dev, 'STATE', self.local / 'missing-environment.json'), \
                patch.object(dev, 'private_directory'), \
                patch.object(dev, 'control', return_value=None), \
                patch.object(dev, 'wsl_database_exists', return_value=True), \
                patch.object(dev, 'configuration') as configuration, \
                patch.object(sys, 'argv', ['run.py', 'start']):
            with self.assertRaisesRegex(RuntimeError, '--import-state'):
                dev.main()
            configuration.assert_not_called()

    def test_timeout_kills_descendant_and_redacts_output(self):
        # 后代若遗留会写入标记；不是只断言包装进程退出。
        marker = self.local / 'orphan.txt'
        child = "import time;from pathlib import Path;time.sleep(1);Path(" + repr(str(marker)) + ").write_text('orphan')"
        wrapper = "import subprocess,sys,time;print('secret-value',flush=True);subprocess.Popen([sys.executable,'-c'," + repr(child) + "]);time.sleep(30)"
        with self.assertRaisesRegex(RuntimeError, '超时'):
            dev.command([sys.executable, '-c', wrapper], {'passwords': {'test': 'secret-value'}},
                        timeout=0.3, log='timeout.log')
        time.sleep(1.1)
        self.assertFalse(marker.exists())
        self.assertNotIn('secret-value', (self.local / 'timeout.log').read_text())

    def test_stop_does_not_stop_database_during_prepare(self):
        with dev.operation_lock(), patch.object(dev, 'control', return_value=None), \
                patch.object(dev, 'docker') as docker, patch.object(sys, 'argv', ['run.py', 'stop']):
            with self.assertRaisesRegex(RuntimeError, '未停止数据库'):
                dev.main()
            docker.assert_not_called()

    def test_foreign_resource_is_rejected(self):
        with patch.object(dev, 'docker', return_value='docker'), \
                patch.object(dev, 'command', return_value='[{"Labels":{"org.teraschool.dev":"other"}}]'):
            with self.assertRaisesRegex(RuntimeError, '不属于'):
                dev.inspect_owned('volume', 'fixture', {'environment_id': 'ours'})

    def test_wsl_foreign_database_is_rejected_before_project_sql(self):
        with patch.object(dev, 'wsl_admin', return_value='foreign') as admin, \
                patch.object(dev, 'start_wsl_service') as start:
            with self.assertRaisesRegex(RuntimeError, '标记不匹配'):
                dev.sql({'environment_id': 'ours'}, 'DELETE FROM organization.unit')
            self.assertEqual(admin.call_count, 1)
            self.assertNotIn('DELETE', admin.call_args.args[1])
            start.assert_not_called()

    def test_wsl_stop_does_not_touch_shared_database_service(self):
        with patch.object(dev, 'control', return_value=None), patch.object(dev, 'wsl_admin') as admin, \
                patch.object(dev, 'docker') as docker, patch.object(dev, 'command') as command, \
                patch.object(sys, 'argv', ['run.py', 'stop']):
            dev.main()
            admin.assert_not_called()
            docker.assert_not_called()
            command.assert_not_called()

    def test_new_wsl_configuration_does_not_require_docker(self):
        with patch.object(dev, 'STATE', self.local / 'environment.json'), patch.object(dev, 'docker') as docker:
            config = dev.configuration()
            self.assertEqual(config['settings']['database_provider'], 'wsl')
            self.assertNotIn('postgres', config['passwords'])
            docker.assert_not_called()

    def test_mail_key_is_stable_and_wrong_or_missing_key_is_rejected(self):
        with patch.object(dev, 'sql', side_effect=['0', '0', '']):
            first = dev.mail_credential_key({})
        expected = dev.hmac.new(dev.base64.b64decode(first), b'teraschool:employee-email-master-key:v1', dev.hashlib.sha256).hexdigest()
        with patch.object(dev, 'sql', return_value=expected):
            self.assertEqual(dev.mail_credential_key({}), first)
        with patch.object(dev, 'sql', return_value='a' * 64):
            with self.assertRaisesRegex(RuntimeError, '不匹配'):
                dev.mail_credential_key({})
        (self.local / 'mail-credential-key.json').unlink()
        with patch.object(dev, 'sql', side_effect=['0', '1']):
            with self.assertRaisesRegex(RuntimeError, '缺失'):
                dev.mail_credential_key({})

    def test_cached_start_checks_key_before_launch(self):
        fake_jar = self.local / 'server.jar'
        fake_jar.write_text('fixture')
        (self.local / 'application-local.yml').write_text('fixture')
        modules = self.local / 'frontend/node_modules/.modules.yaml'
        modules.parent.mkdir(parents=True)
        modules.write_text('fixture')
        dev.write_json(self.local / 'build.json', {'fingerprint': 'fixture'})
        with patch.object(dev, 'ROOT', self.local), patch.object(dev, 'JAR', fake_jar), \
                patch.object(dev, 'tools', return_value=('java', 'pnpm')), \
                patch.object(dev, 'fingerprint', return_value='fixture'), patch.object(dev, 'ensure_database'), \
                patch.object(dev, 'mail_credential_key', side_effect=RuntimeError('密钥不匹配')), \
                patch.object(dev, 'select_port') as select_port, \
                patch.object(dev.subprocess, 'Popen') as popen:
            with self.assertRaisesRegex(RuntimeError, '密钥不匹配'):
                dev.start({'passwords': {'app': '', 'identity': '', 'session': '', 'audit': ''}})
            popen.assert_not_called()
            select_port.assert_not_called()

    def test_port_selection_skips_occupied_and_reserved_ports(self):
        with socket.socket() as occupied, ExitStack() as probes:
            occupied.bind(('127.0.0.1', 0))
            preferred = occupied.getsockname()[1]
            backend = dev.select_port(probes, preferred)
            frontend = dev.select_port(probes, backend)

        self.assertEqual(len({preferred, backend, frontend}), 3)
        self.assertNotIn(backend, {dev.SETTINGS['backend_port'], dev.SETTINGS['frontend_port']})
        self.assertNotIn(frontend, {dev.SETTINGS['backend_port'], dev.SETTINGS['frontend_port']})
    def test_foreign_wsl_role_is_rejected_without_writes(self):
        with patch.object(dev, 'wsl_admin', side_effect=['18.6', '{"ts_app":"foreign"}']) as admin:
            with self.assertRaisesRegex(RuntimeError, '已有角色不属于'):
                dev.ensure_database({'environment_id': 'ours'})
            self.assertEqual(admin.call_count, 2)
            self.assertTrue(all('SELECT' in call.args[1] for call in admin.call_args_list))

    def test_migration_resumes_prepare_after_state_has_switched(self):
        backups = self.local / 'backups'
        backups.mkdir()
        current = {'workspace': dev.WORKSPACE, 'environment_id': 'ours', 'settings': dev.SETTINGS, 'passwords': {'audit': 'fixture', 'scheduler': 'scheduler-fixture'}}
        source = dict(current, settings={'container_name': 'fixture-old'})
        state = self.local / 'environment.json'
        dev.write_json(state, current)
        dev.write_json(backups / 'docker-environment.json', source)
        dev.write_json(backups / 'wsl-migration-progress.json', {
            'environment_id': 'ours', 'data_verified': True, 'tables': {'fixture': {'count': 1}}})
        with patch.object(migration, 'dev', dev), patch.object(dev, 'STATE', state), \
                patch.object(dev, 'control', return_value=None), patch.object(dev, 'prepare') as prepare, \
                patch.object(dev, 'inspect_owned'), patch.object(dev, 'docker', return_value='docker'), \
                patch.object(dev, 'command') as command:
            migration.migrate()
            # 续做的准备沿用同一环境，只补齐缺失的角色口令，不重造环境。
            prepared = prepare.call_args.args[0]
            self.assertEqual(prepared['environment_id'], current['environment_id'])
            self.assertEqual(prepared['passwords']['audit'], 'fixture')
            self.assertEqual(prepared['passwords']['scheduler'], 'scheduler-fixture')
            self.assertTrue(prepared['passwords']['platform'])
            command.assert_called_once_with(['docker', 'stop', 'fixture-old'], source)
        self.assertEqual(json.loads((backups / 'wsl-migration-result.json').read_text())['status'], 'passed')

    def test_failed_vectordb_backup_never_drops_database(self):
        with patch.object(migration, 'dev', dev), patch.object(dev, 'wsl_admin', side_effect=['1','0']) as admin, \
                patch.object(migration, 'binary_command', side_effect=RuntimeError('backup failed')):
            with self.assertRaisesRegex(RuntimeError, 'backup failed'):
                migration.delete_unused_vectordb({})
            self.assertFalse(any('DROP' in call.args[1] for call in admin.call_args_list))

    def test_audit_credential_upgrade_preserves_existing_passwords(self):
        state = self.local / 'environment.json'
        dev.write_json(state, {'workspace': dev.WORKSPACE, 'environment_id': 'ours',
            'settings': dev.SETTINGS, 'passwords': {'login': 'existing-fixture', 'app': 'existing-app'}})
        with patch.object(dev, 'STATE', state):
            first = dev.configuration()
            second = dev.configuration()
        self.assertEqual(first, second)
        self.assertEqual(first['passwords']['login'], 'existing-fixture')
        self.assertEqual(first['passwords']['app'], 'existing-app')
        self.assertTrue(first['passwords']['audit'])
        self.assertTrue(first['passwords']['scheduler'])
        self.assertTrue(first['passwords']['platform'])

    def test_legacy_state_gains_platform_credential_and_creates_its_role(self):
        # 旧状态没有 platform 口令时曾直接 KeyError，本地启动停在第一步。
        state = self.local / 'environment.json'
        dev.write_json(state, {'workspace': dev.WORKSPACE, 'environment_id': 'ours',
            'settings': dev.SETTINGS, 'passwords': {key: 'fixture'
            for key, _ in dev.ROLE_CREDENTIALS if key != 'platform'}})
        with patch.object(dev, 'STATE', state):
            config = dev.configuration()
            self.assertTrue(config['passwords']['platform'])
            self.assertEqual(config, dev.configuration())
        writes = []

        def admin(_, text, database='postgres'):
            if 'server_version' in text:
                return '18.6'
            if 'rolname IN' in text:
                return '{}'
            if "datname='teraschool_dev'" in text:
                return '1' if 'count(*)' in text else dev.database_marker(config)
            writes.append(text)
            return ''

        with patch.object(dev, 'wsl_admin', side_effect=admin):
            dev.ensure_database(config)
        created = 'CREATE ROLE ts_platform LOGIN PASSWORD ' + dev.literal(config['passwords']['platform'])
        self.assertTrue(any(created in text for text in writes))

    def test_reset_demo_refuses_while_services_are_running(self):
        # 运行中的进程会占住连接，强行重建只会留下半截状态，必须拒绝。
        with patch.object(dev, 'control', return_value={'urls': {}}), patch.object(dev, 'wsl_admin') as admin:
            with self.assertRaisesRegex(RuntimeError, '正在运行'):
                dev.reset_demo({'environment_id': 'ours', 'passwords': {'migrator': 'fixture', 'login': 'fixture'}})
            admin.assert_not_called()

    def test_reset_demo_requires_explicit_confirmation(self):
        with patch.object(sys, 'argv', ['run.py', 'reset-demo']), patch.object(dev, 'reset_demo') as reset:
            with self.assertRaises(SystemExit):
                dev.main()
            reset.assert_not_called()

    def test_reset_demo_rebuilds_only_marked_project_database_then_migrates_and_seeds(self):
        config = {'environment_id': 'ours', 'passwords': {'migrator': 'fixture', 'login': 'fixture'}}
        writes = []
        with patch.object(dev, 'control', return_value=None), \
                patch.object(dev, 'ensure_database') as ensure, \
                patch.object(dev, 'tools', return_value=('java', 'pnpm')), \
                patch.object(dev, 'wsl_admin', side_effect=lambda _, text, database='postgres': writes.append(text) or ''), \
                patch.object(dev, 'assert_wsl_database') as marker, \
                patch.object(dev, 'command') as command, \
                patch.object(dev, 'sql') as sql, \
                patch.object(dev, 'write_runtime_config') as runtime:
            dev.reset_demo(config)
        ensure.assert_called_once_with(config)
        # 只重建带本工程标记的库，标记与授权在重建后立刻补回。
        self.assertIn('DROP DATABASE teraschool_dev WITH (FORCE)', writes[0])
        self.assertIn('CREATE DATABASE teraschool_dev OWNER ts_migrator', writes[0])
        self.assertIn(dev.database_marker(config), writes[0])
        self.assertIn('GRANT CONNECT ON DATABASE teraschool_dev', writes[1])
        marker.assert_called_once_with(config)
        # 复位只重跑迁移与种子，不重编译后端，也不重新安装前端依赖。
        self.assertIn('flyway:migrate', command.call_args.args[0])
        self.assertEqual(command.call_args.kwargs['cwd'], dev.ROOT / 'backend')
        self.assertEqual(command.call_args.kwargs['log'], 'reset-migration.log')
        seeded = sql.call_args.args[1]
        self.assertIn('seed_history', seeded)
        self.assertNotIn('@@LOGIN_PASSWORD@@', seeded)
        runtime.assert_called_once_with(config)


if __name__ == '__main__':
    unittest.main()
