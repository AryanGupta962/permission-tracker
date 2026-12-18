import {encode,decode} from './packet.mjs'

export type Room={
  id:string;expiry:number;token:string;proof?:string;viewer:string;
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
export async function createRoom(idToken:string):Promise<Room>{
  const room=await api('session',idToken,{})
  const raw=crypto.getRandomValues(new Uint8Array(32))
  return {...room,aes:await key(raw),link:location.origin+'/#'+room.token+'.'+encode(raw)}
}
export async function joinRoom(fragment:string):Promise<Room>{
  const match=/^#([a-f0-9]{32}\.\d{13}\.[a-f0-9]{64})\.([\w-]{43})$/.exec(fragment)
  if(!match)throw Error('Invalid invitation')
  const [,token,secret]=match
  const room=await api('session',token,{join:true})
  return {...room,token,aes:await key(new Uint8Array(decode(secret)))}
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
