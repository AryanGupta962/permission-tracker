import {guard,issue,viewer,bearer,connection,verify} from '../../lib/auth.mjs'
export const config={api:{bodyParser:{sizeLimit:'2kb'}}}
export default async function handler(req,res){
  if(!guard(req,res))return
  const secret=process.env.PUSHER_SECRET
  if(req.body?.join===true){
    const joined=verify(bearer(req),secret)
    if(!joined)return res.status(401).end()
    return res.json({...(await connection(joined.uid,joined.expiry)),id:joined.id,expiry:joined.expiry,permanent:joined.permanent})
  }
  const uid=await viewer(bearer(req))
  if(!uid)return res.status(401).end()
  const session=issue(secret,uid,Date.now(),{permanent:req.body?.permanent===true})
  res.json({...session,...(await connection(uid,session.expiry))})
}
