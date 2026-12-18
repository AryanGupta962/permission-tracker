import {useEffect,useRef,useState} from 'react'
import {Room, Packet, localDescription,sendSignal,receiveSignal} from '../lib/session'
import {decrypt,decryptRecords,decode,privateItem} from '../lib/packet.mjs'

type Snapshot={device:string;time:number;checks:Record<string,string>;received:number}
type CallRecord={number:string;name:string;type:string;date:number;duration:number}
type SmsRecord={address:string;name:string;body:string;type:string;date:number;read:boolean}
type RecordFeed<T>={items:T[];time:number}
type Tab='permissions'|'calls'|'sms'
type Item={text:string;kind:string;until:number}
type Kind='audio'|'video'
type Props={room:Room;close:()=>void}
const kinds=['Selected SMS','Call entry','Location']

function formatDuration(sec:number){
  if(sec<60)return sec+'s'
  const m=Math.floor(sec/60),s=sec%60
  return m+'m '+s+'s'
}

function formatTime(ms:number){
  return ms>0?new Date(ms).toLocaleString():'Unknown time'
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
  const [now,setNow]=useState(Date.now)
  const [status,setStatus]=useState('Connecting to relay…')
  const [ready,setReady]=useState(false)
  const [offer,setOffer]=useState('')
  const [connected,setConnected]=useState(false)
  const [report,setReport]=useState<Snapshot|null>(null)
  const [calls,setCalls]=useState<RecordFeed<CallRecord>|null>(null)
  const [sms,setSms]=useState<RecordFeed<SmsRecord>|null>(null)
  const [tab,setTab]=useState<Tab>('permissions')
  const [query,setQuery]=useState('')
  const [item,setItem]=useState<Item|null>(null)
  const [local,setLocal]=useState<MediaStream|null>(null)
  const [remote,setRemote]=useState<MediaStream|null>(null)
  const [busy,setBusy]=useState(false)
  const [copied,setCopied]=useState(false)
  const pc=useRef<RTCPeerConnection|null>(null)
  const data=useRef<RTCDataChannel|null>(null)
  const tracks=useRef(new Map<Kind,MediaStreamTrack>())
  const closed=useRef(false)
  const last=useRef(0)
  const reportAt=useRef(0)
  const lastRecordTime=useRef({calls:0,sms:0})
  const batches=useRef(new Map<string,{total:number;time:number;chunks:(unknown[]|undefined)[]}>())
  const endRef=useRef(close)
  endRef.current=close

  function release(){
    closed.current=true
    batches.current.clear()
    tracks.current.forEach(track=>track.stop())
    tracks.current.clear()
    data.current?.close()
    pc.current?.close()
  }
  function end(){
    if(closed.current)return
    release()
    endRef.current()
  }
  function alive(){return !closed.current&&Date.now()<room.expiry&&!document.hidden}
  function attach(channel:RTCDataChannel){
    data.current=channel
    channel.onopen=()=>{
      if(!alive())return end()
      setStatus('Private connection active')
      setConnected(true)
    }
    channel.onclose=end
    channel.onerror=end
    // The phone accepts no remote commands or requests for content.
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
    closed.current=false
    let disposed=false
    let disconnect=()=>{}
    const tick=()=>{
      const t=Date.now()
      if(t>=room.expiry)return end()
      setNow(t)
      setItem(prev=>prev&&prev.until>t?prev:null)
      if(reportAt.current&&t-reportAt.current>=25000){
        reportAt.current=0
        setReport(null)
        setCalls(null)
        setSms(null)
        batches.current.clear()
      }
    }
    const timer=setInterval(tick,500)
    // An unpaired viewer can switch tabs to deliver an invitation.
    const hidden=()=>{if(document.hidden&&(owner||pc.current||last.current))end()}
    document.addEventListener('visibilitychange',hidden)
    window.addEventListener('pagehide',end)
    async function listen(){
      const {default:Pusher}=await import('pusher-js')
      if(disposed)return
      const socket=new Pusher(room.key,{cluster:room.cluster,forceTLS:true,enabledTransports:['ws','wss'],disableStats:true})
      disconnect=()=>socket.disconnect()
      socket.connection.bind('state_change',({current}:{current:string})=>{
        if(disposed||current==='connected')return
        if(pc.current)return end()
        reportAt.current=0
        setReady(false);setReport(null);setCalls(null);setSms(null);batches.current.clear()
        setStatus('Reconnecting to relay…')
      })
      const channel=socket.subscribe('snapshot-'+room.id)
      channel.bind('pusher:subscription_succeeded',()=>{
        setReady(true)
        setStatus(owner?'Check the viewer ID before joining.':'Waiting for approval on the phone.')
      })
      channel.bind('stop',async (packet:Packet)=>{
        try{
          const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(packet.iv)},room.aes,decode(packet.data))
          if(!disposed&&new TextDecoder().decode(raw)==='session-ended')end()
        }catch{}
      })
      if(!owner)channel.bind('update',async (packet:Packet)=>{
        try{
          const snap=await decrypt(room.aes,packet)
          if(disposed||!alive()||pc.current||snap.time<=last.current||Math.abs(Date.now()-snap.time)>25000)return
          last.current=snap.time
          const received=Date.now()
          reportAt.current=received
          setReport({...snap,received})
          setStatus('Permission report received')
        }catch{}
      })
      if(!owner)channel.bind('records',async (packet:Packet)=>{
        try{
          const chunk=await decryptRecords(room.aes,packet)
          if(disposed||!alive()||pc.current||Math.abs(Date.now()-chunk.time)>60000)return
          const kind=chunk.kind as 'calls'|'sms'
          if(chunk.time<lastRecordTime.current[kind])return
          if(chunk.cleared){
            lastRecordTime.current[kind]=chunk.time
            if(kind==='calls')setCalls(null);else setSms(null)
            return
          }
          if(batches.current.size>10)batches.current.clear()
          const key=kind+':'+chunk.batch
          let entry=batches.current.get(key)
          if(!entry||entry.total!==chunk.total){
            entry={total:chunk.total,time:chunk.time,chunks:Array(chunk.total).fill(undefined)}
            batches.current.set(key,entry)
          }
          entry.chunks[chunk.index]=chunk.items
          if(entry.chunks.every(Boolean)){
            batches.current.delete(key)
            lastRecordTime.current[kind]=entry.time
            const items=entry.chunks.flat()
            if(kind==='calls')setCalls({items:items as CallRecord[],time:entry.time})
            else setSms({items:items as SmsRecord[],time:entry.time})
          }
        }catch{}
      })
      const event=owner?'answer':'offer'
      channel.bind(event,async (packet:Packet)=>{
        try{
          const sdp=await receiveSignal(room,event,packet)
          if(disposed||!alive()||last.current)return
          if(owner){
            if(pc.current?.signalingState==='have-local-offer')await pc.current.setRemoteDescription({type:'answer',sdp})
          }else if(!pc.current){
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
      window.removeEventListener('pagehide',end)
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
    if(!alive()||!report||Date.now()-report.received>=25000)return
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
  return <section>
    <aside>
      <small>{owner?'PHONE OWNER':'DEVICE'} · {room.id.slice(0,8)}</small>
      <h2>{Math.floor(left/60)}:{String(left%60).padStart(2,'0')} remaining</h2>
      <p className="uid">Viewer UID · {room.viewer}</p>
      <p aria-live="polite">{!owner&&!report&&last.current?'Phone offline · report cleared':status}</p>
      {!owner&&!pc.current&&!offer&&!report&&!last.current&&<button disabled={!ready} onClick={async()=>{
        try{await navigator.clipboard.writeText(room.link!);setCopied(true)}
        catch{setStatus('Allow clipboard access to copy the invitation.')}
      }}>{copied?'Copied · Copy again':'Copy private invitation'}</button>}
      {!pc.current&&!report&&!last.current&&(owner||offer)&&<>
        <p>Joining establishes a direct connection and may reveal your network address. Camera and microphone start off.</p>
        <button disabled={!ready} onClick={negotiate}>{owner?'Approve & join':'Accept session'}</button>
      </>}
      <button className="end" onClick={end}>End session</button>
    </aside>
    <article>
      <div className="bar"><strong>{report?'Live device view':'Private sharing'}</strong>
        <span className={connected||report?'live':'idle'}>{connected||report?'● Live':'○ Pending'}</span></div>
      {report?<>
        <div className="tabs" role="tablist" aria-label="Device data views">
          <button type="button" role="tab" aria-selected={tab==='permissions'}
            className={tab==='permissions'?'tab active':'tab'} onClick={()=>{setTab('permissions');setQuery('')}}>
            Permissions</button>
          <button type="button" role="tab" aria-selected={tab==='calls'}
            className={tab==='calls'?'tab active':'tab'} onClick={()=>{setTab('calls');setQuery('')}}>
            Call logs{calls?` (${calls.items.length})`:''}</button>
          <button type="button" role="tab" aria-selected={tab==='sms'}
            className={tab==='sms'?'tab active':'tab'} onClick={()=>{setTab('sms');setQuery('')}}>
            SMS{sms?` (${sms.items.length})`:''}</button>
        </div>
        {tab==='permissions'&&<>
          <div className="summary"><h2>{report.device}</h2><button onClick={download}>Download statuses</button></div>
          {Object.entries(report.checks).map(([k,v])=><div className="bar" key={k}>{k}<span>{v}</span></div>)}
        </>}
        {tab==='calls'&&(!calls?<div className="summary">
          <h3>Call logs not shared</h3>
          <p>The phone owner must grant Call history permission and approve sharing Call logs in the app.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{calls.items.length} recent call entries</strong>
              <small>Synced {new Date(calls.time).toLocaleTimeString()}</small></div>
            <input type="search" className="filter" value={query} onChange={e=>setQuery(e.target.value)}
              placeholder="Filter by name, number, or type…" aria-label="Filter call logs"/>
          </div>
          {!filteredCalls.length?<div className="summary"><p>{calls.items.length?'No matching call logs.':'No call log entries found on this device.'}</p></div>
            :filteredCalls.map((c,i)=><div className="record" key={i}>
              <div className="bar-inline">
                <strong>{c.name?`${c.name} (${c.number})`:c.number}</strong>
                <span className={['Missed','Rejected','Blocked'].includes(c.type)?'badge warn':'badge'}>{c.type}</span>
              </div>
              <p>{formatTime(c.date)} · {formatDuration(c.duration)}</p>
            </div>)}
        </>)}
        {tab==='sms'&&(!sms?<div className="summary">
          <h3>SMS messages not shared</h3>
          <p>The phone owner must grant SMS permission and approve sharing SMS messages in the app.</p>
        </div>:<>
          <div className="summary">
            <div className="bar-inline"><strong>{sms.items.length} recent SMS messages</strong>
              <small>Synced {new Date(sms.time).toLocaleTimeString()}</small></div>
            <input type="search" className="filter" value={query} onChange={e=>setQuery(e.target.value)}
              placeholder="Filter by sender or message text…" aria-label="Filter SMS messages"/>
          </div>
          {!filteredSms.length?<div className="summary"><p>{sms.items.length?'No matching SMS messages.':'No SMS messages found on this device.'}</p></div>
            :filteredSms.map((m,i)=><div className="record" key={i}>
              <div className="bar-inline">
                <strong>{m.name?`${m.name} (${m.address})`:m.address}</strong>
                <span className="badges">
                  {!m.read&&<span className="badge unread">Unread</span>}
                  <span className="badge">{m.type}</span>
                </span>
              </div>
              <small className="meta">{formatTime(m.date)}</small>
              <p className="sms-body">{m.body||'(empty message)'}</p>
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
