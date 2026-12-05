import {useEffect,useMemo,useState} from "react";
import {api} from "../api";
import type {Attendance} from "./types";

export function mergeAttendance(previous:Attendance|undefined,value:Attendance):Attendance {
 if(!previous||previous.day!==value.day||previous.member?.id!==value.member?.id)return value;
 const retained=previous.sessions.filter(old=>!value.sessions.some(fresh=>fresh.id===old.id));
 return retained.length?{...value,sessions:[...value.sessions,...retained].sort((a,b)=>b.id-a.id),nextCursor:previous.nextCursor}:value;
}

export function useAttendance(path:string){
 const [data,setData]=useState<Attendance>(),[loading,setLoading]=useState(true),[error,setError]=useState(""),[tick,setTick]=useState(0);
 const refresh=()=>setTick(v=>v+1);
 useEffect(()=>{let alive=true;setLoading(true);api<Attendance>(path).then(value=>{if(alive){setData(previous=>mergeAttendance(previous,value));setError("")}}).catch(e=>{if(alive)setError(e.message)}).finally(()=>{if(alive)setLoading(false)});return()=>{alive=false}},[path,tick]);
 useEffect(()=>{const timer=window.setInterval(refresh,15000);const visible=()=>{if(document.visibilityState==="visible")refresh()};window.addEventListener("attendance-changed",refresh);document.addEventListener("visibilitychange",visible);return()=>{window.clearInterval(timer);window.removeEventListener("attendance-changed",refresh);document.removeEventListener("visibilitychange",visible)}},[]);
 return {data,setData,loading,error,refresh};
}
export function useAttendanceClock(data?:Pick<Attendance,"serverNow">){
 const anchor=useMemo(()=>({server:data?Date.parse(data.serverNow):Date.now(),received:performance.now()}),[data?.serverNow]);
 const [,render]=useState(0);
 useEffect(()=>{const timer=window.setInterval(()=>render(v=>v+1),1000);return()=>window.clearInterval(timer)},[]);
 return anchor.server+Math.max(0,performance.now()-anchor.received);
}
