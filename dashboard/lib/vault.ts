import type {StoredRoom} from './session'
import {decode,encode} from './packet.mjs'
import {doc,getDoc,getFirestore,onSnapshot,runTransaction} from 'firebase/firestore'

export type VaultV1={version:1,iv:string,data:string}
export type VaultV2={version:2,salt:string,iv:string,data:string}
export type Vault=VaultV1|VaultV2
export type VaultKey={version:1,code:string}|{version:2,salt:string,key:CryptoKey}
type Edit={create:StoredRoom[]}|{add:StoredRoom[]}|{remove:string[]}

const bytes=new TextEncoder()
export const PBKDF2_ITERATIONS=600000
const contextV1=(uid:string)=>bytes.encode('permission-tester/deviceVaults/v1/'+uid)
const contextV2=(uid:string,salt:string)=>bytes.encode('permission-tester/deviceVaults/v2/'+uid+'/'+salt)

export const newCode=()=>encode(crypto.getRandomValues(new Uint8Array(32)))
export const newSalt=()=>encode(crypto.getRandomValues(new Uint8Array(16)))

function assertSalt(salt:string){
  if(typeof salt!=='string'||!/^[\w-]{22}$/.test(salt)||encode(decode(salt))!==salt)
    throw Error('Invalid vault salt.')
}

async function codeKey(code:string){
  if(!/^[\w-]{43}$/.test(code)||encode(decode(code))!==code)throw Error('Invalid recovery code.')
  return crypto.subtle.importKey('raw',new Uint8Array(decode(code)),'AES-GCM',false,['encrypt','decrypt'])
}

export async function derivePasswordKey(password:string,salt:string):Promise<CryptoKey>{
  if(typeof password!=='string'||!password)throw Error('Password required.')
  assertSalt(salt)
  const material=await crypto.subtle.importKey('raw',bytes.encode(password),'PBKDF2',false,['deriveKey'])
  return crypto.subtle.deriveKey(
    {name:'PBKDF2',salt:new Uint8Array(decode(salt)),iterations:PBKDF2_ITERATIONS,hash:'SHA-256'},
    material,{name:'AES-GCM',length:256},false,['encrypt','decrypt']
  )
}

async function normalizeKey(secret:string|VaultKey):Promise<VaultKey>{
  return typeof secret==='string'?{version:1,code:secret}:secret
}

async function cryptoFor(uid:string,secret:VaultKey,vault:Vault|null){
  if(vault&&vault.version!==secret.version)throw Error('Device backup version mismatch.')
  if(secret.version===1){
    return {key:await codeKey(secret.code),aad:contextV1(uid)}
  }
  assertSalt(secret.salt)
  if(vault&&vault.version===2&&vault.salt!==secret.salt)throw Error('Device backup salt mismatch.')
  return {key:secret.key,aad:contextV2(uid,secret.salt)}
}

export async function openVault(uid:string,secret:string|VaultKey,vault:Vault):Promise<StoredRoom[]>{
  if((vault.version!==1&&vault.version!==2)||typeof vault.iv!=='string'||typeof vault.data!=='string'||vault.data.length>32768)
    throw Error('Invalid device backup.')
  if(vault.version===2)assertSalt(vault.salt)
  const {key,aad}=await cryptoFor(uid,await normalizeKey(secret),vault)
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:new Uint8Array(decode(vault.iv)),
    additionalData:aad},key,new Uint8Array(decode(vault.data)))
  const list=JSON.parse(new TextDecoder().decode(raw))
  if(!Array.isArray(list)||list.length>5||list.some(r=>r?.viewer!==uid)||new Set(list.map(r=>r.id)).size!==list.length)
    throw Error('Invalid device list.')
  return list
}

// Apply each edit to the latest decrypted list, including on Firestore transaction retries.
export async function editVault(uid:string,secret:string|VaultKey,current:Vault|null,edit:Edit):Promise<Vault>{
  if(('create' in edit)!==(current===null))throw Error('Device backup changed. Reload and try again.')
  const normalized=await normalizeKey(secret)
  const saved=current?await openVault(uid,normalized,current):[]
  const rooms='remove' in edit?saved.filter(r=>!edit.remove.includes(r.id)):saved
  for(const room of 'create' in edit?edit.create:'add' in edit?edit.add:[]){
    if(room.viewer!==uid)throw Error('Viewer mismatch.')
    if(!rooms.some(r=>r.id===room.id))rooms.unshift(room)
  }
  if(rooms.length>5)throw Error('Pair up to five devices.')
  const {key,aad}=await cryptoFor(uid,normalized,current)
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:aad},
    key,bytes.encode(JSON.stringify(rooms)))
  if(data.byteLength>24576)throw Error('Device backup is too large.')
  return normalized.version===2
    ?{version:2,salt:normalized.salt,iv:encode(iv),data:encode(new Uint8Array(data))}
    :{version:1,iv:encode(iv),data:encode(new Uint8Array(data))}
}

export async function readVault(uid:string):Promise<Vault|null>{
  const snapshot=await getDoc(doc(getFirestore(),'deviceVaults',uid))
  return snapshot.exists()?snapshot.data() as Vault:null
}

export function watchVault(uid:string,receive:(value:Vault|null)=>void,failed:()=>void){
  const ref=doc(getFirestore(),'deviceVaults',uid)
  return onSnapshot(ref,{includeMetadataChanges:true},snapshot=>{
    if(snapshot.metadata.fromCache||snapshot.metadata.hasPendingWrites)return
    receive(snapshot.exists()?snapshot.data() as Vault:null)
  },failed)
}

export async function updateVault(uid:string,secret:string|VaultKey,edit:Edit){
  const db=getFirestore(),ref=doc(db,'deviceVaults',uid)
  await runTransaction(db,async transaction=>{
    const snapshot=await transaction.get(ref)
    const current=snapshot.exists()?snapshot.data() as Vault:null
    transaction.set(ref,await editVault(uid,secret,current,edit))
  })
}
