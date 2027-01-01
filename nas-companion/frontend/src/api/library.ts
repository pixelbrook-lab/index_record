import { useEffect, useState } from 'react';
import type { RecordItem } from './client';
import type { ArchiveScope, OpenIntent } from './activity';

export async function lib<T>(path:string,init:RequestInit={}):Promise<T>{
  const resp=await fetch('/api/v1/library'+path, {credentials:'same-origin',...init});
  const data=await resp.json().catch(()=>null);
  if(!resp.ok||!data)throw new Error(typeof data?.detail==='string'?data.detail:`操作未完成（HTTP ${resp.status}）`);
  return data as T;
}

export function send<T>(path:string,body:unknown){
  return lib<T>(path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
}

export function useRead<T>(path:string|null,nonce=0,guard?:ArchiveScope,keepOnRefresh=false){
  const [result,set]=useState<{key:string,scope?:string,data?:T,error?:string}>({key:''});
  const archive=guard?.archiveId, generation=guard?.archiveGeneration;
  const scope=JSON.stringify([path,archive,generation]);
  const key=scope+'@'+nonce;
  useEffect(()=>{
    if(!path)return;
    const ctrl=new AbortController();
    const headers=archive ? {'X-Archive-Id':archive,'X-Archive-Min-Generation':String(generation)} : undefined;
    lib<T>(path,{signal:ctrl.signal,headers}).then(data=>{if(!ctrl.signal.aborted)set({key,scope,data})})
      .catch(error=>{if(!ctrl.signal.aborted)set({key,error:error.message})});
    return ()=>ctrl.abort();
  },[path,key,scope,archive,generation]);
  return result.key===key?result:{key,data:keepOnRefresh&&result.scope===scope?result.data:undefined};
}

export type Page<T>={items:T[];total:number;size:number};
export type Version={id:number;recordId:number|null;platform:string;title:string;preview:string;firstTime:number;lastTime:number;count:number};
export type Article=Version & {text:string;size:number;captures:{id:number;ts:number}[]};
export type Source={recordId:number;title:string;author:string;platform:string;time:number};
export type Picture={sha:string;mediaId:number;width:number;height:number;kind:'exact'|'near'|'visual';score:number;sources:Source[]};
export type ThreadRow=RecordItem & {parentRecordId:number|null;depth:number};
export type Thread=Page<ThreadRow> & {root:ThreadRow;partial:boolean;target:number;targetIndex:number;ancestors:ThreadRow[];page:number};
export type Reader={type:'thread'|'versions'|'export'|'article';id:number;terms?:string[];intent?:OpenIntent};
export type Tab='calendar'|'versions'|'pictures'|'reading'|'folders'|'links'|'stats'|'storage'|'media'|'backup'|'projects'|'collections'|'annual';
export type Action='backup'|'inspect'|'verify'|'recover'|'fingerprints';
export type Job={action:Action;state:'running'|'done'|'failed'|'cancelled';phase:string;done:number;total:number;start:number;
  result?:{directory?:string;checked?:number;indexed?:number;skipped?:number;id?:string;written?:number}};
export type Backup={id:string;time:number;error?:boolean;records:number;snapshots:number;images:number;bytes:number;written:number;smart_folders:number};
export type Scan={time:number;archiveOK:boolean;searchOK:boolean;missing:number;corrupt:number;thumbnailMissing:number;
  indexMismatch:number;extraIndex:number;examples:{id:number;reason:string}[]};
export type Maintenance={sets:Backup[];job:Job|null;directory:string;scan:Scan|null;restored:string[]};
