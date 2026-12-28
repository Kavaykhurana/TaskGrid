"""Fault injection only against the isolated taskgrid-audit project."""
import audit as a, subprocess as sp,json,time,base64
dc=['docker','compose','-p','taskgrid-audit','-f','compose.yaml','-f','compose.audit.yaml']
def docker(*args):return sp.check_output(dc+list(args),text=True).strip()
def fixture(code):return docker('exec','-T','fixture','python','-c',code)
def publish(payload,properties={}):
    body=json.dumps({'properties':properties,'routing_key':'taskgrid.ready','payload':payload,'payload_encoding':'string'})
    code="import urllib.request,base64; r=urllib.request.Request('http://rabbit:15672/api/exchanges/%2F/amq.default/publish',data="+repr(body.encode())+",headers={'Content-Type':'application/json','Authorization':'Basic '+base64.b64encode(b'taskgrid:local-amqp').decode()}); print(urllib.request.urlopen(r).read().decode())"
    assert json.loads(fixture(code))['routed']
def check(name,ok):
    assert ok,name
    print('PASS',name,flush=True)
a.setup()
f=a.flow([('DELAY',{'ms':10000})],'Crash recovery')
r=a.start(f)
for _ in range(40):
    if a.detail(r)['tasks'][0]['status']=='RUNNING':break
    time.sleep(.25)
check('task running before crash',a.detail(r)['tasks'][0]['status']=='RUNNING')
docker('kill','-s','SIGKILL','worker')
time.sleep(17)
keys=docker('exec','-T','redis','redis-cli','--scan','--pattern','taskgrid:worker:*')
check('worker heartbeat expires after crash',not keys)
docker('start','worker')
result=a.wait(r,75)
check('crashed task recovered with second lease',result['status']=='SUCCEEDED' and result['tasks'][0]['attempts']==2)
publish(json.dumps({'run':r,'node':'0'}),{'timestamp':int(time.time()),'correlation_id':r})
time.sleep(2)
check('duplicate delivery preserves attempts',a.detail(r)['tasks'][0]['attempts']==2)
docker('stop','rabbit')
f=a.flow([('TRANSFORM',{'field':'recovered','value':True})],'Broker recovery')
r=a.start(f)
time.sleep(3)
check('broker outage keeps submitted work',a.detail(r)['status']=='QUEUED')
docker('start','rabbit')
check('broker restart drains persisted work',a.wait(r,90)['status']=='SUCCEEDED')
publish('not-json')
time.sleep(3)
q=json.loads(fixture("import urllib.request,base64,json; r=urllib.request.Request('http://rabbit:15672/api/queues/%2F/taskgrid.dead',headers={'Authorization':'Basic '+base64.b64encode(b'taskgrid:local-amqp').decode()}); print(urllib.request.urlopen(r).read().decode())"))
check('poison delivery reaches dead letter queue',q['messages']>=1)
f=a.flow([('JSON',{'field':'absent'})],'Final failure DLQ')
r=a.start(f);res=a.wait(r)
check('three attempts become final failure',res['status']=='FAILED' and res['tasks'][0]['attempts']==3)
check('rate counters populated',bool(docker('exec','-T','redis','redis-cli','--scan','--pattern','taskgrid:rate:*')))
count=int(docker('exec','-T','mongo','mongosh','taskgrid','--quiet','--eval','db.payloads.countDocuments({})'))
check('successful outputs archived to Mongo',count>=2)
ttl=docker('exec','-T','mongo','mongosh','taskgrid','--quiet','--eval','JSON.stringify(db.payloads.getIndexes())')
check('Mongo retention index configured seven days','604800' in ttl)

docker('stop','redis')
try:
    try:
        a.request('/api/workspaces')
        raise AssertionError('Redis outage admitted traffic')
    except a.urllib.error.HTTPError as e:check('Redis outage rejects admission with 503',e.code==503)
finally:docker('start','redis')
for _ in range(30):
    try:
        a.request('/api/workspaces');break
    except a.urllib.error.HTTPError:time.sleep(.5)
else:raise AssertionError('Redis did not recover')
env=dict(a.os.environ,API_PORT='18085',AUDIT_RATE_LIMIT='3')
sp.run(dc+['up','-d','--no-build','--wait','api'],env=env,check=True)
limited=False
for _ in range(5):
    try:a.request('/api/workspaces')
    except a.urllib.error.HTTPError as e:
        assert e.code==429
        assert 0<int(e.headers['Retry-After'])<=60
        limited=True
check('distributed API limit enforces 429 and Retry-After',limited)
env['AUDIT_RATE_LIMIT']='1200'
sp.run(dc+['up','-d','--no-build','--wait','api'],env=env,check=True)
