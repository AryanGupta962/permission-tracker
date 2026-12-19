import {useEffect,useRef,useState} from 'react'
import type {User} from 'firebase/auth'
import RoomView from './Room'
import {clearMigratedRooms,createRoom,loadPermanentRooms,restoreRooms,
  roomRecord,type Room} from '../lib/session'
import {derivePasswordKey,newSalt,openVault,updateVault,watchVault,type Vault,type VaultKey} from '../lib/vault'
import {loadPasswordKey,savePasswordKey,waitForPendingUnlock,type PasswordKey} from '../lib/vaultKey'

type State='loading'|'locked-password'|'locked-code'|'synced'|'failed'

export default function Devices({viewer}:{viewer:User}){
  const uid=viewer.uid
  const keyName='perm_tester_recovery_'+uid
  const pendingName='perm_tester_remove_'+uid
  const [state,setState]=useState<State>('loading')
  const [rooms,setRooms]=useState<Room[]>([])
  const [legacy,setLegacy]=useState<Room[]>([])
  const [busy,setBusy]=useState(false)
  const [error,setError]=useState('')
  const [code,setCode]=useState('')
  const [retry,setRetry]=useState(0)
  const [confirmForget,setConfirmForget]=useState(false)
  const [syncWarning,setSyncWarning]=useState(false)
  const [reconnect,setReconnect]=useState<Record<string,number>>({})
  const vault=useRef<Vault|null>(null)
  const activeKey=useRef<VaultKey|null>(null)
  const active=useRef(false)
  const hasSynced=useRef(false)
  const creatingCloud=useRef(false)

  function pending():string[]{
    try{
      const parsed=JSON.parse(localStorage.getItem(pendingName)??'[]')
      return Array.isArray(parsed)?parsed.filter((id):id is string=>typeof id==='string'):[]
    }catch{return []}
  }
  function savePending(ids:string[]){
    if(ids.length)localStorage.setItem(pendingName,JSON.stringify(ids))
    else localStorage.removeItem(pendingName)
  }
  async function flushRemovals(secret:VaultKey){
    const ids=pending()
    if(!ids.length)return
    await updateVault(uid,secret,{remove:ids})
    savePending(pending().filter(id=>!ids.includes(id)))
  }
  useEffect(()=>{
    active.current=true
    let sequence=0,disposed=false
    let stop:()=>void=()=>{}
    let timer:ReturnType<typeof setTimeout>|undefined
    if(!hasSynced.current)setState('loading')
    setError('');setSyncWarning(false);setConfirmForget(false)

    async function receive(value:Vault|null,failed=false){
      const current=++sequence
      if(!failed)vault.current=value
      try{
        if(failed){
          // Keep already-verified pairings mounted across transient Firestore blips.
          if(hasSynced.current){setSyncWarning(true);return}
          setRooms([]);setState('failed')
          setError('Cloud sync unavailable. Check your connection and Firestore rules, then retry.')
          return
        }
        const local=await loadPermanentRooms(uid)??[]
        if(disposed||current!==sequence)return

        if(value?.version===1){
          const secret=localStorage.getItem(keyName)
          if(!secret){
            activeKey.current=null;hasSynced.current=false
            setRooms([]);setState('locked-code');return
          }
          const keyObj:VaultKey={version:1,code:secret}
          const records=await openVault(uid,keyObj,value)
          const restored=await restoreRooms(uid,records)
          if(disposed||current!==sequence)return
          if(restored.length!==records.length)throw Error('Invalid pairings.')
          const ids=restored.map(r=>r.id)
          clearMigratedRooms(uid,ids)
          setLegacy(local.filter(r=>!ids.includes(r.id)))
          const removed=pending()
          setRooms(previous=>restored.filter(r=>!removed.includes(r.id)).map(r=>
            previous.find(old=>old.id===r.id&&old.link===r.link)??r))
          activeKey.current=keyObj;hasSynced.current=true
          setCode(secret);setSyncWarning(false);setState('synced')
          if(removed.length){
            const remaining=removed.filter(id=>ids.includes(id))
            savePending(remaining)
            if(remaining.length)flushRemovals(keyObj).catch(()=>setError('Unpair pending. Reconnect and refresh to retry.'))
          }
          return
        }

        const pwKey=await loadPasswordKey(uid)
        if(disposed||current!==sequence)return

        if(value===null){
          if(!pwKey){
            activeKey.current=null;hasSynced.current=false
            setRooms([]);setState('locked-password');return
          }
          if(!creatingCloud.current){
            creatingCloud.current=true
            try{
              const initial=local.slice(0,5).map(room=>roomRecord(uid,room))
              await updateVault(uid,pwKey,{create:initial})
            }catch{
              if(!disposed&&current===sequence){
                setRooms([]);setState('failed')
                setError('Could not initialize cloud device sync. Check Firestore rules and connection.')
              }
            }finally{creatingCloud.current=false}
          }
          return
        }

        if(value.version!==2||!pwKey||pwKey.salt!==value.salt){
          activeKey.current=null;hasSynced.current=false
          setRooms([]);setState('locked-password');return
        }

        const records=await openVault(uid,pwKey,value)
        const restored=await restoreRooms(uid,records)
        if(disposed||current!==sequence)return
        if(restored.length!==records.length)throw Error('Invalid pairings.')
        const ids=restored.map(r=>r.id)
        clearMigratedRooms(uid,ids)
        setLegacy(local.filter(r=>!ids.includes(r.id)))
        const removed=pending()
        // Keep live connections mounted when another browser edits a different device.
        setRooms(previous=>restored.filter(r=>!removed.includes(r.id)).map(r=>
          previous.find(old=>old.id===r.id&&old.link===r.link)??r))
        activeKey.current=pwKey;hasSynced.current=true
        setCode('');setSyncWarning(false);setState('synced')
        if(removed.length){
          const remaining=removed.filter(id=>ids.includes(id))
          savePending(remaining)
          if(remaining.length)flushRemovals(pwKey).catch(()=>setError('Unpair pending. Reconnect and refresh to retry.'))
        }
      }catch{
        if(disposed||current!==sequence)return
        activeKey.current=null;hasSynced.current=false
        setRooms([])
        if(value?.version===1){
          setState('locked-code')
          setError('Could not unlock saved devices. Check your recovery code.')
        }else if(value?.version===2){
          setState('locked-password')
          setError('Could not unlock saved devices. Re-enter your account password.')
        }else{
          setState('failed')
          setError('Could not open saved devices. Check your connection and Firestore rules.')
        }
      }
    }

    async function start(){
      await waitForPendingUnlock()
      if(disposed)return
      timer=setTimeout(()=>{if(!sequence)receive(null,true)},10000)
      stop=watchVault(uid,value=>receive(value),()=>receive(null,true))
    }
    start().catch(()=>receive(null,true))

    const keyChanged=(event:StorageEvent)=>{
      if(event.key===keyName||event.key===null){
        activeKey.current=null;hasSynced.current=false
        setCode('');setRooms([]);setLegacy([])
        setRetry(n=>n+1)
      }
    }
    window.addEventListener('storage',keyChanged)
    return ()=>{
      disposed=true;active.current=false
      if(timer)clearTimeout(timer)
      stop()
      window.removeEventListener('storage',keyChanged)
    }
  },[uid,retry])

  async function run(task:()=>Promise<void>,message:string){
    setBusy(true);setError('')
    try{await task()}catch{setError(message)}finally{setBusy(false)}
  }
  function unlockWithPassword(password:string){
    run(async()=>{
      const current=vault.current
      if(current?.version===2){
        const entry:PasswordKey={version:2,salt:current.salt,key:await derivePasswordKey(password,current.salt)}
        await openVault(uid,entry,current)
        await savePasswordKey(uid,entry)
      }else if(current===null){
        if(viewer.email){
          const {EmailAuthProvider,reauthenticateWithCredential}=await import('firebase/auth')
          await reauthenticateWithCredential(viewer,EmailAuthProvider.credential(viewer.email,password))
        }
        const salt=newSalt()
        const entry:PasswordKey={version:2,salt,key:await derivePasswordKey(password,salt)}
        await savePasswordKey(uid,entry)
      }else throw Error('Use your recovery code for this backup.')
      setRetry(n=>n+1)
    },'Could not unlock devices. Check your account password and try again.')
  }
  function unlockWithCode(secret:string){
    run(async()=>{
      if(!vault.current||vault.current.version!==1)throw Error('No recovery-code backup available.')
      await openVault(uid,secret,vault.current)
      localStorage.setItem(keyName,secret)
      setRetry(n=>n+1)
    },'Could not unlock devices. Check the recovery code and try again.')
  }
  function add(){
    const keyObj=activeKey.current
    if(!keyObj)return
    run(async()=>{
      const room=await createRoom(await viewer.getIdToken(),true)
      if(!active.current)return
      await updateVault(uid,keyObj,{add:[roomRecord(uid,room)]})
    },'Pairing could not be saved to cloud sync. Check account access, connectivity and the five-device limit.')
  }
  function forget(){
    localStorage.removeItem(keyName)
    activeKey.current=null;hasSynced.current=false
    setConfirmForget(false);setSyncWarning(false)
    setCode('');setRooms([]);setLegacy([]);setRetry(n=>n+1)
  }
  function unpair(id:string){
    const keyObj=activeKey.current
    if(!keyObj)return
    setRooms(list=>list.filter(r=>r.id!==id))
    run(async()=>{
      savePending([...new Set([...pending(),id])])
      await flushRemovals(keyObj)
    },'Unpair could not be confirmed. Disconnect on the phone and refresh to retry.')
  }
  const isLegacyVault=state==='synced'&&activeKey.current?.version===1
  return <>
    <article className="sync">
      <div className="bar bar-inline">
        <strong role="status">{{loading:'Loading cloud devices…',synced:'Cloud device sync active',
          'locked-password':'Confirm password to unlock',
          'locked-code':'Unlock legacy backup',
          failed:'Cloud sync unavailable'}[state]}</strong>
        {state==='synced'&&<button disabled={busy||rooms.length>=5} onClick={add}>+ Pair phone · {rooms.length}/5</button>}
      </div>
      {state==='locked-password'&&<form className="summary" onSubmit={event=>{
        event.preventDefault()
        const password=String(new FormData(event.currentTarget).get('password')??'')
        event.currentTarget.reset()
        unlockWithPassword(password)
      }}>
        <p>{vault.current===null
          ?'Enter your account password once to enable automatic encrypted cloud sync across all your devices.'
          :'Enter your account password to decrypt and load your saved devices on this browser.'}</p>
        <input type="password" aria-label="Account password" name="password" autoComplete="current-password" placeholder="Account password" required/>
        <button disabled={busy}>{busy?'Unlocking…':'Unlock devices'}</button>
      </form>}
      {state==='locked-code'&&<form className="summary" onSubmit={event=>{
        event.preventDefault()
        const secret=String(new FormData(event.currentTarget).get('code')??'').trim()
        event.currentTarget.reset()
        unlockWithCode(secret)
      }}>
        <p>This account uses a recovery-code backup. Enter the recovery code to unlock your saved devices.</p>
        <input type="password" aria-label="Recovery code" name="code" autoComplete="off" placeholder="Recovery code" required/>
        <button disabled={busy}>{busy?'Unlocking…':'Unlock & remember'}</button>
      </form>}
      {state==='synced'&&<div className="summary">
        <p>{isLegacyVault
          ?'Encrypted with a recovery code. Save the code before forgetting this browser.'
          :'Your paired devices are end-to-end encrypted and synced to your account. Sign in from any device to access them.'}</p>
        {syncWarning&&<p role="status">Cloud sync temporarily unavailable. Showing your loaded devices.{' '}
          <button className="light" disabled={busy} onClick={()=>setRetry(n=>n+1)}>Retry sync</button></p>}
        {isLegacyVault&&<>
          <details><summary>Show recovery code for another browser</summary><code>{code}</code></details>
          {!confirmForget
            ?<button className="light" disabled={busy} onClick={()=>setConfirmForget(true)}>Forget code on this browser</button>
            :<>
              <button className="danger" disabled={busy} onClick={forget}>Confirm forget code</button>
              <button className="light" disabled={busy} onClick={()=>setConfirmForget(false)}>Cancel</button>
            </>}
        </>}
        {legacy.length>0&&<button disabled={busy||legacy.length+rooms.length>5} onClick={()=>run(async()=>{
          if(!activeKey.current)throw Error('Locked')
          await updateVault(uid,activeKey.current,{add:legacy.map(room=>roomRecord(uid,room))})
        },'Could not import local pairings. Check the five-device limit.')}>Import {legacy.length} local pairing(s)</button>}
      </div>}
      {state==='failed'&&<div className="summary">
        <p>Offline-only mode is disabled. Check your internet connection, Firestore database and access rules.</p>
        <button disabled={busy} onClick={()=>setRetry(n=>n+1)}>Retry sync</button>
      </div>}
    </article>
    {error&&<div className="notice" role="alert">{error}</div>}
    {state==='synced'&&!rooms.length&&<p>No devices paired yet. Choose Pair phone to start.</p>}
    {state==='synced'&&rooms.map(room=><RoomView key={room.id+'-'+(reconnect[room.id]??0)} room={room} close={remove=>{
      if(remove)unpair(room.id)
      else setReconnect(counts=>({...counts,[room.id]:(counts[room.id]??0)+1}))
    }}/>)}
  </>
}
