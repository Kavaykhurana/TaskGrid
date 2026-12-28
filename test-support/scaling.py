"""Priority and replica behavior in the isolated audit project."""
import audit as a,subprocess as sp,json,time,base64
dc=['docker','compose','-p','taskgrid-audit','-f','compose.yaml','-f','compose.audit.yaml']
def docker(*args):return sp.check_output(dc+list(args),text=True).strip()
def fixture(code):return docker('exec','-T','fixture','python','-c',code)
a.setup()
docker('stop','worker')
runs=[]
for priority in [1,9]:
    f=a.flow([('DELAY',{'ms':20,'priority':priority})],'Priority '+str(priority))
    runs.append(a.start(f))
time.sleep(1)
body=json.dumps({'count':2,'ackmode':'ack_requeue_true','encoding':'auto','truncate':1000})
def queued():
    code="import urllib.request,base64; r=urllib.request.Request('http://rabbit:15672/api/queues/%2F/taskgrid.ready/get',data="+repr(body.encode())+",headers={'Content-Type':'application/json','Authorization':'Basic '+base64.b64encode(b'taskgrid:local-amqp').decode()}); print(urllib.request.urlopen(r).read().decode())"
    return json.loads(fixture(code))
for _ in range(20):
    messages=queued()
    if len(messages)>=2:break
    time.sleep(.3)
assert [m['properties']['priority'] for m in messages]==[9,1],messages
print('PASS broker delivers higher task priority first',flush=True)
docker('start','worker')
for r in runs:assert a.wait(r)['status']=='SUCCEEDED'
docker('up','-d','--no-deps','--no-build','--wait','--scale','worker=3','worker')
for _ in range(20):
    keys=docker('exec','-T','redis','redis-cli','--scan','--pattern','taskgrid:worker:*').splitlines()
    if len(keys)>=3:break
    time.sleep(.5)
assert len(keys)>=3,keys
nodes=[{'id':str(i),'type':'DELAY','config':{'ms':500}} for i in range(12)]
f=a.request('/api/workspaces/'+a.s['workspace']+'/workflows',{'name':'Replica scaling','definition':{'nodes':nodes,'edges':[]}})
run=a.wait(a.start(f['id']))
assert run['status']=='SUCCEEDED' and len(run['tasks'])==12
assert all(t['attempts']==1 for t in run['tasks'])
print('PASS three worker replicas and twelve independent tasks, no duplicate attempts',flush=True)
docker('up','-d','--no-deps','--no-build','--wait','--scale','worker=1','worker')
