import {encode,decode} from './packet.mjs'

export type Room={
  id:string;expiry:number;permanent?:boolean;token:string;proof?:string;viewer:string;
  aes:CryptoKey;link?:string;iceServers:RTCIceServer[];cluster:string;key:string
}
export type Packet={iv:string;data:string}
export async function api(path:string,token:string,body:object,proof=''){
  const res=await fetch('/api/'+path,{method:'POST',cache:'no-store',redirect:'error',
    headers:{'Content-Type':'application/json',Authorization:'Bearer '+token,'X-Viewer-Proof':proof},
    body:JSON.stringify(body),signal:AbortSignal.timeout(10000)})
  if(!res.ok)throw Error(res.status===503?'Configure Firebase and Pusher on the server.':
    res.status===401?'Account not approved or pairing expired.':'Connection failed. Create a new session.')
  return res.status===204?null:res.json()
}
async function key(raw:Uint8Array<ArrayBuffer>){
  return crypto.subtle.importKey('raw',raw,'AES-GCM',false,['encrypt','decrypt'])
}
export async function createRoom(idToken:string,permanent=true):Promise<Room>{
  const room=await api('session',idToken,{permanent})
  const raw=crypto.getRandomValues(new Uint8Array(32))
  return {...room,permanent:Boolean(room.permanent??permanent),aes:await key(raw),link:location.origin+'/#'+room.token+'.'+encode(raw)}
}
export async function joinRoom(fragment:string):Promise<Room>{
  const match=/^#([a-f0-9]{32}\.\d{13}\.[a-f0-9]{64})\.([\w-]{43})$/.exec(fragment)
  if(!match)throw Error('Invalid invitation')
  const [,token,secret]=match
  const room=await api('session',token,{join:true})
  return {...room,token,aes:await key(new Uint8Array(decode(secret)))}
}

export type StoredRoom={
  id:string;expiry:number;token:string;proof?:string;viewer:string;
  link:string;iceServers:RTCIceServer[];cluster:string;key:string
}
const STORAGE_PREFIX='perm_tester_devices_'
function storedRooms(uid:string):StoredRoom[]|null{
  const raw=localStorage.getItem(STORAGE_PREFIX+uid)
  if(raw===null)return null
  const list=JSON.parse(raw)
  if(!Array.isArray(list))throw Error('Invalid device list.')
  return list
}
export function roomRecord(uid:string,room:Room):StoredRoom{
  const {id,expiry,token,proof,viewer,link,iceServers,cluster,key}=room
  if(!room.permanent||!link||viewer!==uid)throw Error('Invalid pairing.')
  return {id,expiry,token,proof,viewer,link,iceServers,cluster,key}
}
// Change only the selected pairing when other tabs also have this list open.
export function savePermanentRoom(uid:string,room:Room){
  const others=(storedRooms(uid)??[]).filter(item=>item?.id!==room.id)
  localStorage.setItem(STORAGE_PREFIX+uid,JSON.stringify([roomRecord(uid,room),...others]))
}
export function clearMigratedRooms(uid:string,ids:string[]){
  const saved=storedRooms(uid)
  if(saved)localStorage.setItem(STORAGE_PREFIX+uid,JSON.stringify(saved.filter(item=>!ids.includes(item?.id))))
}
export function removePermanentRoom(uid:string,id:string){
  const next=(storedRooms(uid)??[]).filter(item=>item?.id!==id)
  localStorage.setItem(STORAGE_PREFIX+uid,JSON.stringify(next))
}
export async function loadPermanentRooms(uid:string):Promise<Room[]|null>{
  const saved=storedRooms(uid)
  if(saved===null)return null
  return restoreRooms(uid,saved)
}
export async function restoreRooms(uid:string,saved:StoredRoom[]):Promise<Room[]>{
  const out:Room[]=[]
  for(const item of saved){
    if(item?.viewer!==uid||typeof item.link!=='string'||item.expiry!==9999999999999)continue
    const match=/^([a-f0-9]{32}\.\d{13}\.[a-f0-9]{64})\.([\w-]{43})$/.exec(item.link.split('#')[1]||'')
    if(!match||match[1]!==item.token||!item.token.startsWith(item.id+'.'+item.expiry+'.'))continue
    out.push({...item,permanent:true,aes:await key(new Uint8Array(decode(match[2])))})
  }
  return out
}

// Only encrypted negotiation data crosses the relay. Private items use the peer channel.
async function transform(bytes:Uint8Array<ArrayBuffer>,compress:boolean){
  const codec=compress?new CompressionStream('gzip'):new DecompressionStream('gzip')
  return new Response(new Blob([bytes]).stream().pipeThrough(codec)).arrayBuffer()
}
type Signal='offer'|'answer'
const aad=(room:Room,event:Signal)=>new TextEncoder().encode(room.id+':'+event)
export async function sendSignal(room:Room,event:Signal,sdp:string){
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const zipped=await transform(new TextEncoder().encode(sdp),true)
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:aad(room,event)},room.aes,zipped)
  await api('report',room.token,{event,iv:encode(iv),data:encode(new Uint8Array(data))},room.proof)
}
export async function receiveSignal(room:Room,event:Signal,packet:Packet){
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv),additionalData:aad(room,event)},room.aes,decode(packet.data))
  return new TextDecoder().decode(await transform(new Uint8Array(raw),false))
}
export async function sendCapture(room:Room,facing:'front'|'back'){
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const payload=new TextEncoder().encode(JSON.stringify({cmd:'capture',facing,t:Date.now()}))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},room.aes,payload)
  await api('report',room.token,{event:'capture',iv:encode(iv),data:encode(new Uint8Array(data))},room.proof)
}
export async function sendMorePhotos(room:Room,offset:number,limit=1){
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const payload=new TextEncoder().encode(JSON.stringify({cmd:'photos',offset,limit,t:Date.now()}))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},room.aes,payload)
  await api('report',room.token,{event:'photos',iv:encode(iv),data:encode(new Uint8Array(data))},room.proof)
}
export async function sendMoreRecords(room:Room,kind:'calls'|'sms'|'contacts'|'photos',offset:number,limit:number){
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const payload=new TextEncoder().encode(JSON.stringify({cmd:'more',kind,offset,limit,t:Date.now()}))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},room.aes,payload)
  await api('report',room.token,{event:'more',iv:encode(iv),data:encode(new Uint8Array(data))},room.proof)
}
export async function sendSyncRequest(room:Room){
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const payload=new TextEncoder().encode(JSON.stringify({cmd:'more',kind:'sync',offset:0,limit:0,t:Date.now()}))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},room.aes,payload)
  await api('report',room.token,{event:'more',iv:encode(iv),data:encode(new Uint8Array(data))},room.proof)
}
export async function sendRtcCommand(room:Room,kind:'rtc_start'|'rtc_stop'){
  const iv=crypto.getRandomValues(new Uint8Array(12))
  const payload=new TextEncoder().encode(JSON.stringify({cmd:'more',kind,offset:0,limit:0,t:Date.now()}))
  const data=await crypto.subtle.encrypt({name:'AES-GCM',iv},room.aes,payload)
  await api('report',room.token,{event:'more',iv:encode(iv),data:encode(new Uint8Array(data))},room.proof)
}
export async function fetchFreshIceServers(room:Room):Promise<RTCIceServer[]>{
  try{
    const info=await api('session',room.token,{join:true})
    if(Array.isArray(info?.iceServers)&&info.iceServers.length)return info.iceServers
  }catch{}
  return room.iceServers
}

export async function localDescription(pc:RTCPeerConnection,description:RTCSessionDescriptionInit){
  await pc.setLocalDescription(description)
  if(pc.iceGatheringState!=='complete') await new Promise<void>(resolve=>{
    const done=()=>{clearTimeout(timer);pc.removeEventListener('icegatheringstatechange',check);resolve()}
    const check=()=>{if(pc.iceGatheringState==='complete')done()}
    const timer=setTimeout(done,6500)
    pc.addEventListener('icegatheringstatechange',check)
  })
  if(!pc.localDescription||pc.signalingState==='closed')throw Error('Closed')
  return pc.localDescription.sdp
}
