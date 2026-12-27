import {test,expect} from '@playwright/test'
import {randomUUID,createHmac} from 'node:crypto'
if(process.env.LOCAL_CHROME)test.use({channel:"chrome"})
const base=process.env.BASE_URL || 'http://localhost:8080'
const account=()=>({email:randomUUID()+'@example.org',password:randomUUID()})
test('create and execute a visual workflow',async({page})=>{
  const user=account()
  await page.goto(base)
  await page.getByText('Create an account',{exact:true}).click()
  await page.getByLabel('Email',{exact:true}).fill(user.email)
  await page.getByLabel('Password',{exact:true}).fill(user.password)
  await page.getByRole('button',{name:'Create account'}).click()
  await page.getByText('Prepare incoming data').click()
  await page.getByLabel('Workflow name').fill('Prepare incoming data')
  await page.locator('.step').first().waitFor()
  await page.waitForTimeout(500)
  if(process.env.CAPTURE)await page.screenshot({path:'../docs/editor.png'})
  await page.getByText('Save & run').click()
  await expect(page.getByRole('heading',{name:/Run .*SUCCEEDED/})).toBeVisible({timeout:15000})
  if(process.env.CAPTURE)await page.screenshot({path:'../docs/run.png'})
})
test('workspace isolation, rotating tokens, webhook and schedule',async({request:r})=>{
  const auth=base+'/api/auth/'
  const register=async()=>({Authorization:'Bearer '+(await (await r.post(auth+'register',{data:account()})).json()).token})
  const headers=await register()
  const old=(await r.storageState()).cookies[0].value
  expect((await r.post(auth+'refresh')).ok()).toBeTruthy()
  expect((await r.post(auth+'refresh',{headers:{Cookie:'tg_refresh='+old}})).status()).toBe(401)
  const spaces=base+'/api/workspaces'
  const w=spaces+'/'+(await (await r.get(spaces,{headers})).json())[0].id
  const other=await register()
  expect((await r.get(w+'/workflows',{headers:other})).status()).toBe(403)
  const secret=randomUUID()
  expect((await r.put(w+'/credentials/webhook',{headers,data:{value:secret}})).ok()).toBeTruthy()
  expect(await (await r.get(w+'/credentials',{headers})).text()).not.toContain(secret)
  const definition={nodes:[{id:'start',type:'DELAY',config:{ms:3000}}],edges:[]}
  const flow=await (await r.post(w+'/workflows',{headers,data:{name:'Timer',definition,cron:'*/2 * * * * *'}})).json()
  const url=w+'/workflows/'+flow.id
  expect((await r.post(url+'/runs')).status()).toBe(401)
  expect((await r.post(url+'/runs',{headers:other})).status()).toBe(403)
  await expect.poll(async()=> (await (await r.get(w+'/runs',{headers})).json()).length).toBeGreaterThan(0)
  await r.put(url,{headers,data:{name:'Timer',definition}})
  const hook=base+'/api/hooks/'+flow.hook
  const sign=(key:string)=>r.post(hook,{headers:{'X-Signature':createHmac('sha256',key).update('{}').digest('hex'),'Content-Type':'application/json'},data:'{}'})
  expect((await sign('invalid')).status()).toBe(401)
  const run=await (await sign(secret)).json()
  const detail=w+'/runs/'+run.id
  expect((await r.post(detail+'/cancel',{headers})).ok()).toBeTruthy()
  expect((await (await r.get(detail,{headers})).json()).status).toBe('CANCELLED')
  expect((await r.delete(url,{headers})).ok()).toBeTruthy()
})
