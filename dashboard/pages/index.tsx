import Head from 'next/head'
import {useRef,useState,useEffect,FormEvent} from 'react'
import type {User} from 'firebase/auth'
import RoomView from '../components/Room'
import {createRoom,joinRoom,loadPermanentRooms,savePermanentRooms,Room} from '../lib/session'

async function authClient(){
  const {getApps,initializeApp}=await import('firebase/app')
  const {getAuth,initializeAuth,inMemoryPersistence}=await import('firebase/auth')
  if(getApps().length)return getAuth(getApps()[0])
  const apiKey=process.env.NEXT_PUBLIC_FIREBASE_API_KEY,projectId=process.env.NEXT_PUBLIC_FIREBASE_PROJECT_ID
  if(!apiKey||!projectId)throw Error('Firebase Auth is not configured.')
  return initializeAuth(initializeApp({apiKey,projectId}),{persistence:inMemoryPersistence})
}

export default function Home(){
  const [user,setUser]=useState<User|null>(null)
  const [rooms,setRooms]=useState<Room[]>([])
  const [mode,setMode]=useState<'loading'|'owner'|'viewer'>('loading')
  const [error,setError]=useState('')
  const [busy,setBusy]=useState(false)
  const [showPassword,setShowPassword]=useState(false)
  const initialized=useRef(false)
  const generation=useRef(0)
  useEffect(()=>{
    const reset=()=>{generation.current++;setRooms([]);setUser(null)}
    window.addEventListener('pagehide',reset)
    const cleanup=()=>window.removeEventListener('pagehide',reset)
    if(initialized.current)return cleanup
    initialized.current=true
    const hash=location.hash
    if(hash){
      history.replaceState(null,'',location.pathname)
      setMode('owner')
      const current=generation.current
      joinRoom(hash).then(room=>{if(generation.current===current)setRooms([room])})
        .catch(()=>setError('Invitation invalid or expired. Ask for a new one.'))
    }else setMode('viewer')
    return cleanup
  },[])
  async function add(viewer:User){
    if(busy||rooms.length>=5)return
    const current=generation.current
    setBusy(true);setError('')
    try{
      const room=await createRoom(await viewer.getIdToken(),true)
      if(current===generation.current){
        setUser(viewer)
        setRooms(list=>{
          const next=[room,...list]
          savePermanentRooms(viewer.uid,next)
          return next
        })
      }
    }catch(e){setError(e instanceof Error?e.message:'Session unavailable.')}
    finally{setBusy(false)}
  }
  async function login(event:FormEvent<HTMLFormElement>){
    event.preventDefault()
    const current=generation.current
    const form=event.currentTarget
    const values=new FormData(form)
    form.reset()
    setError('');setBusy(true)
    try{
      const {signInWithEmailAndPassword}=await import('firebase/auth')
      const auth=await authClient()
      const result=await signInWithEmailAndPassword(auth,String(values.get('email')),String(values.get('password')))
      const saved=await loadPermanentRooms(result.user.uid)
      if(current!==generation.current)return
      if(saved.length){
        setUser(result.user)
        setRooms(saved)
      }else{
        await add(result.user)
      }
    }catch{setError('Cannot sign in. Check Firebase configuration and credentials.')}
    finally{setBusy(false)}
  }
  async function logout(){
    generation.current++
    setUser(null);setRooms([]);setError('')
    await (await authClient()).signOut()
  }
  const owner=mode==='owner'
  return <>
    <Head><title>Permission Tester · Private sessions</title><meta name="referrer" content="no-referrer"/></Head>
    <header><nav><b><span className="mark">✓</span> Permission Tester</b>
      {user?<button className="light" onClick={logout}>Sign out</button>:<small>PRIVATE SESSIONS</small>}</nav></header>
    <main>
      <div className="title">
        <div><h1>{owner?'Your sharing controls':'Device sessions'}</h1>
          <p>{owner?'Keep this tab visible. Hiding it ends the browser session.':
            'Permanent connections · Paired devices stay connected and sync whenever the phone owner comes online.'}</p>
        </div>
        {user&&<button disabled={busy||rooms.length>=5} onClick={()=>add(user)}>+ Pair phone · {rooms.length}/5</button>}
      </div>
      {error&&<div className="notice" role="alert">{error}</div>}
      {mode==='viewer'&&!user&&<section>
        <aside><small>VIEWER SIGN-IN</small>
          <form onSubmit={login}>
            <h2>Connect your devices</h2>
            <label>Email<input type="email" name="email" autoComplete="username" required/></label>
            <label>Password
              <div className="pw-wrap">
                <input type={showPassword?'text':'password'} name="password" autoComplete="current-password" required/>
                <button type="button" className="pw-toggle"
                  aria-label={showPassword?'Hide password':'Show password'}
                  aria-pressed={showPassword}
                  onClick={()=>setShowPassword(v=>!v)}>
                  {showPassword
                    ?<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94"/><path d="M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19"/><line x1="1" y1="1" x2="23" y2="23"/></svg>
                    :<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/></svg>}
                </button>
              </div>
            </label>
            <button disabled={busy}>{busy?'Connecting…':'Sign in & pair →'}</button>
          </form>
        </aside>
        <article>
          <div className="bar"><strong>How it works</strong><span className="live">Encrypted</span></div>
          <div className="summary"><h2>01 &nbsp; Invite one owner</h2><p>Send a different private link to each phone. Compare the viewer UID before joining.</p></div>
          <div className="summary"><h2>02 &nbsp; Review together</h2><p>Each owner chooses a permission report or a private session. Camera and microphone start off.</p></div>
          <div className="summary"><h2>03 &nbsp; End at any time</h2><p>One-off browser items expire after one minute. Android records stay visible while the phone is offline.</p></div>
        </article>
      </section>}
      {rooms.map(room=><RoomView key={room.id} room={room} close={()=>{
        setRooms(list=>{
          const next=list.filter(entry=>entry.id!==room.id)
          if(user)savePermanentRooms(user.uid,next)
          return next
        })
        setError(owner?'Browser session ended.':'Device '+room.id.slice(0,8)+' removed from this browser. To stop Android sync, disconnect on the phone.')
      }}/>)}
      {user&&!rooms.length&&<p>No sessions open.</p>}
      <footer>Permission reports can be saved separately. Private shares have no download or history.</footer>
    </main>
  </>
}

export function getServerSideProps({res}:import('next').GetServerSidePropsContext){
  res.setHeader('Cache-Control','private, no-store, max-age=0, must-revalidate')
  return {props:{}}
}
