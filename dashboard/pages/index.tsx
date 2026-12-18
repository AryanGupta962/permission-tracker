import Head from 'next/head'
import {useRef,useState,useEffect,FormEvent} from 'react'
import type {User} from 'firebase/auth'
import RoomView from '../components/Room'
import {createRoom,joinRoom,Room} from '../lib/session'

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
      const room=await createRoom(await viewer.getIdToken())
      if(current===generation.current){
        setUser(viewer)
        setRooms(list=>[room,...list])
      }
    }catch(e){setError(e instanceof Error?e.message:'Session unavailable.')}
    finally{setBusy(false)}
  }
  async function login(event:FormEvent<HTMLFormElement>){
    event.preventDefault()
    const form=event.currentTarget
    const values=new FormData(form)
    form.reset()
    setError('');setBusy(true)
    try{
      const {signInWithEmailAndPassword}=await import('firebase/auth')
      const auth=await authClient()
      const result=await signInWithEmailAndPassword(auth,String(values.get('email')),String(values.get('password')))
      await add(result.user)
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
          <p>15 minutes maximum · Keep this tab visible. Hiding it ends active sharing.</p>
        </div>
        {user&&<button disabled={busy||rooms.length>=5} onClick={()=>add(user)}>+ Pair phone · {rooms.length}/5</button>}
      </div>
      {error&&<div className="notice" role="alert">{error}</div>}
      {mode==='viewer'&&!user&&<section>
        <aside><small>VIEWER SIGN-IN</small>
          <form onSubmit={login}>
            <h2>Connect your devices</h2>
            <label>Email<input type="email" name="email" autoComplete="username" required/></label>
            <label>Password<input type="password" name="password" autoComplete="current-password" required/></label>
            <button disabled={busy}>{busy?'Connecting…':'Sign in & pair →'}</button>
          </form>
        </aside>
        <article>
          <div className="bar"><strong>How it works</strong><span className="live">Encrypted</span></div>
          <div className="summary"><h2>01 &nbsp; Invite one owner</h2><p>Send a different private link to each phone. Compare the viewer UID before joining.</p></div>
          <div className="summary"><h2>02 &nbsp; Review together</h2><p>Each owner chooses a permission report or a private session. Camera and microphone start off.</p></div>
          <div className="summary"><h2>03 &nbsp; End at any time</h2><p>Shared items expire after one minute. Either participant can disconnect.</p></div>
        </article>
      </section>}
      {rooms.map(room=><RoomView key={room.id} room={room} close={()=>{
        setRooms(list=>list.filter(entry=>entry.id!==room.id))
        setError('Session '+room.id.slice(0,8)+' closed. Create a fresh invitation to reconnect.')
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
