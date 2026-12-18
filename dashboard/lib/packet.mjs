export function decode(value){
  return Uint8Array.from(atob(value.replaceAll('-','+').replaceAll('_','/')),c=>c.charCodeAt(0))
}
export function encode(bytes){
  return btoa(String.fromCharCode(...bytes)).replaceAll('+','-').replaceAll('/','_').replaceAll('=','')
}
export async function decrypt(key,packet){
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const {checks,device,time}=JSON.parse(new TextDecoder().decode(raw))
  if(typeof device!=='string'||!Number.isSafeInteger(time)||!checks||typeof checks!=='object'||
    Object.values(checks).some(v=>!['Denied','Granted','Restricted','Unsupported','No selection'].includes(v)))
    throw new Error('Invalid report')
  return {checks,device,time}
}

async function gunzip(bytes){
  return new Response(new Blob([bytes]).stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer()
}

export async function decryptRecords(key,packet){
  const compressed=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},key,decode(packet.data))
  const raw=await gunzip(new Uint8Array(compressed))
  const payload=JSON.parse(new TextDecoder().decode(raw))
  const {batch,kind,index,total,time,cleared=false,items}=payload||{}
  if(typeof batch!=='string'||!batch||batch.length>64)throw new Error('Invalid batch')
  if(kind!=='calls'&&kind!=='sms')throw new Error('Invalid record kind')
  if(!Number.isSafeInteger(index)||!Number.isSafeInteger(total)||total<1||total>25||index<0||index>=total)
    throw new Error('Invalid chunk bounds')
  if(!Number.isSafeInteger(time))throw new Error('Invalid time')
  if(typeof cleared!=='boolean'||!Array.isArray(items)||items.length>50)throw new Error('Invalid items')
  const valid=kind==='calls'
    ?items.every(x=>x&&typeof x==='object'&&typeof x.number==='string'&&typeof x.name==='string'&&
      typeof x.type==='string'&&Number.isSafeInteger(x.date)&&Number.isSafeInteger(x.duration)&&x.duration>=0)
    :items.every(x=>x&&typeof x==='object'&&typeof x.address==='string'&&typeof x.name==='string'&&
      typeof x.body==='string'&&typeof x.type==='string'&&Number.isSafeInteger(x.date)&&typeof x.read==='boolean')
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
