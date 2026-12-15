"""CORE-001/002/ORG-001：只创建可销毁的临时库，不接受已有数据库作为输入。"""
from pathlib import Path
import os,sys,subprocess,secrets,json,uuid,shutil,time
ROOT=Path(__file__).resolve().parents[2]
targeted_backend=next((a.split('=',1)[1] for a in sys.argv[1:] if a.startswith('--backend-test=')),None)
if targeted_backend and not __import__('re').fullmatch(r'[A-Za-z0-9_,]+',targeted_backend):raise SystemExit('--backend-test 仅接受测试类名列表')
sys.path.insert(0,str(ROOT/'tools/verification/core-stack'))
from process_tree import stop_tree
RUN=uuid.uuid4().hex[:12];OUT=ROOT/'.local/engineering'/RUN;OUT.mkdir(parents=True)
env=dict(os.environ)
java=env.get('JAVA_HOME','')
if not (Path(java)/'bin/java.exe' if os.name=='nt' else Path(java)/'bin/java').exists():raise SystemExit('请先配置 JDK 25 的 JAVA_HOME')
env['MAVEN_USER_HOME']=str(ROOT/'.local/maven')
for name in ['ADMIN','APP','IDENTITY','SESSION','AUDIT','SCHEDULER','PLATFORM']:env['TS_'+name+'_PASSWORD']=secrets.token_urlsafe(30)
private=[v for k,v in env.items() if k.startswith('TS_') and k.endswith('_PASSWORD')]
def safe(s):
 for v in private:s=s.replace(v,'[REDACTED]')
 return s
docker=shutil.which('docker') or str(Path(env.get('LOCALAPPDATA',''))/'Programs/DockerDesktop/resources/bin/docker.exe')
def capture(args):
 p=subprocess.run(args,env=env,capture_output=True,text=True,encoding='utf-8',errors='replace',timeout=60)
 if p.returncode:raise RuntimeError(safe(p.stderr[-2000:]))
 return p.stdout.strip()
# 单步硬超时：前端 test 在 2 worker 下实测 934 秒（72 文件 354 例），固定 900 秒会按超时杀掉进程，
# 日志里只剩半截用例、看不出是超时而非用例失败。这里按步骤给预算，并把超时与失败分开报。
STEP_TIMEOUTS={'frontend-test':2400,'frontend-build':1200,'frontend-install':1200,'verify':1800,'targeted-backend':1800}
# 开发 JVM 在 Windows 上会锁定原 JAR。每次在独立快照中编译、测试及生成契约。
BUILD=OUT/'backend'
def step(label,args,cwd=BUILD):
 print('['+label+']',flush=True)
 import threading
 with (OUT/(label+'.log')).open('w',encoding='utf-8') as log:
  p=subprocess.Popen(args,cwd=cwd,env=env,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,encoding='utf-8',errors='replace',start_new_session=os.name!='nt')
  timeout=STEP_TIMEOUTS.get(label,900);timed_out=threading.Event()
  def kill():timed_out.set();stop_tree(p)
  timer=threading.Timer(timeout,kill);timer.start()
  try:
   for line in p.stdout:
    line=safe(line);log.write(line)
    if any(x in line for x in ['BUILD SUCCESS','BUILD FAILURE','[ERROR]','Tests run:','built in']):print(line.strip(),flush=True)
   code=p.wait()
  finally:timer.cancel();stop_tree(p)
 if code:raise RuntimeError(label+(' 超过 %d 秒被终止'%timeout if timed_out.is_set() else ' failed')+'; log: '+str(OUT/(label+'.log')))
mvn=[str(ROOT/'backend'/('mvnw.cmd' if os.name=='nt' else 'mvnw')),'-B','-ntp','-s',str(ROOT/'backend/.mvn/settings.xml'),'-gs',str(ROOT/'backend/.mvn/settings.xml'),'-Dmaven.repo.local='+str(ROOT/'.local/maven/repository')]
container=None;report={'run_id':RUN,'status':'running','task':f'targeted-backend:{targeted_backend}' if targeted_backend else 'CORE-001/CORE-002/ORG-001/ORG-002'}
try:
 report['java']=capture([str(Path(java)/'bin'/('java.exe' if os.name=='nt' else 'java')),'--version'])
 if '25.' not in report['java'].splitlines()[0]:raise RuntimeError('正式工程要求 JDK 25')
 step('progress',[sys.executable,'-X','utf8',str(ROOT/'tools/progress/build.py'),'--check'],cwd=ROOT)
 if '--format' in sys.argv:step('format-apply',mvn+['spotless:apply'],cwd=ROOT/'backend')
 shutil.copytree(ROOT/'backend',BUILD,ignore=shutil.ignore_patterns('target'))
 context=capture([docker,'context','show']);env['DOCKER_HOST']=capture([docker,'context','inspect',context,'--format','{{.Endpoints.docker.Host}}'])
 image='postgres@sha256:979bccfde35445db618c65107d27d08c6c21339d8dc3ad4c830c6633947be0e4';env['TS_POSTGRES_IMAGE']=image
 env['POSTGRES_PASSWORD']=env['TS_ADMIN_PASSWORD'];env['POSTGRES_DB']='teraschool_test'
 container=capture([docker,'run','-d','--rm','--name','teraschool-engineering-'+RUN,'--label','org.teraschool.engineering='+RUN,'-e','POSTGRES_PASSWORD','-e','POSTGRES_DB','-p','127.0.0.1::5432',image,'-c','max_connections=300'])
 details=json.loads(capture([docker,'inspect',container]))[0];port=details['NetworkSettings']['Ports']['5432/tcp'][0]['HostPort'];env['TS_JDBC_URL']='jdbc:postgresql://127.0.0.1:'+port+'/teraschool_test'
 for attempt in range(40):
  try:capture([docker,'exec',container,'pg_isready','-h','127.0.0.1','-U','postgres']);break
  except RuntimeError:time.sleep(1)
 else:raise RuntimeError('PG 未就绪')
 # SQL 通过 stdin 传递，不在命令行或日志中输出随机口令。
 roles='\n'.join("CREATE ROLE ts_"+kind+" LOGIN PASSWORD '"+env['TS_'+kind.upper()+'_PASSWORD']+"' NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;" for kind in ['app','identity','session','audit','scheduler','platform'])
 p=subprocess.run([docker,'exec','-i',container,'psql','-v','ON_ERROR_STOP=1','-U','postgres','-d','teraschool_test'],input=roles,text=True,capture_output=True,env=env)
 if p.returncode:raise RuntimeError(safe(p.stderr))
 step('extract',[sys.executable,str(ROOT/'tools/migration/extract_legacy.py'),'--self-check'],cwd=ROOT);step('clean',mvn+['clean']);step('migration',mvn+['-N','flyway:migrate']);step('codegen',mvn+['-N','jooq-codegen:generate']);step('format',mvn+['spotless:check'])
 if targeted_backend:
  step('targeted-backend',mvn+['-pl','applications/server','-am','-Dtest='+targeted_backend,'-Dsurefire.failIfNoSpecifiedTests=false','test'])
 else:step('verify',mvn+['verify'])
 import xml.etree.ElementTree as ET
 suites=[ET.parse(p).getroot() for p in (BUILD/'applications/server/target/surefire-reports').glob('TEST-*.xml')]
 if not suites or any(int(s.get('failures','0'))+int(s.get('errors','0'))+int(s.get('skipped','0')) for s in suites):raise RuntimeError('测试必须执行且不可失败/跳过')
 report['tests']=sum(int(s.get('tests','0')) for s in suites)
 if not targeted_backend:
  spec=BUILD/'applications/server/target/openapi.json'
  report['paths']=len(json.loads(spec.read_text(encoding='utf8'))['paths'])
  if not report['paths']:raise RuntimeError('OpenAPI 未导出任何路径')
  # 兼容 pnpm run generate；测试 fork 从不写工作区，完整验证后才原子发布。
  published=ROOT/'backend/applications/server/target/openapi.json'
  published.parent.mkdir(parents=True,exist_ok=True)
  staging=published.with_suffix('.'+RUN+'.tmp')
  shutil.copyfile(spec,staging)
  staging.replace(published)
 if not targeted_backend and '--backend-only' not in sys.argv:
  pnpm=shutil.which('pnpm.cmd' if os.name=='nt' else 'pnpm')
  if not pnpm:raise RuntimeError('需要 pnpm 11.23.0')
  frontend=ROOT/'frontend'
  step('frontend-install',[pnpm,'install','--frozen-lockfile','--ignore-scripts','--strict-peer-dependencies','--store-dir',str(ROOT/'.local/pnpm-store')],frontend)
  step('frontend-generate',[pnpm,'exec','openapi-typescript',str(spec),'-o','src/shared/generated/api.ts'],frontend)
  for label in ['typecheck','lint','format:check','test','build']:step('frontend-'+label.replace(':','-'),[pnpm,'run',label],frontend)
 report['status']='passed'
except BaseException as e:report['error']=safe(str(e));report['status']='failed';raise
finally:
 if container:
  try:capture([docker,'stop',container]);report['container_removed']=True
  except Exception:report['container_removed']=False
 (OUT/'result.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8');print(str(OUT/'result.json'),flush=True)
