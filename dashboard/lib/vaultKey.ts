import {derivePasswordKey,newSalt,openVault,readVault,type VaultKey} from './vault'

export type PasswordKey=Extract<VaultKey,{version:2}>

const DB_NAME='perm_tester_keys'
const STORE_NAME='vault_keys'
const memoryKeys=new Map<string,PasswordKey>()
let pendingUnlock:Promise<void>|null=null

function openKeyDb():Promise<IDBDatabase|null>{
  if(typeof indexedDB==='undefined')return Promise.resolve(null)
  return new Promise(resolve=>{
    try{
      const req=indexedDB.open(DB_NAME,1)
      req.onupgradeneeded=()=>{
        const db=req.result
        if(!db.objectStoreNames.contains(STORE_NAME))db.createObjectStore(STORE_NAME)
      }
      req.onsuccess=()=>resolve(req.result)
      req.onerror=()=>resolve(null)
      req.onblocked=()=>resolve(null)
    }catch{resolve(null)}
  })
}

export async function savePasswordKey(uid:string,entry:PasswordKey){
  memoryKeys.set(uid,entry)
  const db=await openKeyDb()
  if(!db)return
  await new Promise<void>(resolve=>{
    try{
      const tx=db.transaction(STORE_NAME,'readwrite')
      tx.objectStore(STORE_NAME).put({salt:entry.salt,key:entry.key},uid)
      tx.oncomplete=()=>{db.close();resolve()}
      tx.onerror=()=>{db.close();resolve()}
      tx.onabort=()=>{db.close();resolve()}
    }catch{db.close();resolve()}
  })
}

export async function loadPasswordKey(uid:string):Promise<PasswordKey|null>{
  const cached=memoryKeys.get(uid)
  if(cached)return cached
  const db=await openKeyDb()
  if(!db)return null
  return new Promise(resolve=>{
    try{
      const tx=db.transaction(STORE_NAME,'readonly')
      const req=tx.objectStore(STORE_NAME).get(uid)
      req.onsuccess=()=>{
        db.close()
        const value=req.result as {salt?:unknown;key?:unknown}|undefined
        if(value&&typeof value.salt==='string'&&value.key instanceof CryptoKey){
          const entry:PasswordKey={version:2,salt:value.salt,key:value.key}
          memoryKeys.set(uid,entry)
          resolve(entry)
        }else resolve(null)
      }
      req.onerror=()=>{db.close();resolve(null)}
    }catch{db.close();resolve(null)}
  })
}

export async function clearPasswordKey(uid:string){
  memoryKeys.delete(uid)
  const db=await openKeyDb()
  if(!db)return
  await new Promise<void>(resolve=>{
    try{
      const tx=db.transaction(STORE_NAME,'readwrite')
      tx.objectStore(STORE_NAME).delete(uid)
      tx.oncomplete=()=>{db.close();resolve()}
      tx.onerror=()=>{db.close();resolve()}
      tx.onabort=()=>{db.close();resolve()}
    }catch{db.close();resolve()}
  })
}

export function setPendingUnlock(promise:Promise<void>|null){
  pendingUnlock=promise
}

export async function waitForPendingUnlock(){
  if(pendingUnlock)await pendingUnlock
}

// Called right after Firebase sign-in with the password still in memory (never stored).
export async function preparePasswordVaultKey(uid:string,password:string):Promise<'ready'|'legacy'|'mismatch'|'unavailable'>{
  let existing
  try{
    existing=await Promise.race([
      readVault(uid),
      new Promise<never>((_,reject)=>setTimeout(()=>reject(Error('Timeout')),10000))
    ])
  }catch{return 'unavailable'}
  if(existing?.version===1)return 'legacy'
  if(existing?.version===2){
    const entry:PasswordKey={version:2,salt:existing.salt,key:await derivePasswordKey(password,existing.salt)}
    try{
      await openVault(uid,entry,existing)
    }catch{return 'mismatch'}
    await savePasswordKey(uid,entry)
    return 'ready'
  }
  const salt=newSalt()
  const entry:PasswordKey={version:2,salt,key:await derivePasswordKey(password,salt)}
  await savePasswordKey(uid,entry)
  return 'ready'
}
