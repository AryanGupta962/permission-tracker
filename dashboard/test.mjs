import {test} from 'node:test'
import assert from 'node:assert/strict'
import {issue,verify} from './lib/auth.mjs'
import {loadPermanentRooms,savePermanentRoom,removePermanentRoom,restoreRooms,roomRecord} from './lib/session.ts'
import {newCode,newSalt,derivePasswordKey,openVault,editVault} from './lib/vault.ts'
import {decrypt,decryptRecords,decryptAudio,decryptPhotoChunk,decodeImaAdpcm,encode,privateItem} from './lib/packet.mjs'

test('saved devices survive reload and re-login, scoped to the viewer',async t=>{
  const original=Object.getOwnPropertyDescriptor(globalThis,'localStorage')
  const storage=new Map()
  Object.defineProperty(globalThis,'localStorage',{configurable:true,value:{
    getItem:key=>storage.get(key)??null,setItem:(key,value)=>storage.set(key,value)
  }})
  t.after(()=>{
    if(original)Object.defineProperty(globalThis,'localStorage',original)
    else delete globalThis.localStorage
  })
  const raw=crypto.getRandomValues(new Uint8Array(32))
  function device(viewer){
    const room=issue('secret',viewer,Date.now(),{permanent:true})
    return {...room,viewer,link:'https://example.test/#'+room.token+'.'+encode(raw),
      iceServers:[],key:'test',cluster:'test'}
  }
  const first=device('alice'),second=device('alice'),other=device('bob')
  assert.equal(await loadPermanentRooms('alice'),null)
  savePermanentRoom('alice',first)
  savePermanentRoom('alice',second)
  savePermanentRoom('bob',other)
  const ids=async uid=>(await loadPermanentRooms(uid)).map(room=>room.id)
  assert.deepEqual(await ids('alice'),[second.id,first.id])
  assert.deepEqual(await ids('bob'),[other.id])
  assert.deepEqual(await ids('alice'),[second.id,first.id])
  const [restored]=await loadPermanentRooms('alice')
  const aes=await crypto.subtle.importKey('raw',raw,'AES-GCM',false,['encrypt'])
  const params={name:'AES-GCM',iv:crypto.getRandomValues(new Uint8Array(12))}
  const data=await crypto.subtle.encrypt(params,aes,new Uint8Array([42]))
  assert.deepEqual(new Uint8Array(await crypto.subtle.decrypt(params,restored.aes,data)),new Uint8Array([42]))
  removePermanentRoom('alice',first.id)
  assert.deepEqual(await ids('alice'),[second.id])
  removePermanentRoom('alice',second.id)
  assert.deepEqual(await loadPermanentRooms('alice'),[])
  assert.deepEqual(await ids('bob'),[other.id])

  storage.set('perm_tester_devices_alice',JSON.stringify([null,other,first]))
  assert.deepEqual(await ids('alice'),[first.id])
  storage.set('perm_tester_devices_alice','{')
  await assert.rejects(loadPermanentRooms('alice'))
  assert.throws(()=>savePermanentRoom('alice',second))
  assert.equal(storage.get('perm_tester_devices_alice'),'{')
})

test('encrypted account sync restores pairings on a new browser and preserves unpair',async()=>{
  const uid='alice',code=newCode()
  function record(){
    const session=issue('secret',uid,Date.now(),{permanent:true})
    return roomRecord(uid,{...session,viewer:uid,link:'https://example.test/#'+session.token+'.'+newCode(),
      iceServers:[],cluster:'test',key:'test',report:'not for sync'})
  }
  const one=record(),two=record()
  const first=await editVault(uid,code,null,{create:[one]})
  assert.deepEqual(Object.keys(first).sort(),['data','iv','version'])
  for(const value of [code,one.id,one.token,one.proof,one.link.split('#')[1].split('.').at(-1)])
    assert.equal(JSON.stringify(first).includes(value),false)
  const records=await openVault(uid,code,first)
  assert.equal(records[0].report,undefined)
  const [restored]=await restoreRooms(uid,records)
  assert.equal(restored.link,one.link)
  assert.equal(restored.aes.extractable,false)
  await assert.rejects(openVault('bob',code,first))
  await assert.rejects(openVault(uid,newCode(),first))
  await assert.rejects(openVault(uid,code,{...first,iv:encode(new Uint8Array(12))}))
  await assert.rejects(editVault(uid,code,first,{create:[]}))
  await assert.rejects(editVault(uid,code,first,{add:Array.from({length:5},record)}))
  const next=await editVault(uid,code,first,{add:[one,two]})
  assert.notEqual(first.iv,next.iv)
  assert.deepEqual(await openVault(uid,code,next),[two,one])
  const empty=await editVault(uid,code,next,{remove:[one.id,two.id]})
  assert.deepEqual(await openVault(uid,code,empty),[])
})

test('password-derived v2 cloud vault unlocks from any device with the same password',async()=>{
  const uid='alice',password='correct-horse-battery-staple',salt=newSalt()
  const keyObj={version:2,salt,key:await derivePasswordKey(password,salt)}
  function record(){
    const session=issue('secret',uid,Date.now(),{permanent:true})
    return roomRecord(uid,{...session,viewer:uid,link:'https://example.test/#'+session.token+'.'+newCode(),
      iceServers:[],cluster:'test',key:'test',report:'not for sync'})
  }
  const one=record(),two=record()
  const first=await editVault(uid,keyObj,null,{create:[one]})
  assert.deepEqual(Object.keys(first).sort(),['data','iv','salt','version'])
  assert.equal(first.version,2)
  assert.equal(first.salt,salt)
  for(const value of [password,one.id,one.token,one.proof,one.link.split('#')[1].split('.').at(-1)])
    assert.equal(JSON.stringify(first).includes(value),false)
  // Second browser derives key from password + stored salt
  const secondKey={version:2,salt:first.salt,key:await derivePasswordKey(password,first.salt)}
  const records=await openVault(uid,secondKey,first)
  assert.equal(records.length,1)
  assert.equal(records[0].id,one.id)
  assert.equal(records[0].report,undefined)
  const wrongKey={version:2,salt:first.salt,key:await derivePasswordKey('wrong-password',first.salt)}
  await assert.rejects(openVault(uid,wrongKey,first))
  await assert.rejects(openVault('bob',secondKey,first))
  const otherSalt=newSalt()
  const wrongSaltKey={version:2,salt:otherSalt,key:await derivePasswordKey(password,otherSalt)}
  await assert.rejects(openVault(uid,wrongSaltKey,first))
  const next=await editVault(uid,secondKey,first,{add:[two]})
  assert.notEqual(first.iv,next.iv)
  assert.deepEqual((await openVault(uid,keyObj,next)).map(r=>r.id),[two.id,one.id])
  const afterRemove=await editVault(uid,keyObj,next,{remove:[one.id]})
  assert.deepEqual((await openVault(uid,secondKey,afterRemove)).map(r=>r.id),[two.id])
})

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
  delete req.headers['x-viewer-proof']
  req.body={...packet,event:'more'}
  await report(req,res)
  assert.equal(res.code,403)
  req.headers['x-viewer-proof']=proof
  await report(req,res)
  assert.equal(res.code,204)
  assert.equal(trigger.mock.callCount(),3)
  assert.deepEqual(trigger.mock.calls[2].arguments,['snapshot-'+id,'more',packet])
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
  const morePhotosPayload={...photosPayload,batch:'b8',append:true,hasMore:false,nextOffset:4}
  assert.deepEqual(await decryptRecords(key,await pack(morePhotosPayload)),morePhotosPayload)
  await assert.rejects(decryptRecords(key,await pack({...photosPayload,hasMore:'yes'})),/Invalid hasMore/)
  await assert.rejects(decryptRecords(key,await pack({...photosPayload,nextOffset:-1})),/Invalid nextOffset/)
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
