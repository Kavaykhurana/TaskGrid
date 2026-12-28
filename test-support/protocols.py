"""Verify provider requests and responses through the running application."""
import audit as a,json,subprocess as sp,urllib.error,os
dc=['docker','compose','-p','taskgrid-audit','-f','compose.yaml','-f','compose.audit.yaml']
a.setup()
env=dict(os.environ,API_PORT='18085',AUDIT_WORKSPACE=a.s['workspace'])
sp.run(dc+['up','-d','--no-build','--wait','api'],env=env,check=True)
base='/api/workspaces/'+a.s['workspace']
f=a.flow([('WEBHOOK',{}),('AI',{'prompt':'Fixture protocol check'}),('EMAIL',{'to':'audit@example.com','subject':'Integration audit'})])
r=a.start(f);result=a.wait(r)
assert result['status']=='SUCCEEDED',result
events=sp.check_output(dc+['exec','-T','fixture','python','-c',"from pathlib import Path;print(Path('/tmp/provider-events.jsonl').read_text())"],text=True)
assert '/chat/completions' in events and 'Integration audit' in events
print('PASS real Spring AI HTTP and JavaMail SMTP protocol round trips',flush=True)
draft=a.request(base+'/ai',{'prompt':'Build a reviewed graph'})
assert draft['nodes'][0]['id']=='fixture'
try:
    a.request(base+'/ai',{'prompt':'INVALID_FIXTURE'})
    raise AssertionError('Invalid generated graph admitted')
except urllib.error.HTTPError as e:assert e.code==400
print('PASS valid AI graph preview and invalid structured output rejection',flush=True)
assert a.request(base+'/oauth2')['enabled']
a.request(base+'/credentials/provider/oauth2',{},method='POST')
names=a.request(base+'/credentials')
assert any(x['name']=='provider' for x in names)
assert 'fixture-oauth-access-token' not in json.dumps(names)
print('PASS OAuth2 client credentials exchange and encrypted credential import',flush=True)
a.s['provider_run']=r
a.save()

slow=a.flow([('AI',{'prompt':'SLOW_FIXTURE'})],'Execution timeout')
timed=a.wait(a.start(slow),90)
assert timed['status']=='FAILED' and timed['tasks'][0]['attempts']==3,timed
assert timed['tasks'][0]['error']=='Execution timed out',timed
print('PASS task timeout, three attempts and terminal failure',flush=True)
