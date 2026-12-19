export function decode(value){
  return Uint8Array.from(atob(value.replaceAll('-','+').replaceAll('_','/')),c=>c.charCodeAt(0))
}
export function encode(bytes){
  return btoa(String.fromCharCode(...bytes)).replaceAll('+','-').replaceAll('/','_').replaceAll('=','')
}
export async function decrypt(key,packet){
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const {checks,device,time,approved}=JSON.parse(new TextDecoder().decode(raw))
  if(typeof device!=='string'||!Number.isSafeInteger(time)||!checks||Array.isArray(checks)||typeof checks!=='object'||
    Object.values(checks).some(v=>!['Denied','Granted','Restricted','Unsupported','No selection'].includes(v)))
    throw new Error('Invalid report')
  // Older Android builds only send explicit clear events.
  if(approved===undefined)return {checks,device,time}
  if(!Array.isArray(approved)||approved.some(kind=>!APPROVED_KINDS.includes(kind)))
    throw new Error('Invalid sharing choices')
  return {checks,device,time,approved,revoked:RECORD_KINDS.filter(kind=>!approved.includes(kind))}
}

async function gunzip(bytes){
  return new Response(new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer()
}

const RECORD_KINDS=['calls','sms','contacts','location','notifications','files','photos']
const APPROVED_KINDS=[...RECORD_KINDS,'mic','camera']

const IMA_INDEX_TABLE=[-1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8]
const IMA_STEP_TABLE=[
  7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,
  50,55,60,66,73,80,88,97,107,118,130,143,157,173,190,209,230,253,279,307,
  337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,
  2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,
  15289,16818,18500,20350,22385,24623,27086,29794,32767
]

export function decodeImaAdpcm(bytes,expectedSamples){
  if(!(bytes instanceof Uint8Array)||bytes.length<4)return new Float32Array(0)
  let predictor=bytes[0]|(bytes[1]<<8)
  if(predictor>=32768)predictor-=65536
  let stepIndex=Math.max(0,Math.min(88,bytes[2]))
  const maxSamples=expectedSamples??(1+(bytes.length-4)*2)
  const out=new Float32Array(Math.min(maxSamples,1+(bytes.length-4)*2))
  out[0]=predictor/32768
  let outIdx=1
  for(let i=4;i<bytes.length&&outIdx<out.length;i++){
    const b=bytes[i]
    for(let shift=0;shift<=4&&outIdx<out.length;shift+=4){
      const nibble=(b>>shift)&0x0f
      const step=IMA_STEP_TABLE[stepIndex]
      let delta=step>>3
      if(nibble&4)delta+=step
      if(nibble&2)delta+=step>>1
      if(nibble&1)delta+=step>>2
      predictor=(nibble&8)?predictor-delta:predictor+delta
      if(predictor>32767)predictor=32767
      else if(predictor<-32768)predictor=-32768
      stepIndex+=IMA_INDEX_TABLE[nibble]
      if(stepIndex<0)stepIndex=0
      else if(stepIndex>88)stepIndex=88
      out[outIdx++]=predictor/32768
    }
  }
  return out
}

export async function decryptAudio(key,packet){
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const payload=JSON.parse(new TextDecoder().decode(raw))
  const {t,sr,n,data}=payload||{}
  if(!Number.isSafeInteger(t)||!Number.isSafeInteger(sr)||sr<8000||sr>48000||
    !Number.isSafeInteger(n)||n<1||n>32000||typeof data!=='string'||data.length<6)
    throw new Error('Invalid audio packet')
  const bytes=decode(data)
  if(bytes.length<4)throw new Error('Invalid audio payload')
  return {time:t,sampleRate:sr,samples:decodeImaAdpcm(bytes,n)}
}

export async function decryptPhotoChunk(key,packet){
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const payload=JSON.parse(new TextDecoder().decode(raw))
  const {id,facing,t,index,total,data,error}=payload||{}
  if(typeof id!=='string'||!id||id.length>64||!['front','back'].includes(facing)||!Number.isSafeInteger(t))
    throw new Error('Invalid photo chunk')
  if(typeof error==='string'&&error)
    return {id,facing,time:t,error}
  if(!Number.isSafeInteger(index)||!Number.isSafeInteger(total)||
    total<1||total>80||index<0||index>=total||typeof data!=='string'||!data)
    throw new Error('Invalid photo chunk')
  return {id,facing,time:t,index,total,bytes:decode(data)}
}

export async function decryptRecords(key,packet){
  const compressed=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const raw=await gunzip(new Uint8Array(compressed))
  const payload=JSON.parse(new TextDecoder().decode(raw))
  const {batch,kind,index,total,time,cleared=false,append=false,hasMore,nextOffset,items}=payload||{}
  if(typeof batch!=='string'||!batch||batch.length>64)throw new Error('Invalid batch')
  if(!RECORD_KINDS.includes(kind))throw new Error('Invalid record kind')
  if(!Number.isSafeInteger(index)||!Number.isSafeInteger(total)||total<1||total>80||index<0||index>=total)
    throw new Error('Invalid chunk bounds')
  if(!Number.isSafeInteger(time))throw new Error('Invalid time')
  if(typeof cleared!=='boolean'||typeof append!=='boolean'||!Array.isArray(items)||items.length>200)
    throw new Error('Invalid items')
  if(hasMore!==undefined&&typeof hasMore!=='boolean')throw new Error('Invalid hasMore')
  if(nextOffset!==undefined&&(!Number.isSafeInteger(nextOffset)||nextOffset<0))throw new Error('Invalid nextOffset')
  if(cleared&&(total!==1||items.length!==0))throw new Error('Invalid clear')
  const valid=kind==='calls'
    ?items.every(x=>x&&typeof x==='object'&&typeof x.number==='string'&&typeof x.name==='string'&&
      typeof x.type==='string'&&Number.isSafeInteger(x.date)&&Number.isSafeInteger(x.duration)&&x.duration>=0)
    :kind==='sms'
    ?items.every(x=>x&&typeof x==='object'&&typeof x.address==='string'&&typeof x.name==='string'&&
      typeof x.body==='string'&&typeof x.type==='string'&&Number.isSafeInteger(x.date)&&typeof x.read==='boolean')
    :kind==='contacts'
    ?items.every(x=>x&&typeof x==='object'&&typeof x.name==='string'&&
      Array.isArray(x.numbers)&&x.numbers.every(n=>typeof n==='string')&&
      Array.isArray(x.emails)&&x.emails.every(e=>typeof e==='string'))
    :kind==='location'
    ?items.every(x=>x&&typeof x==='object'&&Number.isFinite(x.latitude)&&Math.abs(x.latitude)<=90&&
      Number.isFinite(x.longitude)&&Math.abs(x.longitude)<=180&&
      Number.isFinite(x.accuracy)&&x.accuracy>=0&&typeof x.provider==='string'&&Number.isSafeInteger(x.time))
    :kind==='notifications'
    ?items.every(x=>x&&typeof x==='object'&&typeof x.app==='string'&&typeof x.packageName==='string'&&
      typeof x.title==='string'&&typeof x.text==='string'&&Number.isSafeInteger(x.time))
    :items.every(x=>x&&typeof x==='object'&&typeof x.kind==='string'&&typeof x.name==='string'&&
      typeof x.mimeType==='string'&&Number.isSafeInteger(x.size)&&x.size>=0&&
      typeof x.previewType==='string'&&typeof x.preview==='string')
  if(!valid)throw new Error('Invalid record item')
  const out={batch,kind,index,total,time,cleared,items}
  if(append)out.append=true
  if(hasMore!==undefined)out.hasMore=hasMore
  if(nextOffset!==undefined)out.nextOffset=nextOffset
  return out
}

export function privateItem(message,now){
  const {kind,text,until}=message||{}
  if(!['Selected SMS','Call entry','Location'].includes(kind)||
    typeof text!=='string'||text.length>800||!text.trim()||
    !Number.isSafeInteger(until)||until<=now||until>now+65000)return null
  return {kind,text,until}
}
