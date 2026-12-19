import Head from 'next/head'
import {useRef,useState,useEffect,FormEvent} from 'react'
import type {User} from 'firebase/auth'
import RoomView from '../components/Room'
import {joinRoom,Room} from '../lib/session'
import Devices from '../components/Devices'
import {clearPasswordKey,preparePasswordVaultKey,setPendingUnlock} from '../lib/vaultKey'

async function authClient(){
  const {getApps,initializeApp}=await import('firebase/app')
  const {getAuth,initializeAuth,browserLocalPersistence}=await import('firebase/auth')
  if(getApps().length)return getAuth(getApps()[0])
  const apiKey=process.env.NEXT_PUBLIC_FIREBASE_API_KEY,projectId=process.env.NEXT_PUBLIC_FIREBASE_PROJECT_ID
  if(!apiKey||!projectId)throw Error('Firebase Auth is not configured.')
  return initializeAuth(initializeApp({apiKey,projectId}),{persistence:browserLocalPersistence})
}

export default function Home(){
  const [user,setUser]=useState<User|null>(null)
  const [rooms,setRooms]=useState<Room[]>([])
  const [mode,setMode]=useState<'loading'|'owner'|'viewer'>('loading')
  const [error,setError]=useState('')
  const [busy,setBusy]=useState(false)
  const [showPassword,setShowPassword]=useState(false)
  const invitation=useRef<Promise<Room>|null>(null)
  const generation=useRef(0)
  useEffect(()=>{
    let disposed=false
    let unsubscribe:()=>void=()=>{}
    if(location.hash||invitation.current){
      if(!invitation.current){
        const hash=location.hash
        history.replaceState(null,'',location.pathname)
        invitation.current=joinRoom(hash)
      }
      setMode('owner')
      invitation.current.then(room=>{if(!disposed)setRooms([room])})
        .catch(()=>{if(!disposed)setError('Invitation invalid or expired. Ask for a new one.')})
      const end=()=>{disposed=true;setRooms([])}
      window.addEventListener('pagehide',end)
      return ()=>{disposed=true;window.removeEventListener('pagehide',end)}
    }

    async function watchViewer(){
      const auth=await authClient()
      if(disposed)return
      unsubscribe=auth.onAuthStateChanged(viewer=>{
        generation.current++
        setRooms([]);setUser(viewer);setMode('viewer');setError('')
        setShowPassword(false);setBusy(false)
      })
    }
    watchViewer().catch(()=>{
      if(!disposed){setMode('viewer');setError('Cannot restore sign-in. Check Firebase configuration.')}
    })
    // Room connections are released on pagehide, including back/forward cache visits.
    const resume=(event:PageTransitionEvent)=>{if(event.persisted)location.reload()}
    window.addEventListener('pageshow',resume)
    return ()=>{
      disposed=true
      generation.current++
      unsubscribe()
      window.removeEventListener('pageshow',resume)
    }
  },[])
  async function login(event:FormEvent<HTMLFormElement>){
    event.preventDefault()
    const current=generation.current
    const form=event.currentTarget
    const values=new FormData(form)
    form.reset()
    setError('');setBusy(true)
    let finishUnlock!:()=>void
    setPendingUnlock(new Promise<void>(resolve=>{finishUnlock=resolve}))
    try{
      const {signInWithEmailAndPassword}=await import('firebase/auth')
      const auth=await authClient()
      const cred=await signInWithEmailAndPassword(auth,String(values.get('email')??'').trim(),String(values.get('password')??''))
      await preparePasswordVaultKey(cred.user.uid,String(values.get('password')??''))
    }catch{
      if(current===generation.current){
        setError('Cannot sign in. Check Firebase configuration and credentials.')
        setBusy(false)
      }
    }finally{
      finishUnlock()
      setPendingUnlock(null)
    }
  }
  async function logout(){
    if(busy)return
    setError('');setBusy(true)
    try{
      if(user)await clearPasswordKey(user.uid)
      await (await authClient()).signOut()
    }
    catch{setBusy(false);setError('Could not sign out. Please try again.')}
  }
  const owner=mode==='owner'
  return <>
    <Head><title>Permission Tester · Private sessions</title><meta name="referrer" content="no-referrer"/></Head>
    <header><nav><b><span className="mark">✓</span> Permission Tester</b>
      {user?<button className="light" disabled={busy} onClick={logout}>{busy?'Signing out…':'Sign out'}</button>:<small>PRIVATE SESSIONS</small>}</nav></header>
    <main>
      <div className="title">
        <div><h1>{owner?'Your sharing controls':'Device sessions'}</h1>
          <p>{owner?'Keep this tab visible. Hiding it ends the browser session.':
            'Cloud-synced permanent connections · Sign in from any device to view your saved devices and live updates.'}</p>
        </div>
      </div>
      {error&&<div className="notice" role="alert">{error}</div>}
      {mode==='loading'&&<p role="status">Loading sessions…</p>}
      {user&&<Devices key={user.uid} viewer={user}/>}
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
            <button disabled={busy}>{busy?'Connecting…':'Sign in →'}</button>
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
        setRooms([])
        setError('Browser session ended.')
      }}/>)}
      <footer>Permission reports can be saved separately. Private shares have no download or history.</footer>
    </main>
  </>
}

export function getServerSideProps({res}:import('next').GetServerSidePropsContext){
  res.setHeader('Cache-Control','private, no-store, max-age=0, must-revalidate')
  return {props:{}}
}
