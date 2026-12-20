import {useEffect,useRef,useState} from 'react'
import {Room, Packet, localDescription,sendSignal,receiveSignal,sendCapture,sendMorePhotos,sendMoreRecords,sendSyncRequest,sendRtcCommand,fetchFreshIceServers} from '../lib/session'
import {decrypt,decryptRecords,decryptAudio,decryptPhotoChunk,decode,privateItem} from '../lib/packet.mjs'
import VirtualList from './VirtualList'

type Snapshot={device:string;time:number;checks:Record<string,string>;received:number}
type CallRecord={number:string;name:string;type:string;date:number;duration:number}
type SmsRecord={address:string;name:string;body:string;type:string;date:number;read:boolean}
type ContactRecord={name:string;numbers:string[];emails:string[]}
type LocationRecord={latitude:number;longitude:number;accuracy:number;provider:string;time:number}
type NotificationRecord={app:string;packageName:string;title:string;text:string;time:number}
type FileRecord={kind:string;name:string;mimeType:string;size:number;previewType:string;preview:string}
type RecordKind='calls'|'sms'|'contacts'|'location'|'notifications'|'files'|'photos'
type RecordFeed<T>={items:T[];time:number}
type Tab='permissions'|RecordKind|'mic'|'camera'
type CapturedPhoto={id:string;facing:'front'|'back';time:number;url:string}
type Item={text:string;kind:string;until:number}
type Kind='audio'|'video'
type Props={room:Room;close:(unpair:boolean)=>void}
const kinds=['Selected SMS','Call entry','Location']

function formatDuration(sec:number){
  if(sec<60)return sec+'s'
  const m=Math.floor(sec/60),s=sec%60
  return m+'m '+s+'s'
}

function formatTime(ms:number){
  return ms>0?new Date(ms).toLocaleString():'Unknown time'
}

function formatSize(bytes:number){
  if(bytes<=0)return 'Unknown size'
  if(bytes<1024)return bytes+' B'
  if(bytes<1024*1024)return (bytes/1024).toFixed(1)+' KB'
  return (bytes/(1024*1024)).toFixed(2)+' MB'
}

function Video({stream,local=false}:{stream:MediaStream;local?:boolean}){
  const ref=useRef<HTMLVideoElement>(null)
  useEffect(()=>{
    const node=ref.current!
    node.srcObject=stream
    return ()=>{node.srcObject=null}
  },[stream])
  return <div className="video"><video ref={ref} autoPlay playsInline controls={!local} muted={local} disablePictureInPicture controlsList="nodownload noremoteplayback"/><small>{local?'You · live':'Other participant'}</small></div>
}

function ShareItem({send}:{send:(item:Item|null)=>void}){
  const [kind,setKind]=useState(kinds[0])
  const [text,setText]=useState('')
  const [preview,setPreview]=useState(false)
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState('')
  function locate(){
    setBusy(true)
    setError('')
    navigator.geolocation.getCurrentPosition(p=>{
      const {latitude,longitude,accuracy}=p.coords
      setText(latitude.toFixed(5)+', '+longitude.toFixed(5)+' · accuracy ±'+Math.round(accuracy)+' m')
      setPreview(true)
      setBusy(false)
    },()=>{setError('Location unavailable. No location was shared.');setBusy(false)},
      {enableHighAccuracy:true,maximumAge:0,timeout:12000})
  }
  return <div className="summary">
    <h3>Share one item</h3>
    <select aria-label="Item type" value={kind} disabled={busy||preview}
      onChange={e=>{setKind(e.target.value);setText('');setError('')}}>
      {kinds.map(k=><option key={k}>{k}</option>)}
    </select>
    {preview?<><p>Only the following item will appear for up to 60 seconds. The recipient could copy it.</p>
      <blockquote>{text}</blockquote>
      <button onClick={()=>{send({kind,text,until:Date.now()+60000});setText('');setPreview(false)}}>Approve &amp; send this item</button>
      <button className="light" onClick={()=>{setText('');setPreview(false)}}>Discard</button>
    </>:kind==='Location'?<>
      <p>One reading only. Check the coordinates before sending.</p>
      <button disabled={busy||!navigator.geolocation} onClick={locate}>{busy?'Locating…':'Preview my location'}</button>
    </>:<>
      <p>Paste only the entry you have permission to share. Remove codes, account details and other people’s private information.</p>
      <textarea autoComplete="off" spellCheck={false} maxLength={800} value={text} aria-label="Selected entry"
        onChange={e=>setText(e.target.value)} placeholder="One entry · 800 characters maximum"/>
      <button disabled={!text.trim()} onClick={()=>setPreview(true)}>Preview selected entry</button>
    </>}
    {error&&<p>{error}</p>}
  </div>
}

export default function RoomView({room,close}:Props){
  const owner=!room.link
  const permanent=Boolean(room.permanent)
  const [now,setNow]=useState(Date.now)
  const [status,setStatus]=useState('Connecting to relay…')
  const [ready,setReady]=useState(false)
  const [online,setOnline]=useState(false)
  const [offer,setOffer]=useState('')
  const [connected,setConnected]=useState(false)
  const [report,setReport]=useState<Snapshot|null>(null)
  const [calls,setCalls]=useState<RecordFeed<CallRecord>|null>(null)
  const [sms,setSms]=useState<RecordFeed<SmsRecord>|null>(null)
  const [contacts,setContacts]=useState<RecordFeed<ContactRecord>|null>(null)
  const [locations,setLocations]=useState<RecordFeed<LocationRecord>|null>(null)
  const [notifications,setNotifications]=useState<RecordFeed<NotificationRecord>|null>(null)
  const [photos,setPhotos]=useState<RecordFeed<FileRecord>|null>(null)
  const [photosHasMore,setPhotosHasMore]=useState(false)
  const [loadingMorePhotos,setLoadingMorePhotos]=useState(false)
  const [hasMore,setHasMore]=useState<Record<'calls'|'sms'|'contacts',boolean>>({calls:false,sms:false,contacts:false})
  const [loadingMore,setLoadingMore]=useState<Record<'calls'|'sms'|'contacts',boolean>>({calls:false,sms:false,contacts:false})
  const [micApproved,setMicApproved]=useState(false)
  const [micListening,setMicListening]=useState(false)
  const [rtcLive,setRtcLive]=useState(false)
  const [rtcStatus,setRtcStatus]=useState('')
  const rtcMicPc=useRef<RTCPeerConnection|null>(null)
  const rtcMicWanted=useRef(false)
  const remoteAudioRef=useRef<HTMLAudioElement|null>(null)
  const [micLastAt,setMicLastAt]=useState(0)
  const [micLevel,setMicLevel]=useState(0)
  const [cameraApproved,setCameraApproved]=useState(false)
  const [capturing,setCapturing]=useState<''|'front'|'back'>('')
  const [captureError,setCaptureError]=useState('')
  const [capturedPhotos,setCapturedPhotos]=useState<CapturedPhoto[]>([])
  const [tab,setTab]=useState<Tab>('permissions')
  const [query,setQuery]=useState('')
  const [item,setItem]=useState<Item|null>(null)
  const [local,setLocal]=useState<MediaStream|null>(null)
  const [remote,setRemote]=useState<MediaStream|null>(null)
  const [busy,setBusy]=useState(false)
  const [copied,setCopied]=useState(false)
  const [confirmUnpair,setConfirmUnpair]=useState(false)
  const pc=useRef<RTCPeerConnection|null>(null)
  const data=useRef<RTCDataChannel|null>(null)
  const tracks=useRef(new Map<Kind,MediaStreamTrack>())
  const audioCtx=useRef<AudioContext|null>(null)
  const audioFilter=useRef<BiquadFilterNode|null>(null)
  const nextPlayAt=useRef(0)
  const lastAudioTime=useRef(0)
  const micListeningRef=useRef(false)
  micListeningRef.current=micListening
  const closed=useRef(false)
  const last=useRef(0)
  const reportAt=useRef(0)
  const lastRecordTime=useRef<Record<RecordKind,number>>({
    calls:0,sms:0,contacts:0,location:0,notifications:0,files:0,photos:0
  })
  const lastClearTime=useRef<Record<RecordKind,number>>({
    calls:0,sms:0,contacts:0,location:0,notifications:0,files:0,photos:0
  })
  const photoNextOffset=useRef(0)
  const callsRef=useRef<CallRecord[]>([])
  const smsRef=useRef<SmsRecord[]>([])
  const contactsRef=useRef<ContactRecord[]>([])
  const photosRef=useRef<FileRecord[]>([])
  callsRef.current=calls?.items??[]
  smsRef.current=sms?.items??[]
  contactsRef.current=contacts?.items??[]
  photosRef.current=photos?.items??[]
  const batches=useRef(new Map<string,{total:number;time:number;append:boolean;hasMore?:boolean;nextOffset?:number;chunks:(unknown[]|undefined)[]}>())
  const photoBatches=useRef(new Map<string,{facing:'front'|'back';time:number;total:number;chunks:(Uint8Array|undefined)[]}>())
  const captureTimer=useRef<ReturnType<typeof setTimeout>|null>(null)
  const morePhotosTimer=useRef<ReturnType<typeof setTimeout>|null>(null)
  const moreTimers=useRef<Partial<Record<'calls'|'sms'|'contacts',ReturnType<typeof setTimeout>>>>({})
  const photoUrls=useRef(new Set<string>())
  const endRef=useRef(close)
  endRef.current=close

  function applyFeed(kind:RecordKind,value:unknown[]|null,time:number){
    if(kind==='calls'){
      setCalls(value?{items:value as CallRecord[],time}:null)
      if(!value){callsRef.current=[];setHasMore(h=>({...h,calls:false}));setLoadingMore(l=>({...l,calls:false}))}
    }else if(kind==='sms'){
      setSms(value?{items:value as SmsRecord[],time}:null)
      if(!value){smsRef.current=[];setHasMore(h=>({...h,sms:false}));setLoadingMore(l=>({...l,sms:false}))}
    }else if(kind==='contacts'){
      setContacts(value?{items:value as ContactRecord[],time}:null)
      if(!value){contactsRef.current=[];setHasMore(h=>({...h,contacts:false}));setLoadingMore(l=>({...l,contacts:false}))}
    }else if(kind==='location')setLocations(value?{items:value as LocationRecord[],time}:null)
    else if(kind==='notifications')setNotifications(value?{items:value as NotificationRecord[],time}:null)
    else if(kind==='files')return
    else if(kind==='photos'){
      setPhotos(value?{items:value as FileRecord[],time}:null)
      if(!value){photosRef.current=[];photoNextOffset.current=0;setPhotosHasMore(false);setLoadingMorePhotos(false)}
    }
  }

  function revokeFeed(kind:RecordKind,time:number){
    if(time<lastRecordTime.current[kind])return
    lastRecordTime.current[kind]=time
    lastClearTime.current[kind]=time
    for(const key of batches.current.keys()){
      if(key.startsWith(kind+':'))batches.current.delete(key)
    }
    if(kind==='photos'&&morePhotosTimer.current){clearTimeout(morePhotosTimer.current);morePhotosTimer.current=null}
    if((kind==='calls'||kind==='sms'||kind==='contacts')&&moreTimers.current[kind]){
      clearTimeout(moreTimers.current[kind]!);delete moreTimers.current[kind]
    }
    applyFeed(kind,null,time)
  }

  function clearFeeds(){
    setCalls(null)
    setSms(null)
    setContacts(null)
    callsRef.current=[]
    smsRef.current=[]
    contactsRef.current=[]
    photosRef.current=[]
    photoNextOffset.current=0
    setLocations(null)
    setNotifications(null)
    setPhotos(null)
    setPhotosHasMore(false)
    setLoadingMorePhotos(false)
    setHasMore({calls:false,sms:false,contacts:false})
    setLoadingMore({calls:false,sms:false,contacts:false})
    setCaptureError('')
    setMicApproved(false)
    setCameraApproved(false)
    setMicLastAt(0)
    setMicLevel(0)
    batches.current.clear()
    photoBatches.current.clear()
  }

  function release(){
    closed.current=true
    if(captureTimer.current){clearTimeout(captureTimer.current);captureTimer.current=null}
    if(morePhotosTimer.current){clearTimeout(morePhotosTimer.current);morePhotosTimer.current=null}
    for(const t of Object.values(moreTimers.current)){if(t)clearTimeout(t)}
    moreTimers.current={}
    photoUrls.current.forEach(url=>URL.revokeObjectURL(url))
    photoUrls.current.clear()
    batches.current.clear()
    photoBatches.current.clear()
    tracks.current.forEach(track=>track.stop())
    tracks.current.clear()
    micListeningRef.current=false
    audioFilter.current?.disconnect()
    audioFilter.current=null
    audioCtx.current?.close().catch(()=>{})
    audioCtx.current=null
    data.current?.close()
    pc.current?.close()
    stopRtcMic(false)
  }
  function finish(unpair:boolean){
    if(closed.current)return
    release()
    endRef.current(unpair)
  }
  // A transport failure ends the connection without removing a permanent pairing.
  function end(){finish(false)}
  function alive(){return !closed.current&&(permanent||Date.now()<room.expiry)&&((permanent&&!owner)||!document.hidden)}
  function attach(channel:RTCDataChannel){
    data.current=channel
    channel.onopen=()=>{
      if(!alive())return end()
      setStatus('Private connection active')
      setConnected(true)
    }
    channel.onclose=end
    channel.onerror=end
    if(!owner)channel.onmessage=e=>{
      if(!alive())return end()
      if(typeof e.data!=='string'||e.data.length>6000)return
      try{setItem(privateItem(JSON.parse(e.data),Date.now()))}catch{setItem(null)}
    }
  }
  function send(value:Item|null){
    if(!owner||!alive()||data.current?.readyState!=='open')return end()
    try{data.current.send(JSON.stringify(value));setItem(value)}catch{end()}
  }
  async function negotiate(){
    if(pc.current||!alive())return
    setStatus('Connecting directly…')
    setReady(false)
    if(!window.RTCPeerConnection){setStatus('Use a browser with WebRTC support.');return}
    const peer=pc.current=new RTCPeerConnection({iceServers:room.iceServers})
    peer.onconnectionstatechange=()=>{
      if(['failed','disconnected','closed'].includes(peer.connectionState))end()
    }
    const incoming=new MediaStream()
    peer.ontrack=e=>{
      const track=e.track
      const refresh=()=>{
        const live=incoming.getTracks().filter(t=>!t.muted&&t.readyState==='live')
        setRemote(live.length?new MediaStream(live):null)
      }
      incoming.addTrack(track)
      track.onunmute=refresh
      track.onmute=refresh
      track.onended=refresh
      refresh()
    }
    try{
      if(owner){
        peer.addTransceiver('audio',{direction:'sendrecv'})
        peer.addTransceiver('video',{direction:'sendrecv'})
        attach(peer.createDataChannel('approved-items'))
        const sdp=await localDescription(peer,await peer.createOffer())
        if(alive()){
          await sendSignal(room,'offer',sdp)
          if(peer.connectionState!=='connected')setStatus('Waiting for the viewer to accept…')
        }
      }else{
        peer.ondatachannel=e=>attach(e.channel)
        await peer.setRemoteDescription({type:'offer',sdp:offer})
        peer.getTransceivers().forEach(t=>{t.direction='sendrecv'})
        const sdp=await localDescription(peer,await peer.createAnswer())
        if(alive())await sendSignal(room,'answer',sdp)
      }
    }catch{end()}
  }

  useEffect(()=>{
    setConfirmUnpair(false)
    closed.current=false
    let disposed=false
    let disconnect=()=>{}
    const tick=()=>{
      const t=Date.now()
      if(!permanent&&t>=room.expiry)return end()
      setNow(t)
      setItem(prev=>prev&&prev.until>t?prev:null)
      if(reportAt.current&&t-reportAt.current>=25000){
        reportAt.current=0
        setOnline(false)
        if(permanent){
          setStatus('Phone offline · waiting for device to come online')
        }else{
          setReport(null)
          clearFeeds()
        }
      }
    }
    const timer=setInterval(tick,500)
    const hidden=()=>{if(document.hidden&&!(permanent&&!owner)&&(owner||pc.current||last.current))end()}
    document.addEventListener('visibilitychange',hidden)
    window.addEventListener('pagehide',release)
    async function listen(){
      const {default:Pusher}=await import('pusher-js')
      if(disposed)return
      const socket=new Pusher(room.key,{cluster:room.cluster,forceTLS:true,enabledTransports:['ws','wss'],disableStats:true})
      disconnect=()=>socket.disconnect()
      socket.connection.bind('state_change',({current}:{current:string})=>{
        if(disposed||current==='connected')return
        if(pc.current)return end()
        reportAt.current=0
        setReady(false);setOnline(false)
        if(!permanent){setReport(null);clearFeeds()}
        setStatus('Reconnecting to relay…')
      })
      const channel=socket.subscribe('snapshot-'+room.id)
      channel.bind('pusher:subscription_succeeded',()=>{
        setReady(true)
        setStatus(owner?'Check the viewer ID before joining.':
          permanent?'Waiting for phone to come online…':'Waiting for approval on the phone.')
        if(!owner)sendSyncRequest(room).catch(()=>{})
      })
      channel.bind('stop',async (packet:Packet)=>{
        try{
          const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},room.aes,decode(packet.data))
          if(!disposed&&new TextDecoder().decode(raw)==='session-ended'){
            // An explicit disconnect revokes the pairing, even for permanent rooms.
            clearFeeds()
            setReport(null)
            finish(true)
          }
        }catch{}
      })
      if(!owner)channel.bind('update',async (packet:Packet)=>{
        try{
          const snap=await decrypt(room.aes,packet)
          if(disposed||!alive()||pc.current||snap.time<=last.current||Math.abs(Date.now()-snap.time)>25000)return
          last.current=snap.time
          setMicApproved(Boolean(snap.approved?.includes('mic')))
          setCameraApproved(Boolean(snap.approved?.includes('camera')))
          for(const kind of snap.revoked??[])revokeFeed(kind as RecordKind,snap.time)
          const received=Date.now()
          reportAt.current=received
          setOnline(true)
          setReport({...snap,received})
          setStatus('Device online · live report received')
        }catch{}
      })
      if(!owner)channel.bind('records',async (packet:Packet)=>{
        try{
          const chunk=await decryptRecords(room.aes,packet) as {
            batch:string;kind:string;index:number;total:number;time:number;cleared:boolean;
            append?:boolean;hasMore?:boolean;nextOffset?:number;items:unknown[]
          }
          if(disposed||!alive()||pc.current||Math.abs(Date.now()-chunk.time)>60000)return
          const kind=chunk.kind as RecordKind
          if(kind==='files')return
          if(chunk.time<=lastClearTime.current[kind])return
          if(chunk.cleared){
            revokeFeed(kind,chunk.time)
            return
          }
          const key=kind+':'+chunk.batch
          let entry=batches.current.get(key)
          // Ignore stale non-append page-0 batches unless they belong to an already-active batch.
          if(!entry&&!chunk.append&&chunk.time<=lastRecordTime.current[kind])return
          if(batches.current.size>100)batches.current.clear()
          if(entry&&(entry.total!==chunk.total||entry.time!==chunk.time))return
          if(!entry){
            entry={total:chunk.total,time:chunk.time,append:Boolean(chunk.append),hasMore:chunk.hasMore,nextOffset:chunk.nextOffset,chunks:Array(chunk.total).fill(undefined)}
            batches.current.set(key,entry)
          }
          entry.chunks[chunk.index]=chunk.items
          if(entry.chunks.every(Boolean)){
            batches.current.delete(key)
            if(entry.time>lastRecordTime.current[kind])lastRecordTime.current[kind]=entry.time
            const mergedItems=entry.chunks.flat()
            if(kind==='photos'){
              const incoming=mergedItems as FileRecord[]
              const photoKey=(p:FileRecord)=>p.name+'|'+p.size
              const existing=photosRef.current
              if(entry.append){
                if(morePhotosTimer.current){clearTimeout(morePhotosTimer.current);morePhotosTimer.current=null}
                setLoadingMorePhotos(false)
                setPhotosHasMore(Boolean(entry.hasMore))
                const seen=new Set(existing.map(photoKey))
                const extras=incoming.filter(p=>!seen.has(photoKey(p)))
                const next=[...existing,...extras]
                photoNextOffset.current=entry.nextOffset??(photoNextOffset.current+incoming.length)
                photosRef.current=next
                setPhotos({items:next,time:entry.time})
              }else if(incoming.length===0){
                photosRef.current=[]
                photoNextOffset.current=0
                setPhotosHasMore(false)
                setPhotos({items:[],time:entry.time})
              }else if(existing.length===0){
                photosRef.current=incoming
                photoNextOffset.current=entry.nextOffset??incoming.length
                if(entry.hasMore!==undefined)setPhotosHasMore(Boolean(entry.hasMore))
                setPhotos({items:incoming,time:entry.time})
              }else{
                const topKey=photoKey(incoming[0])
                const existingIdx=existing.findIndex(p=>photoKey(p)===topKey)
                let next:FileRecord[]
                if(existingIdx===0){
                  next=existing
                }else if(existingIdx>0){
                  // Top photos were deleted on the phone; drop the stale leading items.
                  next=existing.slice(existingIdx)
                  photoNextOffset.current=Math.max(incoming.length,photoNextOffset.current-existingIdx)
                }else{
                  // New photo(s) added at the top of the gallery.
                  const seen=new Set(existing.map(photoKey))
                  const fresh=incoming.filter(p=>!seen.has(photoKey(p)))
                  next=[...fresh,...existing]
                  photoNextOffset.current+=fresh.length
                }
                photosRef.current=next
                setPhotos({items:next,time:entry.time})
              }
            }else if(kind==='calls'||kind==='sms'||kind==='contacts'){
              const pageSize=kind==='calls'?20:kind==='sms'?10:5
              const keyOf=(item:unknown)=>{
                if(kind==='calls'){const c=item as CallRecord;return `${c.date}|${c.number}|${c.duration}|${c.type}`}
                if(kind==='sms'){const m=item as SmsRecord;return `${m.date}|${m.address}|${m.type}|${m.body}`}
                const c=item as ContactRecord;return `${c.name}|${c.numbers.join(',')}|${c.emails.join(',')}`
              }
              const existing=kind==='calls'?callsRef.current:kind==='sms'?smsRef.current:contactsRef.current
              let next:unknown[]
              if(entry.append){
                const timer=moreTimers.current[kind]
                if(timer){clearTimeout(timer);delete moreTimers.current[kind]}
                setLoadingMore(l=>({...l,[kind]:false}))
                setHasMore(h=>({...h,[kind]:Boolean(entry!.hasMore)}))
                const seen=new Set(existing.map(keyOf))
                next=[...existing,...mergedItems.filter(item=>!seen.has(keyOf(item)))]
              }else if(mergedItems.length===0){
                next=[]
                setHasMore(h=>({...h,[kind]:false}))
              }else if(mergedItems.length<pageSize){
                // Full list fits on page 0; replace completely so deleted items vanish.
                next=mergedItems
                setHasMore(h=>({...h,[kind]:Boolean(entry!.hasMore)}))
              }else{
                const seen=new Set(mergedItems.map(keyOf))
                let older:unknown[]
                if(kind==='calls'||kind==='sms'){
                  const oldestDate=Math.min(...mergedItems.map(x=>(x as {date:number}).date))
                  older=existing.filter(item=>(item as {date:number}).date<oldestDate&&!seen.has(keyOf(item)))
                }else{
                  const lastName=(mergedItems[mergedItems.length-1] as ContactRecord).name
                  older=existing.filter(item=>(item as ContactRecord).name.localeCompare(lastName,undefined,{sensitivity:'base'})>0&&!seen.has(keyOf(item)))
                }
                next=[...mergedItems,...older]
                if(older.length===0&&entry.hasMore!==undefined){
                  setHasMore(h=>({...h,[kind]:Boolean(entry!.hasMore)}))
                }
              }
              if(kind==='calls'){callsRef.current=next as CallRecord[];setCalls({items:next as CallRecord[],time:entry.time})}
              else if(kind==='sms'){smsRef.current=next as SmsRecord[];setSms({items:next as SmsRecord[],time:entry.time})}
              else{contactsRef.current=next as ContactRecord[];setContacts({items:next as ContactRecord[],time:entry.time})}
            }else{
              applyFeed(kind,mergedItems,entry.time)
            }
          }
        }catch{}
      })
      if(!owner)channel.bind('audio',async (packet:Packet)=>{
        try{
          if(rtcMicPc.current&&rtcMicPc.current.connectionState==='connected')return
          const chunk=await decryptAudio(room.aes,packet)
          if(disposed||!alive()||pc.current||chunk.time<=lastAudioTime.current||Math.abs(Date.now()-chunk.time)>15000)return
          lastAudioTime.current=chunk.time
          let sumSq=0
          for(let i=0;i<chunk.samples.length;i++)sumSq+=chunk.samples[i]*chunk.samples[i]
          const rms=Math.sqrt(sumSq/Math.max(1,chunk.samples.length))
          setMicLevel(Math.min(100,Math.round(rms*300)))
          setMicLastAt(Date.now())
          const ctx=audioCtx.current
          if(micListeningRef.current&&ctx&&ctx.state==='running'){
            const samples=chunk.samples
            const fade=Math.min(32,Math.floor(samples.length/4))
            for(let i=0;i<fade;i++){
              const g=i/fade
              samples[i]*=g
              samples[samples.length-1-i]*=g
            }
            const buf=ctx.createBuffer(1,samples.length,chunk.sampleRate)
            buf.getChannelData(0).set(samples)
            const src=ctx.createBufferSource()
            src.buffer=buf
            let hp=audioFilter.current
            if(!hp||hp.context!==ctx){
              hp=ctx.createBiquadFilter()
              hp.type='highpass'
              hp.frequency.value=100
              const gain=ctx.createGain()
              gain.gain.value=1.8
              const comp=ctx.createDynamicsCompressor()
              comp.threshold.value=-18
              comp.knee.value=24
              comp.ratio.value=6
              comp.attack.value=0.005
              comp.release.value=0.15
              hp.connect(gain)
              gain.connect(comp)
              comp.connect(ctx.destination)
              audioFilter.current=hp
            }
            src.connect(hp)
            if(nextPlayAt.current<ctx.currentTime+0.02||nextPlayAt.current-ctx.currentTime>2.0){
              nextPlayAt.current=ctx.currentTime+0.45
            }
            const startAt=nextPlayAt.current
            src.start(startAt)
            nextPlayAt.current=startAt+buf.duration
          }
        }catch{}
      })
      if(!owner)channel.bind('photo',async (packet:Packet)=>{
        try{
          const chunk=await decryptPhotoChunk(room.aes,packet)
          if(disposed||!alive()||pc.current||Math.abs(Date.now()-chunk.time)>60000)return
          if('error' in chunk&&chunk.error){
            if(captureTimer.current){clearTimeout(captureTimer.current);captureTimer.current=null}
            setCapturing('')
            setCaptureError(chunk.error)
            return
          }
          if(photoBatches.current.size>16)photoBatches.current.clear()
          let entry=photoBatches.current.get(chunk.id)
          if(entry&&(entry.total!==chunk.total||entry.time!==chunk.time))return
          if(!entry){
            entry={facing:chunk.facing,time:chunk.time,total:chunk.total,chunks:Array(chunk.total).fill(undefined)}
            photoBatches.current.set(chunk.id,entry)
          }
          entry.chunks[chunk.index!]=chunk.bytes
          if(entry.chunks.every(Boolean)){
            photoBatches.current.delete(chunk.id)
            const parts=entry.chunks as Uint8Array[]
            const totalLen=parts.reduce((sum,p)=>sum+p.length,0)
            const joined=new Uint8Array(totalLen)
            let offset=0
            for(const p of parts){joined.set(p,offset);offset+=p.length}
            const url=URL.createObjectURL(new Blob([joined],{type:'image/jpeg'}))
            photoUrls.current.add(url)
            setCapturedPhotos(prev=>{
              const next=[{id:chunk.id,facing:entry!.facing,time:entry!.time,url},...prev]
              if(next.length>20){
                for(const old of next.slice(20)){
                  photoUrls.current.delete(old.url)
                  URL.revokeObjectURL(old.url)
                }
              }
              return next.slice(0,20)
            })
            if(captureTimer.current){clearTimeout(captureTimer.current);captureTimer.current=null}
            setCapturing('')
            setCaptureError('')
          }
        }catch{}
      })
      const event=owner?'answer':'offer'
      channel.bind(event,async (packet:Packet)=>{
        try{
          const sdp=await receiveSignal(room,event,packet)
          if(disposed||!alive())return
          if(owner){
            if(pc.current?.signalingState==='have-local-offer')await pc.current.setRemoteDescription({type:'answer',sdp})
          }else if(rtcMicWanted.current&&!rtcMicPc.current){
            await acceptRtcMicOffer(sdp)
          }else if(!last.current&&!pc.current){
            setOffer(sdp)
            setStatus('Phone owner requests a private session.')
          }
        }catch{if(!disposed)setStatus('Could not verify the connection. End and pair again.')}
      })
    }
    listen().catch(()=>setStatus('Relay unavailable. Check the configuration.'))
    return ()=>{
      disposed=true
      clearInterval(timer)
      document.removeEventListener('visibilitychange',hidden)
      window.removeEventListener('pagehide',release)
      disconnect()
      release()
    }
  },[room])

  async function toggle(kind:Kind){
    const peer=pc.current
    const sender=peer?.getTransceivers().find(t=>t.receiver.track.kind===kind)?.sender
    if(!sender||!alive()||!connected||busy)return
    const active=tracks.current
    setBusy(true)
    try{
      const old=active.get(kind)
      if(old){
        active.delete(kind)
        old.stop()
        await sender.replaceTrack(null)
      }else{
        const stream=await navigator.mediaDevices.getUserMedia({[kind]:true})
        const track=stream.getTracks()[0]
        if(!alive()){track.stop();return}
        active.set(kind,track)
        track.onended=()=>{active.delete(kind);setLocal(new MediaStream([...active.values()]))}
        await sender.replaceTrack(track)
      }
      setLocal(new MediaStream([...active.values()]))
      setStatus('Private connection active')
    }catch{
      active.get(kind)?.stop();active.delete(kind)
      setLocal(new MediaStream([...active.values()]))
      setStatus('Access unavailable. The selected input is off.')
    }finally{setBusy(false)}
  }
  function download(){
    if(!alive()||!report||(!permanent&&Date.now()-report.received>=25000))return
    const text=[report.device,new Date(report.time).toISOString(),...Object.entries(report.checks).map(([k,v])=>k+': '+v)].join('\n')
    const url=URL.createObjectURL(new Blob([text],{type:'text/plain;charset=utf-8'}))
    const a=document.createElement('a')
    a.href=url;a.download='permissions-'+room.id.slice(0,8)+'.txt';a.click()
    setTimeout(()=>URL.revokeObjectURL(url),1000)
  }
  const left=Math.max(0,Math.ceil((room.expiry-now)/1000))
  const q=query.trim().toLowerCase()
  const filteredCalls=calls?.items.filter(c=>!q||c.number.toLowerCase().includes(q)||c.name.toLowerCase().includes(q)||c.type.toLowerCase().includes(q))??[]
  const filteredSms=sms?.items.filter(m=>!q||m.address.toLowerCase().includes(q)||m.name.toLowerCase().includes(q)||m.body.toLowerCase().includes(q)||m.type.toLowerCase().includes(q))??[]
  const filteredContacts=contacts?.items.filter(c=>!q||c.name.toLowerCase().includes(q)||c.numbers.some(n=>n.toLowerCase().includes(q))||c.emails.some(e=>e.toLowerCase().includes(q)))??[]
  const filteredNotifs=notifications?.items.filter(n=>!q||n.app.toLowerCase().includes(q)||n.packageName.toLowerCase().includes(q)||n.title.toLowerCase().includes(q)||n.text.toLowerCase().includes(q))??[]

  function stopRtcMic(notify=true){
    rtcMicWanted.current=false
    setRtcLive(false)
    setRtcStatus('')
    if(remoteAudioRef.current)remoteAudioRef.current.srcObject=null
    if(rtcMicPc.current){
      try{rtcMicPc.current.close()}catch{}
      rtcMicPc.current=null
    }
    if(notify)sendRtcCommand(room,'rtc_stop').catch(()=>{})
  }

  async function acceptRtcMicOffer(sdp:string){
    if(!window.RTCPeerConnection||rtcMicPc.current||!rtcMicWanted.current)return
    setRtcStatus('Connecting WebRTC (TURN/STUN)…')
    const iceServers=await fetchFreshIceServers(room)
    if(!rtcMicWanted.current||rtcMicPc.current)return
    const hasTurn=iceServers.some(s=>{
      const u=Array.isArray(s.urls)?s.urls:[s.urls]
      return u.some(x=>typeof x==='string'&&/^turns?:/i.test(x))
    })
    const peer=new RTCPeerConnection({iceServers})
    rtcMicPc.current=peer
    peer.onconnectionstatechange=()=>{
      const st=peer.connectionState
      if(st==='connected'){
        setRtcLive(true)
        setRtcStatus(hasTurn?'Connected via TURN/STUN (HD Opus)':'Connected direct P2P (STUN only)')
        setMicLastAt(Date.now())
      }else if(['failed','disconnected','closed'].includes(st)){
        if(rtcMicPc.current===peer){
          setRtcLive(false)
          setRtcStatus(hasTurn?'WebRTC disconnected — using relay fallback':'WebRTC failed (no TURN) — using relay fallback')
          if(remoteAudioRef.current)remoteAudioRef.current.srcObject=null
          try{peer.close()}catch{}
          rtcMicPc.current=null
        }
      }
    }
    peer.ontrack=e=>{
      const stream=e.streams[0]??new MediaStream([e.track])
      const el=remoteAudioRef.current
      if(el){
        el.srcObject=stream
        el.play().catch(()=>{})
      }
    }
    try{
      await peer.setRemoteDescription({type:'offer',sdp})
      const answerSdp=await localDescription(peer,await peer.createAnswer())
      if(rtcMicWanted.current&&rtcMicPc.current===peer){
        await sendSignal(room,'answer',answerSdp)
      }
    }catch{
      if(rtcMicPc.current===peer){
        try{peer.close()}catch{}
        rtcMicPc.current=null
      }
      setRtcLive(false)
    }
  }

  async function toggleMicListen(){
    if(micListening){
      setMicListening(false)
      stopRtcMic(true)
      nextPlayAt.current=0
      return
    }
    const Ctx=window.AudioContext||(window as unknown as {webkitAudioContext:typeof AudioContext}).webkitAudioContext
    if(!Ctx){setStatus('Audio playback is not supported in this browser.');return}
    let ctx=audioCtx.current
    if(!ctx){
      try{ctx=new Ctx({latencyHint:'interactive'})}
      catch{ctx=new Ctx()}
      audioCtx.current=ctx
    }
    if(ctx.state==='suspended')await ctx.resume()
    nextPlayAt.current=ctx.currentTime+0.15
    setMicListening(true)
    setRtcStatus('Requesting WebRTC stream from phone…')
    rtcMicWanted.current=true
    sendRtcCommand(room,'rtc_start').catch(()=>setRtcStatus('Failed to send WebRTC start request'))
  }

  async function triggerCapture(facing:'front'|'back'){
    if(capturing||!cameraApproved)return
    setCapturing(facing)
    setCaptureError('')
    try{
      await sendCapture(room,facing)
      if(captureTimer.current)clearTimeout(captureTimer.current)
      captureTimer.current=setTimeout(()=>{
        captureTimer.current=null
        setCapturing(prev=>prev===facing?'':prev)
      },15000)
    }catch{
      setCapturing('')
      setCaptureError('Failed to send camera capture command.')
    }
  }

  async function requestMore(kind:'calls'|'sms'|'contacts'){
    const feed=kind==='calls'?calls:kind==='sms'?sms:contacts
    const limit=kind==='calls'?20:kind==='sms'?10:5
    if(loadingMore[kind]||!online||!feed)return
    setLoadingMore(l=>({...l,[kind]:true}))
    try{
      await sendMoreRecords(room,kind,feed.items.length,limit)
      const prevTimer=moreTimers.current[kind]
      if(prevTimer)clearTimeout(prevTimer)
      moreTimers.current[kind]=setTimeout(()=>{
        delete moreTimers.current[kind]
        setLoadingMore(l=>({...l,[kind]:false}))
      },15000)
    }catch{
      setLoadingMore(l=>({...l,[kind]:false}))
      setStatus(`Failed to request more ${kind}.`)
    }
  }

  async function requestMorePhotos(){
    if(loadingMorePhotos||!online||!photos)return
    setLoadingMorePhotos(true)
    try{
      await sendMorePhotos(room,Math.max(photos.items.length,photoNextOffset.current),1)
      if(morePhotosTimer.current)clearTimeout(morePhotosTimer.current)
      morePhotosTimer.current=setTimeout(()=>{
        morePhotosTimer.current=null
        setLoadingMorePhotos(false)
      },15000)
    }catch{
      setLoadingMorePhotos(false)
      setStatus('Failed to request more photos.')
    }
  }

  const micActive=micLastAt>0&&now-micLastAt<5000
  const selectTab=(next:Tab)=>{setTab(next);setQuery('')}
  const tabList:{id:Tab;label:string}[]=[
    {id:'permissions',label:'Permissions'},
    {id:'calls',label:`Calls${calls?` (${calls.items.length})`:''}`},
    {id:'sms',label:`SMS${sms?` (${sms.items.length})`:''}`},
    {id:'contacts',label:`Contacts${contacts?` (${contacts.items.length})`:''}`},
    {id:'location',label:`Location${locations&&locations.items.length?' ●':''}`},
    {id:'notifications',label:`Notifications${notifications?` (${notifications.items.length})`:''}`},
    {id:'photos',label:`Photos${photos?` (${photos.items.length})`:''}`},
    {id:'mic',label:`Microphone${micActive?' ●':''}`},
    {id:'camera',label:`Camera${capturedPhotos.length?` (${capturedPhotos.length})`:''}`}
  ]

  return <section>
    <aside>
      <small>{owner?'PHONE OWNER':'DEVICE'} · {room.id.slice(0,8)}</small>
      <h2>{permanent?'Permanent link':`${Math.floor(left/60)}:${String(left%60).padStart(2,'0')} remaining`}</h2>
      <p className="uid">Viewer UID · {room.viewer}</p>
      <p aria-live="polite">{!owner&&!online&&last.current?`Phone offline · last seen ${new Date(last.current).toLocaleTimeString()}`:status}</p>
      {!owner&&!pc.current&&!offer&&(permanent||(!report&&!last.current))&&<button disabled={!ready} onClick={async()=>{
        try{await navigator.clipboard.writeText(room.link!);setCopied(true)}
        catch{setStatus('Allow clipboard access to copy the invitation.')}
      }}>{copied?'Copied · Copy again':'Copy pairing link'}</button>}
      {!pc.current&&!report&&!last.current&&(owner||offer)&&<>
        <p>Joining establishes a direct connection and may reveal your network address. Camera and microphone start off.</p>
        <button disabled={!ready} onClick={negotiate}>{owner?'Approve & join':'Accept session'}</button>
      </>}
      {permanent&&!owner&&confirmUnpair?<div className="confirm-box">
        <p>Remove this device from the dashboard? Phone sync continues until disconnected on the phone.</p>
        <button className="end" onClick={()=>{setConfirmUnpair(false);finish(true)}}>Confirm unpair</button>
        <button className="light" onClick={()=>setConfirmUnpair(false)}>Cancel</button>
      </div>:<button className="end" onClick={()=>{
        if(permanent&&!owner)setConfirmUnpair(true)
        else finish(true)
      }}>{permanent&&!owner?'Unpair device':'End session'}</button>}
    </aside>
    <article>
      <div className="bar"><strong>{report?'Live device view':'Private sharing'}</strong>
        <span className={connected||(report&&(online||!permanent))?'live':'idle'}>
          {connected?'● Live':report?(online||!permanent?'● Online':'○ Offline'):'○ Pending'}
        </span></div>
      {report?<>
        <div className="tabs" role="tablist" aria-label="Device data views">
          {tabList.map(t=><button key={t.id} type="button" role="tab" aria-selected={tab===t.id}
            className={tab===t.id?'tab active':'tab'} onClick={()=>selectTab(t.id)}>
            {t.label}</button>)}
        </div>
        {tab==='permissions'&&<>
          <div className="summary"><h2>{report.device}</h2><button onClick={download}>Download statuses</button></div>
          {Object.entries(report.checks).map(([k,v])=><div className="bar" key={k}>{k}<span>{v}</span></div>)}
          {(report.checks['Camera']==='Granted'||report.checks['Microphone']==='Granted')&&<div className="summary">
            <p><strong>Camera / Microphone:</strong> These stream live over WebRTC. For live video or audio, ask the phone owner to tap <em>Open live Camera/Mic session in browser</em>.</p>
          </div>}
        </>}
        {tab==='calls'&&(!calls?<div className="summary">
          <h3>Call logs not shared</h3>
          <p>Grant Call history permission on the phone and keep Call logs enabled in Live dashboard.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{calls.items.length} recent call entries</strong>
              <small>Synced {new Date(calls.time).toLocaleTimeString()}</small></div>
            <input type="search" className="filter" value={query} onChange={e=>setQuery(e.target.value)}
              placeholder="Filter by name, number, or type…" aria-label="Filter call logs"/>
          </div>
          {!filteredCalls.length?<div className="summary"><p>{calls.items.length?'No matching call logs.':'No call log entries found on this device.'}</p></div>
            :<VirtualList
              items={filteredCalls}
              estimateSize={76}
              height={480}
              resetKey={query}
              ariaLabel="Call logs list"
              getKey={(c,i)=>`${c.date}|${c.number}|${c.duration}|${c.type}|${i}`}
              renderItem={c=><div className="record">
                <div className="bar-inline">
                  <strong>{c.name?`${c.name} (${c.number})`:c.number}</strong>
                  <span className={['Missed','Rejected','Blocked'].includes(c.type)?'badge warn':'badge'}>{c.type}</span>
                </div>
                <p>{formatTime(c.date)} · {formatDuration(c.duration)}</p>
              </div>}
            />}
          {hasMore.calls&&<div className="summary vlist-footer">
            <button disabled={loadingMore.calls||!online} onClick={()=>requestMore('calls')}>
              {loadingMore.calls?'Loading calls…':'Load 20 more calls'}
            </button>
            {!online&&<p className="meta">Phone must be online to load more calls.</p>}
          </div>}
        </>)}
        {tab==='sms'&&(!sms?<div className="summary">
          <h3>SMS messages not shared</h3>
          <p>Grant SMS permission on the phone and keep SMS enabled in Live dashboard.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{sms.items.length} recent SMS messages</strong>
              <small>Synced {new Date(sms.time).toLocaleTimeString()}</small></div>
            <input type="search" className="filter" value={query} onChange={e=>setQuery(e.target.value)}
              placeholder="Filter by sender or message text…" aria-label="Filter SMS messages"/>
          </div>
          {!filteredSms.length?<div className="summary"><p>{sms.items.length?'No matching SMS messages.':'No SMS messages found on this device.'}</p></div>
            :<VirtualList
              items={filteredSms}
              estimateSize={110}
              height={480}
              resetKey={query}
              ariaLabel="SMS messages list"
              getKey={(m,i)=>`${m.date}|${m.address}|${m.type}|${i}`}
              renderItem={m=><div className="record">
                <div className="bar-inline">
                  <strong>{m.name?`${m.name} (${m.address})`:m.address}</strong>
                  <span className="badges">
                    {!m.read&&<span className="badge unread">Unread</span>}
                    <span className="badge">{m.type}</span>
                  </span>
                </div>
                <small className="meta">{formatTime(m.date)}</small>
                <p className="sms-body">{m.body||'(empty message)'}</p>
              </div>}
            />}
          {hasMore.sms&&<div className="summary vlist-footer">
            <button disabled={loadingMore.sms||!online} onClick={()=>requestMore('sms')}>
              {loadingMore.sms?'Loading messages…':'Load 10 more messages'}
            </button>
            {!online&&<p className="meta">Phone must be online to load more messages.</p>}
          </div>}
        </>)}
        {tab==='contacts'&&(!contacts?<div className="summary">
          <h3>Contacts not shared</h3>
          <p>Grant Contacts permission on the phone and keep Contacts enabled in Live dashboard.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{contacts.items.length} contacts</strong>
              <small>Synced {new Date(contacts.time).toLocaleTimeString()}</small></div>
            <input type="search" className="filter" value={query} onChange={e=>setQuery(e.target.value)}
              placeholder="Filter by name, phone number, or email…" aria-label="Filter contacts"/>
          </div>
          {!filteredContacts.length?<div className="summary"><p>{contacts.items.length?'No matching contacts.':'No contacts found on this device.'}</p></div>
            :<VirtualList
              items={filteredContacts}
              estimateSize={84}
              height={480}
              resetKey={query}
              ariaLabel="Contacts list"
              getKey={(c,i)=>`${c.name}|${c.numbers.join(',')}|${i}`}
              renderItem={c=><div className="record">
                <strong>{c.name}</strong>
                {c.numbers.length>0&&<p>{c.numbers.join(' · ')}</p>}
                {c.emails.length>0&&<small className="meta">{c.emails.join(' · ')}</small>}
              </div>}
            />}
          {hasMore.contacts&&<div className="summary vlist-footer">
            <button disabled={loadingMore.contacts||!online} onClick={()=>requestMore('contacts')}>
              {loadingMore.contacts?'Loading contacts…':'Load 5 more contacts'}
            </button>
            {!online&&<p className="meta">Phone must be online to load more contacts.</p>}
          </div>}
        </>)}
        {tab==='location'&&(!locations?<div className="summary">
          <h3>Location not shared</h3>
          <p>Grant Precise location permission on the phone and keep Location enabled in Live dashboard.</p>
        </div>:locations.items.length===0?<div className="summary">
          <h3>No cached location yet</h3>
          <p>Location permission is granted, but the phone has not reported a GPS fix yet.</p>
        </div>:locations.items.map((loc,i)=><div className="summary" key={i}>
          <div className="bar-inline">
            <strong>{loc.latitude.toFixed(5)}, {loc.longitude.toFixed(5)}</strong>
            <span className="badge">±{Math.round(loc.accuracy)} m</span>
          </div>
          <p className="meta">Provider: {loc.provider} · {formatTime(loc.time)}</p>
          <p><a className="map-link" href={`https://www.google.com/maps?q=${encodeURIComponent(loc.latitude+','+loc.longitude)}`}
            target="_blank" rel="noopener noreferrer">Open in Google Maps ↗</a></p>
        </div>))}
        {tab==='notifications'&&(!notifications?<div className="summary">
          <h3>Notifications not shared</h3>
          <p>Grant Notification access on the phone and keep Notifications enabled in Live dashboard.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{notifications.items.length} notifications</strong>
              <small>Synced {new Date(notifications.time).toLocaleTimeString()}</small></div>
            <input type="search" className="filter" value={query} onChange={e=>setQuery(e.target.value)}
              placeholder="Filter by app, title, or text…" aria-label="Filter notifications"/>
          </div>
          {!filteredNotifs.length?<div className="summary"><p>{notifications.items.length?'No matching notifications.':'No active notifications right now.'}</p></div>
            :<VirtualList
              items={filteredNotifs}
              estimateSize={108}
              height={480}
              resetKey={query}
              ariaLabel="Notifications list"
              getKey={(n,i)=>`${n.time}|${n.packageName}|${n.title}|${i}`}
              renderItem={n=><div className="record">
                <div className="bar-inline">
                  <strong>{n.app}</strong>
                  <span className="badge">{formatTime(n.time)}</span>
                </div>
                {n.title&&<p><strong>{n.title}</strong></p>}
                {n.text&&<p className="sms-body">{n.text}</p>}
                <small className="meta">{n.packageName}</small>
              </div>}
            />}
        </>)}
        {tab==='photos'&&(!photos?<div className="summary">
          <h3>Recent photos not shared</h3>
          <p>Grant Photos / storage permission on the phone and enable <em>Recent photos</em> in Live dashboard.</p>
        </div>:photos.items.length===0?<div className="summary">
          <p>No readable photos found on this device.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{photos.items.length} recent photo{photos.items.length===1?'':'s'}</strong>
              <small>Synced {new Date(photos.time).toLocaleTimeString()}</small></div>
          </div>
          <div style={{display:'grid',gridTemplateColumns:'repeat(auto-fill,minmax(140px,1fr))',gap:10}}>
            {photos.items.map((p,i)=><div className="record" key={i} style={{margin:0}}>
              {p.previewType==='image'&&p.preview.startsWith('data:image/')&&<img className="file-thumb" src={p.preview} alt={p.name} style={{width:'100%',height:120,objectFit:'cover',borderRadius:8}}/>}
              <strong style={{display:'block',fontSize:12,marginTop:6,overflow:'hidden',textOverflow:'ellipsis',whiteSpace:'nowrap'}}>{p.name}</strong>
              <small className="meta">{formatSize(p.size)}</small>
            </div>)}
          </div>
          {photosHasMore&&<div className="summary" style={{textAlign:'center',marginTop:10}}>
            <button disabled={loadingMorePhotos||!online} onClick={requestMorePhotos}>
              {loadingMorePhotos?'Loading photo…':'Load 1 more photo'}
            </button>
            {!online&&<p className="meta">Phone must be online to load more photos.</p>}
          </div>}
        </>)}
        {tab==='mic'&&(!micApproved&&!micActive&&!rtcLive?<div className="summary">
          <h3>Background microphone not shared</h3>
          <p>Grant Microphone permission on the phone and enable <em>Microphone (background audio)</em> in Live dashboard to listen when the phone is idle.</p>
        </div>:<div className="summary">
          <div className="bar-inline">
            <strong>{rtcLive?'● Live WebRTC HD voice':micActive?'● Live microphone stream (relay)':'○ Waiting for audio stream…'}</strong>
            {rtcLive?<span className="badge">WebRTC · Opus</span>:micLastAt>0&&<small>Last chunk {new Date(micLastAt).toLocaleTimeString()}</small>}
          </div>
          <p className="meta">
            {rtcLive
              ?`Direct end-to-end encrypted real-time Opus audio via WebRTC (${rtcStatus || 'low latency'}).`
              :rtcStatus||'End-to-end encrypted background voice. Click below to start real-time WebRTC live audio (auto fallback to relay).'}
          </p>
          <div style={{height:8,background:'#222',borderRadius:4,overflow:'hidden',margin:'10px 0'}}>
            <div style={{width:`${rtcLive?65:micActive?micLevel:0}%`,height:'100%',background:'#22c55e',transition:'width 150ms ease'}}/>
          </div>
          <button className={micListening?'danger':'light'} onClick={toggleMicListen}>
            {micListening?'Mute microphone audio':'Listen live'}
          </button>
          <audio ref={remoteAudioRef} autoPlay playsInline style={{display:'none'}}/>
        </div>)}
        {tab==='camera'&&(!cameraApproved?<div className="summary">
          <h3>Remote camera not enabled</h3>
          <p>Grant Camera permission on the phone and enable <em>Camera (remote photo)</em> in Live dashboard.</p>
        </div>:<>
          <div className="summary">
            <h3>Remote camera capture</h3>
            <p className="meta">Capture a front or rear camera photo from the phone on demand. Photos are end-to-end encrypted.</p>
            <div style={{display:'flex',gap:10,flexWrap:'wrap',marginTop:10}}>
              <button disabled={Boolean(capturing)||!online} onClick={()=>triggerCapture('front')}>
                {capturing==='front'?'Capturing front…':'Take Front Photo'}
              </button>
              <button className="light" disabled={Boolean(capturing)||!online} onClick={()=>triggerCapture('back')}>
                {capturing==='back'?'Capturing rear…':'Take Rear Photo'}
              </button>
            </div>
            {!online&&<p className="meta">Phone must be online to receive camera commands.</p>}
            {captureError&&<p className="meta" role="alert" style={{color:'#c62828',marginTop:8}}>{captureError}</p>}
          </div>
          {capturedPhotos.map(p=><div className="record" key={p.id}>
            <div className="bar-inline">
              <strong>{p.facing==='front'?'Front camera':'Rear camera'}</strong>
              <span className="badge">{formatTime(p.time)}</span>
            </div>
            <img className="file-thumb" src={p.url} alt={`${p.facing} camera`} style={{maxWidth:'100%',borderRadius:8,marginTop:8}}/>
            <p style={{marginTop:6}}><a className="map-link" href={p.url} download={`camera-${p.facing}-${p.time}.jpg`}>Download photo</a></p>
          </div>)}
        </>)}
      </>:
      !connected?<div className="empty"><div className="phone">✓</div>
        <h2>{owner?'You decide what to share':'Pair one phone'}</h2>
        <p>{owner?'Verify the viewer UID separately. Share only with someone you trust. Screenshots are possible.':'Send this invitation privately to one owner. They can paste it into the app or open it in their browser.'}</p>
      </div>:<>
        <div className="summary">
          <h3>Live call</h3>
          <p>Turning on an input immediately shares it with the other participant.</p>
          {remote&&<Video stream={remote}/>}
          {local&&local.getVideoTracks().length>0&&<Video stream={local} local/>}
          {(['video','audio'] as Kind[]).map(kind=><button key={kind} disabled={busy}
            className={tracks.current.has(kind)?'danger':'light'} onClick={()=>toggle(kind)}>
            {tracks.current.has(kind)?'Stop':'Start'} {kind==='audio'?'microphone':'camera'}</button>)}
        </div>
        {item&&<div className="summary"><strong>{item.kind} · {Math.max(0,Math.ceil((item.until-now)/1000))}s</strong>
          <blockquote>{item.text}</blockquote>
          {owner&&<button onClick={()=>send(null)}>Withdraw item</button>}</div>}
        {owner?<ShareItem send={send}/>:!item&&<div className="summary"><p>No shared item. Only the owner can send one.</p></div>}
      </>}
    </article>
  </section>
}
