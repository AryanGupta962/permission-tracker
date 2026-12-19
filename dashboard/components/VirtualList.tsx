import {type ReactNode,type RefObject,useEffect,useLayoutEffect,useMemo,useRef,useState} from 'react'

type VirtualListProps<T>={
  items:T[]
  estimateSize:number
  height?:number
  overscan?:number
  resetKey?:string
  ariaLabel:string
  getKey:(item:T,index:number)=>string|number
  renderItem:(item:T,index:number)=>ReactNode
}

function VirtualRow({
  rowKey,
  observerRef,
  nodeKeysRef,
  onMeasure,
  children
}:{
  rowKey:string|number
  observerRef:RefObject<ResizeObserver|null>
  nodeKeysRef:RefObject<WeakMap<Element,string|number>>
  onMeasure:(key:string|number,height:number)=>void
  children:ReactNode
}){
  const ref=useRef<HTMLDivElement|null>(null)
  useLayoutEffect(()=>{
    const el=ref.current
    if(!el)return
    nodeKeysRef.current.set(el,rowKey)
    const measured=el.getBoundingClientRect().height
    if(measured>0)onMeasure(rowKey,measured)
    const observer=observerRef.current
    observer?.observe(el)
    return ()=>{observer?.unobserve(el)}
  },[rowKey,observerRef,nodeKeysRef,onMeasure])
  return <div ref={ref} className="vlist-item">{children}</div>
}

function findStartIndex(offsets:number[],count:number,scrollTop:number){
  let low=0,high=count-1,ans=0
  while(low<=high){
    const mid=(low+high)>>>1
    if(offsets[mid+1]>scrollTop){ans=mid;high=mid-1}
    else low=mid+1
  }
  return ans
}

export default function VirtualList<T>({
  items,
  estimateSize,
  height=480,
  overscan=6,
  resetKey='',
  ariaLabel,
  getKey,
  renderItem
}:VirtualListProps<T>){
  const scrollRef=useRef<HTMLDivElement|null>(null)
  const heightsRef=useRef(new Map<string|number,number>())
  const nodeKeysRef=useRef(new WeakMap<Element,string|number>())
  const observerRef=useRef<ResizeObserver|null>(null)
  const rafRef=useRef<number|null>(null)
  const [scrollTop,setScrollTop]=useState(0)
  const [viewportHeight,setViewportHeight]=useState(height)
  const [measureVersion,setMeasureVersion]=useState(0)

  const scheduleMeasure=useRef(()=>{
    if(rafRef.current!==null)return
    rafRef.current=requestAnimationFrame(()=>{
      rafRef.current=null
      setMeasureVersion(v=>v+1)
    })
  }).current

  const recordHeight=useRef((key:string|number,measured:number)=>{
    const prev=heightsRef.current.get(key)
    if(prev===undefined||Math.abs(measured-prev)>0.5){
      heightsRef.current.set(key,measured)
      scheduleMeasure()
    }
  }).current

  useEffect(()=>{
    const container=scrollRef.current
    if(!container||typeof ResizeObserver==='undefined')return
    const observer=new ResizeObserver(entries=>{
      let changed=false
      for(const entry of entries){
        if(entry.target===container){
          const nextHeight=entry.contentRect.height
          if(nextHeight>0)setViewportHeight(prev=>Math.abs(prev-nextHeight)>0.5?nextHeight:prev)
          continue
        }
        const key=nodeKeysRef.current.get(entry.target)
        if(key===undefined)continue
        const measured=entry.borderBoxSize?.[0]?.blockSize??entry.target.getBoundingClientRect().height
        if(measured<=0)continue
        const prev=heightsRef.current.get(key)
        if(prev===undefined||Math.abs(measured-prev)>0.5){
          heightsRef.current.set(key,measured)
          changed=true
        }
      }
      if(changed)scheduleMeasure()
    })
    observerRef.current=observer
    observer.observe(container)
    const initialHeight=container.getBoundingClientRect().height
    if(initialHeight>0)setViewportHeight(initialHeight)
    return ()=>{
      if(rafRef.current!==null){cancelAnimationFrame(rafRef.current);rafRef.current=null}
      observer.disconnect()
      observerRef.current=null
    }
  },[scheduleMeasure])

  useEffect(()=>{
    if(scrollRef.current)scrollRef.current.scrollTop=0
    setScrollTop(0)
  },[resetKey])

  // Prevent unbounded cache growth when lists change heavily.
  useEffect(()=>{
    if(heightsRef.current.size>5000){
      const active=new Set<string|number>()
      for(let i=0;i<items.length;i++)active.add(getKey(items[i],i))
      for(const k of heightsRef.current.keys()){
        if(!active.has(k))heightsRef.current.delete(k)
      }
    }
  },[items,getKey])

  const {offsets,totalHeight}=useMemo(()=>{
    const next=new Array<number>(items.length+1)
    next[0]=0
    for(let i=0;i<items.length;i++){
      const key=getKey(items[i],i)
      next[i+1]=next[i]+(heightsRef.current.get(key)??estimateSize)
    }
    return {offsets:next,totalHeight:next[items.length]}
  },[items,estimateSize,getKey,measureVersion])

  const count=items.length
  const firstVisible=count?findStartIndex(offsets,count,scrollTop):0
  let lastVisible=firstVisible
  const bottomLimit=scrollTop+viewportHeight
  while(lastVisible+1<count&&offsets[lastVisible+1]<bottomLimit)lastVisible++
  const start=Math.max(0,firstVisible-overscan)
  const end=Math.min(count-1,lastVisible+overscan)

  return <div
    ref={scrollRef}
    className="vlist"
    role="region"
    aria-label={ariaLabel}
    style={{height:`${height}px`}}
    onScroll={e=>setScrollTop(e.currentTarget.scrollTop)}
  >
    <div className="vlist-inner" style={{height:`${totalHeight}px`}}>
      <div className="vlist-window" style={{transform:`translateY(${offsets[start]??0}px)`}}>
        {items.slice(start,end+1).map((item,idx)=>{
          const index=start+idx
          const key=getKey(item,index)
          return <VirtualRow key={key} rowKey={key} observerRef={observerRef} nodeKeysRef={nodeKeysRef} onMeasure={recordHeight}>
            {renderItem(item,index)}
          </VirtualRow>
        })}
      </div>
    </div>
  </div>
}
