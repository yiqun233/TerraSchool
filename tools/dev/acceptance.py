"""仅供本机的合成验收环境。没有外部数据库参数，不复用开发状态。"""
import argparse
import base64
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import subprocess
import time
from tempfile import TemporaryDirectory

import run as dev

ROOT = dev.ROOT
HOME = ROOT / '.local/acceptance'
STATE = HOME / 'state.json'
IMAGE = 'postgres@sha256:979bccfde35445db618c65107d27d08c6c21339d8dc3ad4c830c6633947be0e4'
ROLES = ('app', 'identity', 'session', 'audit', 'scheduler', 'platform')
DB = 'teraschool_acceptance'
API = 'http://127.0.0.1:18082'
WEB = 'http://localhost:15174'


def docker(*args, data=None, env=None):
    proc = subprocess.run(['docker', *args], input=data, capture_output=True, env=env,
                          encoding='utf8', errors='replace', timeout=120)
    if proc.returncode:
        # PostgreSQL 报错可能包含 SQL 原文，只报告错误类别。
        if data:
            raise RuntimeError('验收 SQL 执行失败，已隐藏包含凭据的数据库上下文')
        raise RuntimeError(proc.stderr[:240])
    return proc.stdout.strip()


def sql(cfg, statement):
    return docker('exec', '-i', cfg['id'], 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1',
                  '-U', 'postgres', '-d', DB, data=statement)


def owned(cfg):
    info = json.loads(docker('inspect', cfg['id']))[0]
    if info['Config']['Labels'].get('teraschool.acceptance') != cfg['tag'] or info['Id'] != cfg['id']:
        raise RuntimeError('数据库归属不匹配')
    return info['State']['Running']


def prepare_db():
    if not STATE.exists():
        cfg = dict(tag=secrets.token_hex(16), key=base64.b64encode(secrets.token_bytes(32)).decode(),
                   passwords={k: secrets.token_urlsafe(28) for k in ('admin', *ROLES)})
        cfg['id'] = docker('run', '-d', '--label', 'teraschool.acceptance=' + cfg['tag'],
                           '-p', '127.0.0.1::5432', '-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_DB',
                           IMAGE, env=dict(os.environ, POSTGRES_PASSWORD=cfg['passwords']['admin'], POSTGRES_DB=DB))
        dev.write_private_json(STATE, cfg)
    cfg = json.loads(STATE.read_text(encoding='utf8'))
    if not owned(cfg):
        docker('start', cfg['id'])
    for _ in range(60):
        try:
            docker('exec', cfg['id'], 'pg_isready', '-U', 'postgres', '-h', '127.0.0.1', '-d', DB)
            break
        except RuntimeError:
            time.sleep(1)
    else:
        raise RuntimeError('验收数据库未就绪')
    port = docker('port', cfg['id'], '5432/tcp')
    if not re.fullmatch(r'127\.0\.0\.1:\d+', port):
        raise RuntimeError('数据库必须仅绑定回环地址')
    cfg['url'] = 'jdbc:postgresql://' + port + '/' + DB
    if not sql(cfg, "select 1 from pg_roles where rolname='ts_app'"):
        sql(cfg, 'BEGIN;\n' + '\n'.join(
            f"CREATE ROLE ts_{k} LOGIN PASSWORD '{cfg['passwords'][k]}' NOSUPERUSER NOBYPASSRLS;"
            for k in ROLES) + '\nCOMMIT;')
    return cfg


def build(cfg):
    # 只在独立快照中编译，运行中的 JAR 与 Maven clean 互不影响。
    with TemporaryDirectory(dir=HOME) as folder:
        work = Path(folder) / 'backend'
        shutil.copytree(ROOT / 'backend', work, ignore=shutil.ignore_patterns('target'))
        package(cfg, work)
    build_web()


def package(cfg, work):
    env = dict(os.environ, MAVEN_USER_HOME=str(ROOT / '.local/maven'), TS_JDBC_URL=cfg['url'],
               TS_ADMIN_PASSWORD=cfg['passwords']['admin'])
    mvn = [a for a in dev.maven_base(dev.java_tool()) if not a.startswith('-Dmigration.user=')]
    with (HOME / 'build.log').open('w', encoding='utf8') as log:
        for goals in [['-N','flyway:migrate'], ['-N','jooq-codegen:generate'], ['-DskipTests','package']]:
            print(goals[-1], flush=True)
            subprocess.run(mvn + goals, cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
    shutil.copy2(work / 'applications/server/target' / dev.JAR.name, HOME / 'server.jar')


def build_web():
    with (HOME / 'web-build.log').open('w', encoding='utf8') as log:
        subprocess.run(['node', 'node_modules/vite/bin/vite.js', 'build', '--outDir', str(HOME / 'dist'),
                        '--emptyOutDir'], cwd=ROOT / 'frontend', stdout=log, stderr=subprocess.STDOUT,
                       env=dict(os.environ, VITE_APP_ENV='preview'), check=True)


def templates():
    # 与产品起始模板逐项一致；格式改变或动作缺失时拒绝播种。
    src = ROOT / 'backend/modules/identity/src/main/java/org/teraschool/identity/api/StartingRoleTemplates.java'
    result = {}
    for block in src.read_text(encoding='utf8').split('new Template(')[1:]:
        code, name = re.findall(r'"([^"]+)"', block)[:2]
        raw = block.split('List.of(', 1)[1].split(')', 1)[0]
        if not re.fullmatch(r'[\s,"A-Z_0-9]+', raw):
            raise ValueError(code)
        result[code] = (name, re.findall(r'"([A-Z_0-9]+)"', raw))
    if len(result) != 10 or any(not a for _, a in result.values()):
        raise ValueError('请核对当前版本岗位模板')
    result['PRINCIPAL'] = ('校长', 'ORGANIZATION_READ REPORT_READ FINANCE_REPORT_READ APPROVAL_READ APPROVAL_DECIDE TEAM_SUMMARY_READ STUDENT_READ TEACHING_READ ENROLLMENT_READ'.split())
    # 仅验收库总部使用，避免把专项资金权限带入产品默认岗位。
    reads = 'ORGANIZATION_READ STUDENT_READ ENROLLMENT_READ FUNDS_READ REFUND_READ'.split()
    result['REFUND_EXECUTOR'] = ('退款执行员', reads + ['REFUND_EXECUTE'])
    result['REFUND_CHECKER'] = ('退款核实员', reads + ['REFUND_PAY', 'REFUND_RECONCILE', 'REFUND_CANCEL'])
    return result


def seed(cfg):
    accounts = HOME / 'accounts.txt'
    if sql(cfg, "select to_regclass('dev.acceptance_ready') is not null") == 't':
        if not accounts.exists():
            raise RuntimeError('验收账号文件缺失，请恢复本机备份')
        return
    if sql(cfg, 'select count(*) from identity.tenant') != '0':
        raise RuntimeError('非空数据库，拒绝覆盖')
    def pwd():
        return secrets.token_urlsafe(18)
    logins = {'local-admin': ('跨校维护', pwd()), 'local-reader': ('只读', pwd())}
    rows = []
    for code, (name, actions) in templates().items():
        login = 'qa-' + code.removeprefix('START_').lower().replace('_', '-')
        logins[login] = (name, pwd())
        rows.append('(' + ','.join(map(dev.literal, (code, name, login, logins[login][1], ' '.join(actions)))) + ')')
    for login, label in [('qa-student','学员'), ('qa-guardian','家长'), ('qa-ops','平台运营')]:
        logins[login] = (label, pwd())
    source = (ROOT / 'tools/dev/seed.sql').read_text(encoding='utf8')
    for login in ('local-admin','local-reader'):
        source = source.replace('@@LOGIN_PASSWORD@@', dev.literal(logins[login][1]), 1)
    extra = (ROOT / 'tools/dev/acceptance.sql').read_text(encoding='utf8').replace('@@ROLES@@', ',\n'.join(rows))
    for login in ('qa-student','qa-guardian','qa-ops'):
        extra = extra.replace('@@' + login + '@@', dev.literal(logins[login][1]))
    listing = ''.join(f'{name}\t{login}\t{password}\n' for login,(name,password) in logins.items())
    dev.atomic_write_bytes(accounts, listing.encode('utf8'))
    sql(cfg, 'BEGIN;\n' + source + '\n' + extra + '\nCOMMIT;')
    print('已装载', len(logins), '个验收账号')


def serve(cfg):
    config = {'server': {'address':'127.0.0.1','port':18082,'servlet':{'session':{'cookie':{'secure':False}}}},
              'teraschool': {'database': {'url':cfg['url'], **{
                  k: {'username':'ts_'+k,'password':cfg['passwords'][k]} for k in ROLES}},
                  'mail-credentials':{'master-key':cfg['key']}}}
    runtime = HOME / 'application-acceptance.yml'
    dev.write_private_json(runtime, config)
    stop = HOME / 'stop'
    stop.unlink(missing_ok=True)
    children = []
    try:
        for label, cmd, cwd, url in [
            ('server', [dev.java_tool(), '-jar', str(HOME / 'server.jar'),
                        '--spring.config.additional-location=' + runtime.as_uri()], HOME, API+'/api/session/csrf'),
            ('web', ['node','node_modules/vite/bin/vite.js','preview','--host','localhost','--port','15174',
                     '--strictPort','--outDir',str(HOME/'dist')], ROOT / 'frontend', WEB)]:
            env = {k:v for k,v in os.environ.items() if not k.upper().startswith(('SPRING_', 'TERASCHOOL_', 'TS_'))}
            env['TERASCHOOL_BACKEND_URL'] = API
            with (HOME / (label+'.log')).open('w') as out:
                children.append(subprocess.Popen(cmd, cwd=cwd, env=env, stdout=out, stderr=subprocess.STDOUT))
            try:
                dev.wait_http(url, children)
            except RuntimeError:
                raise RuntimeError(f'{label} 启动失败，请查看 {HOME / (label + ".log")}') from None
        print('验收环境已启动', WEB, flush=True)
        while not stop.exists():
            if any(p.poll() is not None for p in children):
                raise RuntimeError('进程退出，查看 .local/acceptance 日志')
            time.sleep(1)
    finally:
        for p in reversed(children):
            if p.poll() is None:
                p.terminate()
                p.wait(timeout=30)
        if owned(cfg):
            docker('stop', cfg['id'])


def main(action):
    dev.LOCAL = HOME
    dev.private_directory()
    if action == 'stop':
        (HOME / 'stop').touch()
        return
    with dev.operation_lock():
        if action == 'web':
            build_web()
            return
        if action == 'start' and (not (HOME / 'server.jar').exists() or not (HOME / 'dist/index.html').exists()):
            raise RuntimeError('请先执行 build')
        if action != 'build' and not STATE.exists():
            raise RuntimeError('缺少验收数据库身份，请先执行 build')
        cfg = prepare_db()
        if action == 'build':
            build(cfg)
            return
        seed(cfg)
        if action == 'start':
            serve(cfg)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('action', choices=['build','web','seed','start','stop'])
    main(parser.parse_args().action)
