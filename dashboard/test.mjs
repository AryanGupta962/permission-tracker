import {test} from 'node:test'
import assert from 'node:assert/strict'
import {issue,verify} from './lib/auth.mjs'
import {decrypt,decryptRecords,decryptAudio,decryptPhotoChunk,decodeImaAdpcm,encode,privateItem} from './lib/packet.mjs'
test('session expires and cannot be forged',()=>{
  const {id,token,expiry}=issue('secret','user1')
  process.env.VIEWER_UIDS='user1'
  assert.equal(verify(token,'secret').id,id)
  assert.equal(verify(token,'other'),null)
  assert.equal(verify(token,'secret',expiry),null)
  assert.equal(verify(token+'0','secret'),null)
})
test('permanent session does not expire and cannot be forged from temporary',()=>{
  process.env.VIEWER_UIDS='user1'
  const perm=issue('secret','user1',Date.now(),{permanent:true})
  assert.equal(perm.permanent,true)
  const verified=verify(perm.token,'secret',Date.now()+86400000*365)
  assert.equal(verified.id,perm.id)
  assert.equal(verified.permanent,true)
  assert.equal(verify(perm.token,'other'),null)
  const temp=issue('secret','user1')
  const [tid,,tsig]=temp.token.split('.')
  assert.equal(verify(`${tid}.9999999999999.${tsig}`,'secret'),null)
})
test('decrypt only the authenticated snapshot',async()=>{
  const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt'])
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const report={checks:{Camera:'Granted'},time:Date.now(),device:'test'}
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},key,new TextEncoder().encode(JSON.stringify(report)))
  const packet={iv:encode(iv),data:encode(new Uint8Array(data))}
  assert.deepEqual(await decrypt(key,packet),report)
  const nextIv=crypto.getRandomValues(new Uint8Array(12))
  const next=await crypto.subtle.encrypt({name:'AES-GCM',iv:nextIv},key,
    new TextEncoder().encode(JSON.stringify({...report,approved:['contacts']})))
  const snapshot=await decrypt(key,{iv:encode(nextIv),data:encode(new Uint8Array(next))})
  assert.deepEqual(snapshot.revoked,['calls','sms','location','notifications','files','photos'])
  const invalidIv=crypto.getRandomValues(new Uint8Array(12))
  const invalid=await crypto.subtle.encrypt({name:'AES-GCM',iv:invalidIv},key,
    new TextEncoder().encode(JSON.stringify({...report,checks:[]})))
  await assert.rejects(decrypt(key,{iv:encode(invalidIv),data:encode(new Uint8Array(invalid))}),/Invalid report/)
  iv[0]^=1
  await assert.rejects(decrypt(key,{...packet,iv:encode(iv)}))
})

import Pusher from 'pusher'
import session from './pages/api/session.js'
import report from './pages/api/report.js'
test('API rejects unauthorized clients and forwards only the encrypted fields',async t=>{
  Object.assign(process.env,{VIEWER_UIDS:'user1',NEXT_PUBLIC_FIREBASE_API_KEY:'test',
    NEXT_PUBLIC_FIREBASE_PROJECT_ID:'demo',PUSHER_SECRET:'fake',PUSHER_KEY:'fake',PUSHER_CLUSTER:'test',PUSHER_APP_ID:'123'})
  const req={method:'POST',headers:{'content-type':'application/json'},body:{}}
  const res={status(code){this.code=code;return this},end(){},json(body){this.body=body;this.code=200},setHeader(k,v){assert.match(v,/no-store/)}}
  const trigger=t.mock.method(Pusher.prototype,'trigger',async()=>({}))
  const lookup=t.mock.method(globalThis,'fetch',async()=>({ok:true,json:async()=>({users:[{localId:'user1'}]})}))
  await session(req,res)
  assert.equal(res.code,401)
  const claims={aud:'demo',iss:'https://securetoken.google.com/demo',sub:'user1',exp:Date.now()/1000+300}
  req.headers.authorization='Bearer header.'+Buffer.from(JSON.stringify(claims)).toString('base64url')+'.test'
  await session(req,res)
  assert.equal(lookup.mock.callCount(),1)
  assert.equal(res.code,200)
  const {token,id,proof}=res.body
  req.headers.authorization='Bearer '+token
  req.body={join:true}
  await session(req,res)
  assert.equal(res.body.viewer,'user1')
  assert.equal(res.body.proof,undefined)
  await report(req,res)
  assert.equal(res.code,400)
  const packet={iv:'a'.repeat(16),data:'b'.repeat(36)}
  req.body={...packet,ignored:'ignored',event:'answer'}
  await report(req,res)
  assert.equal(res.code,403)
  req.headers['x-viewer-proof']=proof
  await report(req,res)
  assert.equal(res.code,204)
  assert.equal(trigger.mock.callCount(),1)
  assert.deepEqual(trigger.mock.calls[0].arguments,['snapshot-'+id,'answer',packet])
  req.body={...packet,event:'records'}
  await report(req,res)
  assert.equal(res.code,204)
  assert.equal(trigger.mock.callCount(),2)
  assert.deepEqual(trigger.mock.calls[1].arguments,['snapshot-'+id,'records',packet])
  process.env.VIEWER_UIDS='user2'
  await report(req,res)
  assert.equal(res.code,401)
  await session(req,res)
  assert.equal(res.code,401)
})
test('decryptRecords validates gzipped packets for all resource kinds',async()=>{
  const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt'])
  async function pack(payload){
    const iv=crypto.getRandomValues(new Uint8Array(12))
    const gz=await new Response(new Blob([JSON.stringify(payload)]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer()
    const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},key,gz)
    return {iv:encode(iv),data:encode(new Uint8Array(data))}
  }
  const callsPayload={batch:'b1',kind:'calls',index:0,total:1,time:1700000000000,cleared:false,items:[{number:'+15551234',name:'Alex',type:'Incoming',date:1700000000000,duration:42}]}
  assert.deepEqual(await decryptRecords(key,await pack(callsPayload)),callsPayload)
  const clear={...callsPayload,cleared:true,items:[]}
  assert.deepEqual(await decryptRecords(key,await pack(clear)),clear)
  await assert.rejects(decryptRecords(key,await pack({...clear,total:2})),/Invalid clear/)
  await assert.rejects(decryptRecords(key,await pack({...callsPayload,cleared:true})),/Invalid clear/)
  const smsPayload={batch:'b2',kind:'sms',index:0,total:1,time:1700000000001,cleared:false,items:[{address:'+15559876',name:'Sam',body:'Hello',type:'Received',date:1700000000001,read:false}]}
  assert.deepEqual(await decryptRecords(key,await pack(smsPayload)),smsPayload)
  const contactsPayload={batch:'b3',kind:'contacts',index:0,total:1,time:1700000000002,cleared:false,items:[{name:'Alex',numbers:['+15551234'],emails:['alex@example.com']}]}
  assert.deepEqual(await decryptRecords(key,await pack(contactsPayload)),contactsPayload)
  const locationPayload={batch:'b4',kind:'location',index:0,total:1,time:1700000000003,cleared:false,items:[{latitude:28.6139,longitude:77.209,accuracy:25,provider:'network',time:1700000000003}]}
  assert.deepEqual(await decryptRecords(key,await pack(locationPayload)),locationPayload)
  await assert.rejects(decryptRecords(key,await pack({...locationPayload,
    items:[{...locationPayload.items[0],latitude:91}]})),/Invalid record item/)
  const notifPayload={batch:'b5',kind:'notifications',index:0,total:1,time:1700000000004,cleared:false,items:[{app:'Messages',packageName:'com.android.mms',title:'Sam',text:'Hey',time:1700000000004}]}
  assert.deepEqual(await decryptRecords(key,await pack(notifPayload)),notifPayload)
  const filesPayload={batch:'b6',kind:'files',index:0,total:1,time:1700000000005,cleared:false,items:[{kind:'file',name:'notes.txt',mimeType:'text/plain',size:128,previewType:'text',preview:'hello'}]}
  assert.deepEqual(await decryptRecords(key,await pack(filesPayload)),filesPayload)
  const photosPayload={batch:'b7',kind:'photos',index:0,total:1,time:1700000000006,cleared:false,items:[{kind:'photo',name:'IMG_001.jpg',mimeType:'image/jpeg',size:4096,previewType:'image',preview:'data:image/jpeg;base64,/9j/'}]}
  assert.deepEqual(await decryptRecords(key,await pack(photosPayload)),photosPayload)
  const morePhotosPayload={...photosPayload,batch:'b8',append:true,hasMore:false}
  assert.deepEqual(await decryptRecords(key,await pack(morePhotosPayload)),morePhotosPayload)
  await assert.rejects(decryptRecords(key,await pack({...photosPayload,hasMore:'yes'})),/Invalid hasMore/)
  await assert.rejects(decryptRecords(key,await pack({...callsPayload,kind:'unknown'})))
  await assert.rejects(decryptRecords(key,await pack({...callsPayload,index:1,total:1})))
  await assert.rejects(decryptRecords(key,await pack({...callsPayload,items:[{number:123}]})))
})
test('one-off items expire and cannot contain arbitrary commands',()=>{
  const item={kind:'Call entry',text:'Test',until:61000}
  assert.deepEqual(privateItem(item,1000),item)
  assert.equal(privateItem(item,61000),null)
  assert.equal(privateItem({...item,kind:'camera'},1000),null)
  assert.equal(privateItem({...item,text:'a'.repeat(801)},1000),null)
  assert.equal(privateItem({...item,until:999999},1000),null)
})
test('decryptAudio and snapshot mic approval work',async()=>{
  const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt'])
  const snapIv=crypto.getRandomValues(new Uint8Array(12))
  const snapData=await crypto.subtle.encrypt({name:'AES-GCM',iv:snapIv},key,new TextEncoder().encode(JSON.stringify({
    checks:{Microphone:'Granted'},device:'Pixel',time:1700000000000,approved:['mic']
  })))
  const snap=await decrypt(key,{iv:encode(snapIv),data:encode(new Uint8Array(snapData))})
  assert.deepEqual(snap.approved,['mic'])

  const adpcm=new Uint8Array([0x00,0x10,0x00,0x00,0x21,0x43])
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},key,new TextEncoder().encode(JSON.stringify({
    t:1700000000500,sr:8000,n:5,data:encode(adpcm)
  })))
  const audio=await decryptAudio(key,{iv:encode(iv),data:encode(new Uint8Array(data))})
  assert.equal(audio.time,1700000000500)
  assert.equal(audio.sampleRate,8000)
  assert.equal(audio.samples.length,5)
  assert.equal(decodeImaAdpcm(new Uint8Array(2)).length,0)
})
test('decryptPhotoChunk validates camera photo chunks',async()=>{
  const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt'])
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const raw=new Uint8Array([1,2,3,4])
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},key,new TextEncoder().encode(JSON.stringify({
    id:'p1',facing:'front',t:1700000000900,index:0,total:2,data:encode(raw)
  })))
  const chunk=await decryptPhotoChunk(key,{iv:encode(iv),data:encode(new Uint8Array(data))})
  assert.equal(chunk.id,'p1')
  assert.equal(chunk.facing,'front')
  assert.equal(chunk.total,2)
  assert.deepEqual([...chunk.bytes],[1,2,3,4])
  const errIv=crypto.getRandomValues(new Uint8Array(12))
  const errData=await crypto.subtle.encrypt({name:'AES-GCM',iv:errIv},key,new TextEncoder().encode(JSON.stringify({
    id:'e1',facing:'back',t:1700000000950,error:'Camera busy'
  })))
  const errChunk=await decryptPhotoChunk(key,{iv:encode(errIv),data:encode(new Uint8Array(errData))})
  assert.equal(errChunk.id,'e1')
  assert.equal(errChunk.facing,'back')
  assert.equal(errChunk.error,'Camera busy')
})
