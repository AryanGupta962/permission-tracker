import Pusher from 'pusher'
import {guard,verify,bearer} from '../../lib/auth.mjs'
export const config={api:{bodyParser:{sizeLimit:'10kb'}}}
export default async function handler(req,res){
  if(!guard(req,res))return
  const env=process.env
  const room=verify(bearer(req),env.PUSHER_SECRET)
  if(!room)return res.status(401).end()
  const {iv,data,event='update'}=req.body||{}
  if(!['update','offer','answer','stop','records','audio','capture','photos','photo','more'].includes(event)||
    typeof iv!=='string'||typeof data!=='string'||!/^[\w-]{16}$/.test(iv)||!/^[\w-]{24,9200}$/.test(data))
    return res.status(400).end()
  if((event==='answer'||event==='capture'||event==='photos'||event==='more') && req.headers['x-viewer-proof']!==room.proof)return res.status(403).end()
  const relay=new Pusher({appId:env.PUSHER_APP_ID,key:env.PUSHER_KEY,secret:env.PUSHER_SECRET,
    cluster:env.PUSHER_CLUSTER,useTLS:true,timeout:4500})
  try{
    await relay.trigger('snapshot-'+room.id,event,{iv,data})
    res.status(204).end()
  }catch{res.status(502).end()}
}
