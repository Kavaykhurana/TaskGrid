"""Real HTTP integration driver, stdlib only. State holds disposable test credentials."""
import json, time, urllib.request, urllib.error, os
from pathlib import Path
BASE='http://127.0.0.1:18085'
STATE=Path('/tmp/taskgrid-audit-state.json')
s=json.loads(STATE.read_text()) if STATE.exists() else {}
def request(path, body=None, method=None, token=True):
    headers={'Content-Type':'application/json'}
    if token and s.get('token'): headers['Authorization']='Bearer '+s['token']
    r=urllib.request.Request(BASE+path,data=None if body is None else json.dumps(body).encode(),headers=headers,method=method)
    with urllib.request.urlopen(r,timeout=30) as res:
        raw=res.read(); return json.loads(raw) if raw else None
def save():
    fd=os.open(STATE,os.O_WRONLY|os.O_CREAT|os.O_TRUNC,0o600)
    with os.fdopen(fd,'w') as out:json.dump(s,out)
def setup():
    s['email']=f'audit{time.time_ns()}@example.com'
    s.update(request('/api/auth/register',{'email':s['email'],'password':'AuditPassword123!'},token=False))
    s['workspace']=request('/api/workspaces')[0]['id']; save(); return s

def flow(types, name='Audit'):
    nodes=[{'id':str(i),'type':t,'x':i*250,'y':0,'config':cfg} for i,(t,cfg) in enumerate(types)]
    return request('/api/workspaces/'+s['workspace']+'/workflows',{'name':name,'definition':{'nodes':nodes,'edges':[{'source':str(i-1),'target':str(i)} for i in range(1,len(nodes))]}})['id']
def start(fid):return request('/api/workspaces/'+s['workspace']+'/workflows/'+fid+'/runs',{'audit':True})['id']
def detail(run):return request('/api/workspaces/'+s['workspace']+'/runs/'+run)
def wait(run,timeout=75):
    end=time.time()+timeout
    while time.time()<end:
        d=detail(run)
        if d['status'] in ('SUCCEEDED','FAILED','CANCELLED'):return d
        time.sleep(.3)
    raise AssertionError(detail(run))
if __name__=='__main__':
    setup(); f=flow([('WEBHOOK',{}),('AI',{'prompt':'Audit protocol request'}),('EMAIL',{'to':'audit@example.com','subject':'Protocol audit'})]); r=start(f); d=wait(r); assert d['status']=='SUCCEEDED',d
    print(json.dumps({'provider_run':r,'detail':d})); s['provider_run']=r; save()
