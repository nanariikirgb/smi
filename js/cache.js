const DB_NAME='rpm-smi-catalog-v1';
const buildMode=['127.0.0.1','localhost'].includes(location.hostname)&&new URLSearchParams(location.search).get('buildPreviews')==='1';let prebuilt=null;
let dbPromise,storageFailed=false,packInfo=null,packBuffer=null,extraBuffer=null,zipPromise=null,thumbVersion='',backgroundGeneration=0,cacheClearing=false;
function database(){if(!dbPromise)dbPromise=new Promise((resolve,reject)=>{if(!globalThis.indexedDB){reject(Error('IndexedDB unavailable'));return}const req=indexedDB.open(DB_NAME,1);req.onupgradeneeded=()=>{const db=req.result;for(const store of ['state','thumbs'])if(!db.objectStoreNames.contains(store))db.createObjectStore(store)};req.onsuccess=()=>{const db=req.result;db.onversionchange=()=>db.close();resolve(db)};req.onerror=()=>reject(req.error);req.onblocked=()=>reject(Error('IndexedDB blocked'))}).catch(e=>{console.warn('Local cache unavailable',e);storageFailed=true;return null});return dbPromise}
async function dbOp(store,mode,fn){if(cacheClearing)return undefined;const db=await database();if(!db)return undefined;try{return await new Promise((resolve,reject)=>{const tx=db.transaction(store,mode);let req=fn(tx.objectStore(store));tx.oncomplete=()=>resolve(req?.result);tx.onerror=()=>reject(tx.error||req?.error);tx.onabort=()=>reject(tx.error||Error('Cache transaction aborted'))})}catch(e){storageFailed=true;console.warn('Local cache operation failed',e);return undefined}}
const cacheGet=(store,key)=>dbOp(store,'readonly',s=>s.get(key));
const cachePut=(store,key,value)=>dbOp(store,'readwrite',s=>s.put(value,key));
const cacheClear=store=>dbOp(store,'readwrite',s=>s.clear());
function fingerprintHeaders(response){const etag=response.headers.get('etag');const modified=response.headers.get('last-modified'),length=response.headers.get('content-length');return etag?'etag:'+etag:modified&&length?'modified:'+modified+':'+length:null}
async function sha256(buffer){if(!globalThis.crypto?.subtle)return null;const hash=await crypto.subtle.digest('SHA-256',buffer);return Array.from(new Uint8Array(hash),n=>n.toString(16).padStart(2,'0')).join('')}
function randomVersion(){return globalThis.crypto?.randomUUID?.()||Date.now()+'-'+Math.random()}
let communityStale=false,recentOnly=false;
function recentDate(key){const t=Date.parse(communityItems[key]?.addedAt||'');return Number.isFinite(t)?t:0}
async function getMetadata(path,fallback){
 const community=path==='data/community-items.json';
 const project=value=>{if(!community)return value;if(!value?.items||typeof value.items!=='object'||Array.isArray(value.items))throw Error('Некорректная база каталога');const items=value.items;for(const [key,entry] of Object.entries(items)){if(!entry||typeof entry!=='object'||entry.addedAt)continue;let date=null;for(const event of Array.isArray(value.history?.[key])?value.history[key]:[]){if(event?.action==='restore'){date=null;continue}if(!date&&['approve','edit'].includes(event?.action)&&Number.isFinite(Date.parse(event.at)))date=event.at}if(date)entry.addedAt=date}return {items}};
 const remote=community&&!buildMode?'https://smi-pearl.vercel.app/api/catalog':path;
 const read=async url=>{const r=await fetch(url,{cache:'no-cache',signal:AbortSignal.timeout(12000)});if(!r.ok)throw Error(path+': HTTP '+r.status);return project(await r.json())};
 try{const value=await read(remote);if(community)communityStale=false;await cachePut('state','meta:'+path,value);return value}
 catch(e){if(community&&!buildMode)communityStale=true;const cached=await cacheGet('state','meta:'+path);if(cached!==undefined){console.warn('Using saved metadata',path);return project(cached)}if(remote!==path)try{return await read(path)}catch{}if(fallback!==undefined)return fallback;throw e}
}
const extraPackPath='data/resourcepack-extra.zip';
async function extraPack(method='GET'){
 const r=await fetch(extraPackPath,{method,cache:'no-cache',signal:AbortSignal.timeout(15000)});
 if(r.status===404)return {present:false,validator:null,buffer:null};
 if(!r.ok)throw Error('Дополнение: HTTP '+r.status);
 const buffer=method==='HEAD'?null:await r.arrayBuffer();
 if(buffer&&buffer.byteLength>16*1024*1024)throw Error('Слишком большое дополнение');
 return {present:true,validator:fingerprintHeaders(r),buffer};
}
function packValidator(base,extra){return !base?null:extra.present?(extra.validator?base+'|extra:'+extra.validator:null):base}
async function packDigest(buffer,extra){
 const base=await sha256(buffer),extraDigest=extra?await sha256(extra):null;
 return {digest:extra?(base&&extraDigest?await sha256(new TextEncoder().encode(base+':'+extraDigest)):null):base,extraDigest:extra?(extraDigest||'unknown'):null};
}
async function downloadPack(showProgress=true){
 const [base,extra]=await Promise.all([downloadBasePack(showProgress),extraPack()]);
 return {...base,extraBuffer:extra.buffer,validator:packValidator(base.validator,extra)};
}
async function unpackLazy(){
 if(zip)return zip;
 if(!zipPromise)zipPromise=(async()=>{
  let buffer=packBuffer,extra=extraBuffer;
  if(!buffer){const record=await cacheGet('state','archive');if(record?.version===packInfo?.version&&record.buffer instanceof ArrayBuffer&&(!packInfo.extraDigest||record.extraBuffer instanceof ArrayBuffer)){buffer=record.buffer;extra=record.extraBuffer||null}}
  if(!buffer){
   const fresh=await downloadPack(false),identity=await packDigest(fresh.buffer,fresh.extraBuffer);
   if(packInfo?.digest&&identity.digest!==packInfo.digest)throw Error('Ресурс-пак обновился. Обновите страницу.');
   if(!packInfo?.digest&&packInfo?.validator&&fresh.validator!==packInfo.validator)throw Error('Ресурс-пак обновился. Обновите страницу.');
   buffer=fresh.buffer;extra=fresh.extraBuffer;await cachePut('state','archive',{version:packInfo.version,buffer,extraBuffer:extra});
  }
  if(typeof JSZip==='undefined')throw Error('Библиотека JSZip не загрузилась');
  const merged=await JSZip.loadAsync(buffer);
  if(extra){
   const addition=await JSZip.loadAsync(extra);
   for(const [name,file] of Object.entries(addition.files)){
    if(file.dir)continue;
    if(!name.startsWith('assets/minecraft/')||name.includes('..')||file.unsafeOriginalName&&file.unsafeOriginalName!==name||merged.file(name))throw Error('Недопустимый файл дополнения: '+name);
    merged.file(name,await file.async('uint8array'),{createFolders:false});
   }
  }
  zip=merged;packBuffer=null;extraBuffer=null;return zip;
 })().catch(e=>{zipPromise=null;throw e});return zipPromise;
}
async function initPack(){
 prebuilt=null;let extra=null;
 try{extra=await extraPack('HEAD')}catch(e){console.warn('Дополнение недоступно',e)}
 if(!buildMode&&extra!==null){try{
  const response=await fetch('data/previews/manifest.json',{cache:'no-cache',signal:AbortSignal.timeout(5000)});
  if(response.ok){const m=await response.json();
   if(m.indexVersion===INDEX_VERSION&&m.previewVersion===PREVIEW_VERSION&&/^[a-f0-9]{64}$/.test(m.digest)&&Boolean(m.extraDigest)===extra.present&&Array.isArray(m.models)&&m.models.length&&Array.isArray(m.ready)&&typeof m.thumbVersion==='string'){
    prebuilt={...m,keys:new Set(m.ready)};packInfo={indexVersion:INDEX_VERSION,version:m.digest,digest:m.digest,extraDigest:m.extraDigest||null,models:m.models};progress(85,'Готовый каталог получен');return {data:new Map(m.models.map(x=>[x.key,x])),warm:true}
   }
  }
 }catch(e){console.warn('Prebuilt previews unavailable',e)}}
 const saved=await cacheGet('state','packInfo');let validator=null,online=true;
 try{const head=await fetch('data/resourcepack.zip',{method:'HEAD',cache:'no-cache',signal:AbortSignal.timeout(10000)});if(!head.ok)throw Error('HEAD '+head.status);if(extra===null)extra=await extraPack('HEAD');validator=packValidator(fingerprintHeaders(head),extra)}catch(e){online=false;console.warn('Archive version check failed',e)}
 const valid=saved?.indexVersion===INDEX_VERSION&&saved.version&&Array.isArray(saved.models)&&saved.models.length>0;
 if(valid&&((validator&&validator===saved.validator)||!online)){packInfo=saved;progress(85,online?'Каталог найден в кэше':'Нет связи, используется сохранённый каталог');return {data:new Map(saved.models.map(x=>[x.key,x])),warm:true}}
 let fresh;try{fresh=await downloadPack(true)}catch(e){if(valid){packInfo=saved;progress(85,'Используется сохранённый каталог');return {data:new Map(saved.models.map(x=>[x.key,x])),warm:true}}throw e}
 const identity=await packDigest(fresh.buffer,fresh.extraBuffer),digest=identity.digest;
 if(valid&&digest&&digest===saved.digest){
  packInfo={...saved,...identity,validator:fresh.validator};await cachePut('state','archive',{version:packInfo.version,buffer:fresh.buffer,extraBuffer:fresh.extraBuffer});await cachePut('state','packInfo',packInfo);packBuffer=fresh.buffer;extraBuffer=fresh.extraBuffer;return {data:new Map(saved.models.map(x=>[x.key,x])),warm:true}
 }
 packInfo={indexVersion:INDEX_VERSION,version:digest||randomVersion(),...identity,validator:fresh.validator,models:[]};packBuffer=fresh.buffer;extraBuffer=fresh.extraBuffer;progress(76,'Распаковка архива…');await unpackLazy();const data=await scanModels();if(!data.size)throw Error('В архиве не найдены модели');packInfo.models=[...data.values()];await cachePut('state','archive',{version:packInfo.version,buffer:fresh.buffer,extraBuffer:fresh.extraBuffer});await cachePut('state','packInfo',packInfo);return {data,warm:false}
}
async function initThumbVersion(assemblyData){const hash=await sha256(new TextEncoder().encode(JSON.stringify(assemblyData)));thumbVersion=packInfo.version+':'+PREVIEW_VERSION+':'+(hash||JSON.stringify(assemblyData));if(prebuilt&&prebuilt.thumbVersion!==thumbVersion)prebuilt=null;const prev=await cacheGet('state','thumbVersion');if(prev!==thumbVersion){await cacheClear('thumbs');await cachePut('state','thumbVersion',thumbVersion)}}
let runningRenders=0;const renderQueue=[];
function scheduleRender(fn,priority){return new Promise((resolve,reject)=>{const job={fn,resolve,reject};if(priority)renderQueue.unshift(job);else renderQueue.push(job);pumpRenders()})}
function pumpRenders(){while(runningRenders<3&&renderQueue.length){const job=renderQueue.shift();runningRenders++;Promise.resolve().then(job.fn).then(job.resolve,job.reject).finally(()=>{runningRenders--;pumpRenders()})}}
function startBackground(){const generation=++backgroundGeneration;if(storageFailed||prebuilt||buildMode)return;let i=0,completed=0;const work=async()=>{if(generation!==backgroundGeneration||storageFailed||cacheClearing)return;if(document.hidden){setTimeout(work,2000);return}if(renderQueue.length||runningRenders){setTimeout(work,800);return}if(i>=items.length){$('cacheNote').hidden=false;$('cacheNote').textContent='Превью готовы: '+completed+' / '+items.length+'. Готовые изображения сохранены в кэше.';return}const x=items[i++];if(await thumb(x,false))completed++;if(generation===backgroundGeneration&&!storageFailed)setTimeout(work,120)};setTimeout(work,1500)}

function staticThumbPath(key){return 'data/previews/'+encodeURIComponent(key.replace(':','_'))+'.png'}
async function loadStaticThumb(key){if(!prebuilt?.keys.has(key))return '';try{const r=await fetch(staticThumbPath(key),{cache:'force-cache'});if(!r.ok)return '';const blob=await r.blob();if(blob.type!=='image/png'||blob.size>500000)return '';return await new Promise((resolve,reject)=>{const f=new FileReader();f.onload=()=>resolve(f.result);f.onerror=reject;f.readAsDataURL(blob)})}catch{return ''}}
async function thumb(x,priority=true){if(cache.has(x.key))return cache.get(x.key);const version=thumbVersion,key=version+'|'+x.key;const task=(async()=>{const staticImage=await loadStaticThumb(x.key);if(staticImage)return staticImage;const saved=await cacheGet('thumbs',key);if(typeof saved==='string'&&saved.startsWith('data:image/png;base64,'))return saved;return scheduleRender(async()=>{await unpackLazy();const url=await modelPreview(x);if(url&&version===thumbVersion&&!cacheClearing)await cachePut('thumbs',key,url);return url},priority)})().catch(e=>{console.warn(x.key,e);return ''});cache.set(x.key,task);task.then(url=>{if(!url){if(cache.get(x.key)===task)cache.delete(x.key)}while(cache.size>160)cache.delete(cache.keys().next().value)});return task}
