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
  if(!Array.isArray(approved)||approved.some(kind=>!RECORD_KINDS.includes(kind)))
    throw new Error('Invalid sharing choices')
  return {checks,device,time,revoked:RECORD_KINDS.filter(kind=>!approved.includes(kind))}
}

async function gunzip(bytes){
  return new Response(new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer()
}

const RECORD_KINDS=['calls','sms','contacts','location','notifications','files']

export async function decryptRecords(key,packet){
  const compressed=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const raw=await gunzip(new Uint8Array(compressed))
  const payload=JSON.parse(new TextDecoder().decode(raw))
  const {batch,kind,index,total,time,cleared=false,items}=payload||{}
  if(typeof batch!=='string'||!batch||batch.length>64)throw new Error('Invalid batch')
  if(!RECORD_KINDS.includes(kind))throw new Error('Invalid record kind')
  if(!Number.isSafeInteger(index)||!Number.isSafeInteger(total)||total<1||total>50||index<0||index>=total)
    throw new Error('Invalid chunk bounds')
  if(!Number.isSafeInteger(time))throw new Error('Invalid time')
  if(typeof cleared!=='boolean'||!Array.isArray(items)||items.length>200)throw new Error('Invalid items')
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
  return {batch,kind,index,total,time,cleared,items}
}

export function privateItem(message,now){
  const {kind,text,until}=message||{}
  if(!['Selected SMS','Call entry','Location'].includes(kind)||
    typeof text!=='string'||text.length>800||!text.trim()||
    !Number.isSafeInteger(until)||until<=now||until>now+65000)return null
  return {kind,text,until}
}
