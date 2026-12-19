// Run with the local Firestore emulator only. No project credentials are required.
import {test} from 'node:test'
import assert from 'node:assert/strict'
import {initializeApp,deleteApp} from 'firebase/app'
import {getFirestore,connectFirestoreEmulator,doc,getDoc,collection,getDocs,setDoc,deleteDoc} from 'firebase/firestore'
import {watchVault,newCode,newSalt,derivePasswordKey,openVault,updateVault} from './lib/vault.ts'

test('Firestore isolates accounts and delivers changes to a second browser',{timeout:30000},async t=>{
  const address=/^(?:127\.0\.0\.1|localhost):(\d+)$/.exec(process.env.FIRESTORE_EMULATOR_HOST??'')
  assert.ok(address,'Run with the local Firestore emulator')
  const uid='alice-'+Date.now()
  function client(name,sub){
    const app=initializeApp({projectId:'demo-permission-tracker'},name)
    t.after(()=>deleteApp(app))
    const db=getFirestore(app)
    connectFirestoreEmulator(db,'127.0.0.1',Number(address[1]),sub?{mockUserToken:{sub}}:{})
    return db
  }
  const a=client('[DEFAULT]',uid),second=client('second',uid),b=client('bob','bob'),guest=client('guest')
  const ref=db=>doc(db,'deviceVaults',uid)
  const code=newCode()
  const denied={code:'permission-denied'}
  await assert.rejects(setDoc(ref(a),{link:'plaintext'}),denied)
  await updateVault(uid,code,{create:[]})
  const value=(await getDoc(ref(second))).data()
  assert.deepEqual(await openVault(uid,code,value),[])
  await assert.rejects(getDoc(ref(b)),denied)
  await assert.rejects(getDoc(ref(guest)),denied)
  await assert.rejects(getDocs(collection(a,'deviceVaults')),denied)
  await assert.rejects(setDoc(ref(b),value),denied)
  await assert.rejects(deleteDoc(ref(b)),denied)
  await assert.rejects(setDoc(ref(a),{...value,secret:'plaintext'}),denied)
  await assert.rejects(setDoc(ref(a),value),denied)
  await Promise.all(['one','two'].map(id=>updateVault(uid,code,{add:[{viewer:uid,id}]})))
  const list=await openVault(uid,code,(await getDoc(ref(second))).data())
  assert.deepEqual(list.map(r=>r.id).sort(),['one','two'])
  const change=new Promise((resolve,reject)=>{
    const stop=watchVault(uid,async encrypted=>{
      try{
        const devices=await openVault(uid,code,encrypted)
        if(devices.length===1)resolve(devices[0].id)
      }catch(e){reject(e)}
    },reject)
    t.after(stop)
  })
  await updateVault(uid,code,{remove:['one']})
  assert.equal(await change,'two')
  await deleteDoc(ref(a))

  const salt=newSalt()
  const pwKey={version:2,salt,key:await derivePasswordKey('test-password',salt)}
  await assert.rejects(setDoc(ref(a),{version:2,salt:'bad',iv:'a'.repeat(16),data:'b'.repeat(24)}),denied)
  await updateVault(uid,pwKey,{create:[{viewer:uid,id:'dev1'}]})
  const v2doc=(await getDoc(ref(second))).data()
  assert.equal(v2doc.version,2)
  assert.deepEqual(await openVault(uid,pwKey,v2doc),[{viewer:uid,id:'dev1'}])
  await deleteDoc(ref(a))
})
