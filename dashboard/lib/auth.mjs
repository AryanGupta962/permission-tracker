import {createHmac,randomBytes,timingSafeEqual} from 'node:crypto'

const mac=(s,input)=>createHmac('sha256',s).update(input).digest('hex')
export function accounts(){
  return (process.env.VIEWER_UIDS||'').split(',').map(x=>x.trim()).filter(Boolean)
}
export const PERMANENT_EXPIRY=9999999999999

export function issue(secret,uid,now=Date.now(),{permanent=false}={}){
  const id=randomBytes(16).toString('hex')
  const expiry=permanent?PERMANENT_EXPIRY:now+900000
  const value=id+'.'+expiry
  const ownerPrefix=permanent?'owner-perm:':'owner:'
  const viewerPrefix=permanent?'viewer-perm:':'viewer:'
  return {id,expiry,permanent,token:value+'.'+mac(secret,ownerPrefix+uid+':'+value),
    proof:mac(secret,viewerPrefix+uid+':'+value)}
}
export function verify(token,secret,now=Date.now()){
  if(typeof token!=='string'||!/^[a-f0-9]{32}\.\d{13}\.[a-f0-9]{64}$/.test(token))return null
  const [id,expiry,sig]=token.split('.')
  const permanent=+expiry===PERMANENT_EXPIRY
  if(!permanent&&(+expiry<=now||+expiry>now+900000))return null
  const value=id+'.'+expiry
  const ownerPrefix=permanent?'owner-perm:':'owner:'
  const viewerPrefix=permanent?'viewer-perm:':'viewer:'
  for(const uid of accounts()){
    const expected=mac(secret,ownerPrefix+uid+':'+value)
    if(timingSafeEqual(Buffer.from(sig),Buffer.from(expected)))
      return {uid,id,expiry:+expiry,permanent,proof:mac(secret,viewerPrefix+uid+':'+value)}
  }
  return null
}
export function guard(req,res){
  res.setHeader('Cache-Control','private, no-store, max-age=0')
  if(req.method!=='POST'||req.headers['content-type']?.split(';')[0]?.trim().toLowerCase()!=='application/json'){
    res.status(400).end()
    return false
  }
  const env=process.env
  if(!env.PUSHER_APP_ID||!env.PUSHER_SECRET||!env.PUSHER_KEY||!env.PUSHER_CLUSTER||
     !env.NEXT_PUBLIC_FIREBASE_API_KEY||!env.NEXT_PUBLIC_FIREBASE_PROJECT_ID||!accounts().length){
    res.status(503).end()
    return false
  }
  return true
}
export function bearer(req){
  return /^Bearer ([^ ]+)$/.exec(req.headers.authorization||'')?.[1] || ''
}
export async function viewer(idToken){
  if(!idToken||idToken.length>5000)return null
  try{
    // Firebase validates the signature and token before we use any claims.
    const env=process.env
    const response=await fetch('https://identitytoolkit.googleapis.com/v1/accounts:lookup?key='+encodeURIComponent(env.NEXT_PUBLIC_FIREBASE_API_KEY),
      {method:'POST',body:JSON.stringify({idToken}),headers:{'Content-Type':'application/json'},cache:'no-store',signal:AbortSignal.timeout(7000)})
    if(!response.ok)return null
    const user=(await response.json()).users?.[0]
    const claims=JSON.parse(Buffer.from(idToken.split('.')[1],'base64url').toString())
    if(!user||user.disabled||!accounts().includes(user.localId)||claims.sub!==user.localId||
      claims.aud!==env.NEXT_PUBLIC_FIREBASE_PROJECT_ID||claims.iss!=='https://securetoken.google.com/'+claims.aud||
      !(claims.exp>Date.now()/1000)||(user.validSince&&(typeof claims.auth_time!=='number'||claims.auth_time<Number(user.validSince))))return null
    return user.localId
  }catch{return null}
}

export function connection(uid,expiry){
  const {PUSHER_KEY:key,PUSHER_CLUSTER:cluster,TURN_SECRET,TURN_URLS}=process.env
  const iceServers=[{urls:'stun:stun.l.google.com:19302'}]
  if(TURN_SECRET && TURN_URLS){
    const turnExpiry=Math.min(expiry,Date.now()+86400000)
    const username=Math.ceil(turnExpiry/1000)+':'+randomBytes(6).toString('hex')
    iceServers.push({urls:TURN_URLS.split(','),username,
      credential:createHmac('sha1',TURN_SECRET).update(username).digest('base64')})
  }
  return {key,cluster,iceServers,viewer:uid}
}
