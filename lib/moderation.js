const crypto=require('node:crypto');
const {AsyncLocalStorage}=require('node:async_hooks');
const requestBudget=new AsyncLocalStorage();
function withDeadline(ms,fn){return requestBudget.run(AbortSignal.timeout(ms),fn)}
function upstreamSignal(){return requestBudget.getStore()||AbortSignal.timeout(10000)}
const PREFIX='smi:moderation:v1:';
const K=s=>PREFIX+s;
const keyOk=s=>typeof s==='string'&&/^[a-z0-9_]+:\d+$/i.test(s);
const idOk=s=>typeof s==='string'&&/^(?:[1-9]\d{0,11}|[0-9a-f-]{36})$/.test(s);
const clean=s=>String(s??'').replace(/[\u0000-\u001f\u007f]/g,' ').trim();
const redisUrl=()=>process.env.UPSTASH_REDIS_REST_URL||process.env.KV_REST_API_URL||process.env.STORAG_KV_REST_API_URL;
const redisToken=()=>process.env.UPSTASH_REDIS_REST_TOKEN||process.env.KV_REST_API_TOKEN||process.env.STORAG_KV_REST_API_TOKEN;
function configured(){return !!(redisUrl()&&redisToken())}
function upstreamError(service,reason,httpStatus=0){
 return Object.assign(Error(service==='redis'?'Ошибка хранилища':'Ошибка GitHub'),{service,reason,httpStatus});
}
function upstreamReason(status,message=''){
 const s=typeof message==='string'?message:'';
 if(status===429||/rate.limit|quota|monthly.*limit|request.*limit|max.*request|too many requests/i.test(s))return 'rate_limit';
 if(status===401||status===403||/invalid.*token|unauthorized|wrongpass|noauth|authentication/i.test(s))return 'authorization';
 return 'upstream_error';
}
async function redis(...cmd){
  if(!configured())throw Error('Redis не настроен');
  let r,d;
  try{r=await fetch(redisUrl(),{method:'POST',headers:{Authorization:'Bearer '+redisToken(),'Content-Type':'application/json'},body:JSON.stringify(cmd),signal:upstreamSignal()})}
  catch(e){throw upstreamError('redis',e?.name==='TimeoutError'||e?.name==='AbortError'?'timeout':'network')}
  try{d=await r.json()}catch{throw upstreamError('redis',r.ok?'invalid_response':upstreamReason(r.status),r.status)}
  if(!r.ok||d.error)throw upstreamError('redis',upstreamReason(r.status,d.error),r.status);
  return d.result;
}
const parse=v=>typeof v==='string'?JSON.parse(v):v;
async function limit(key,max,seconds){
 const n=await redis('EVAL',"local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],ARGV[1]) end; return n",1,K('limit:'+key),seconds);
 return Number(n)<=max;
}
function ip(req){return crypto.createHash('sha256').update(String(req.headers['x-vercel-forwarded-for']||req.headers['x-forwarded-for']||req.socket?.remoteAddress||'unknown').split(',')[0].trim()).digest('hex')}
function submissionFingerprint(data){const base=data.key+'\n'+clean(data.name).toLowerCase()+'\n'+clean(data.comment).toLowerCase()+'\n'+String(data.price??'')+'\n'+clean(data.rarity).toLowerCase();return crypto.createHash('sha256').update(base+(data.photoFingerprint?'\n'+data.photoFingerprint:'')).digest('hex')}
async function ensureNumbers(){
 await redis('EVAL',"if redis.call('EXISTS',KEYS[1])==1 then return 1 end; local ids=redis.call('ZRANGE',KEYS[2],0,-1); local n=0; for _,id in ipairs(ids) do n=n+1; redis.call('SET',ARGV[1]..id,tostring(n)); redis.call('SET',ARGV[2]..n,id); end; redis.call('SET',KEYS[1],n); return 1",2,K('sequence'),K('all'),K('number:'),K('legacy:'));
}
async function resolveId(id){if(!idOk(id))return null;await ensureNumbers();if(/^\d+$/.test(id))return await redis('GET',K('legacy:'+id))||id;return id}
async function numbered(r){if(!r)return null;return {...r,number:/^\d+$/.test(r.id)?Number(r.id):Number(await redis('GET',K('number:'+r.id)))||null}}
async function duplicateSubmission(data){const id=await redis('GET',K('dedup:'+submissionFingerprint(data)));if(!id)return null;await ensureNumbers();return /^\d+$/.test(id)?id:String(await redis('GET',K('number:'+id))||id)}
async function submit(data){
 await ensureNumbers();
 const createdAt=new Date().toISOString(),record={key:data.key,model:clean(data.model),category:clean(data.category),name:clean(data.name),comment:clean(data.comment),suggestedPrice:data.price??null,suggestedRarity:clean(data.rarity),photos:data.photos||[],createdAt,status:'pending'};
 const fingerprint=submissionFingerprint(data);
 const result=await redis('EVAL',"local old=redis.call('GET',KEYS[1]); if old then return {old,1} end; local id=tostring(redis.call('INCR',KEYS[2])); local row=cjson.decode(ARGV[1]); row.id=id; row.number=tonumber(id); redis.call('SET',ARGV[4]..id,cjson.encode(row)); redis.call('SET',ARGV[5]..id,ARGV[2]); redis.call('ZADD',KEYS[3],ARGV[3],id); redis.call('ZADD',KEYS[4],ARGV[3],id); redis.call('SET',KEYS[1],id,'EX',86400); return {id,0}",4,K('dedup:'+fingerprint),K('sequence'),K('all'),K('pending'),JSON.stringify(record),data.preview,Date.now(),K('row:'),K('png:'));
 const raw=String(result[0]),number=/^\d+$/.test(raw)?raw:String(await redis('GET',K('number:'+raw))||raw);
 return {id:number,duplicate:Number(result[1])===1};
}
async function row(id){const resolved=await resolveId(id);return resolved?numbered(parse(await redis('GET',K('row:'+resolved)))):null}
const missingFilters=new Set(['name','price','rarity','collection']);
const filteredPageScript=`
 local count=redis.call('ZCARD',KEYS[1])
 local found=0
 local page={}
 for start=0,count-1,100 do
  local ids=redis.call('ZREVRANGE',KEYS[1],start,math.min(start+99,count-1))
  for _,id in ipairs(ids) do
   local raw
   if ARGV[3]=='hash' then raw=redis.call('HGET',KEYS[2],id) else raw=redis.call('GET',KEYS[2]..id) end
   if raw then
    local ok,row=pcall(cjson.decode,raw)
    if ok and type(row)=='table' then
     local field=ARGV[2]
     local value=row[field]
     if field=='price' then value=row.suggestedPrice end
     if field=='rarity' then value=row.suggestedRarity end
     if value==nil or value==cjson.null or (type(value)=='string' and string.match(value,'^%s*const rows=ids.length?await redis('MGET',...ids.map(id=>K('row:'+id))):[];const parsed=rows.map(parse).filter(Boolean);const legacy=parsed.filter(r=>!(/^\d+$/.test(r.id)));const numbers=legacy.length?await redis('MGET',...legacy.map(r=>K('number:'+r.id))):[];const lookup=new Map(legacy.map((r,i)=>[r.id,Number(numbers[i])||null]));return {rows:parsed.map(r=>({...r,number:/^\d+$/.test(r.id)?Number(r.id):lookup.get(r.id)})),total:filtered?Number(filtered[0]):Number(await redis('ZCARD',index))}}
async function lock(id){const token=crypto.randomUUID();return await redis('SET',K('lock:'+id),token,'NX','EX',90)==='OK'?token:null}
async function unlock(id,token){await redis('EVAL',"if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",1,K('lock:'+id),token)}
async function finish(row,decision,token){const updated={...row,...decision,decidedAt:new Date().toISOString()};const ok=await redis('EVAL',"if redis.call('GET',KEYS[1])~=ARGV[1] then return 0 end; redis.call('SET',KEYS[2],ARGV[2]); redis.call('ZREM',KEYS[3],ARGV[3]); redis.call('ZADD',KEYS[4],ARGV[4],ARGV[3]); redis.call('DEL',KEYS[1]); return 1",4,K('lock:'+row.id),K('row:'+row.id),K('pending'),K('history'),token,JSON.stringify(updated),row.id,Date.now());if(!ok)throw Error('Блокировка истекла. Повторите действие.');return updated}
const sessionHash=t=>crypto.createHash('sha256').update(t).digest('hex');
function secretOk(password){const secret=process.env.ADMIN_PASSWORD||'';if(secret.length<16||typeof password!=='string'||password.length>256)return false;return crypto.timingSafeEqual(Buffer.from(sessionHash(password),'hex'),Buffer.from(sessionHash(secret),'hex'))}
function cookie(req){return (req.headers.cookie||'').split(';').map(x=>x.trim()).find(x=>x.startsWith('smi_admin='))?.slice(10)||''}
async function authenticated(req){const token=cookie(req);return /^[a-f0-9]{64}$/.test(token)&&!!await redis('GET',K('session:'+sessionHash(token)))}
async function login(res){const token=crypto.randomBytes(32).toString('hex');await redis('SET',K('session:'+sessionHash(token)),'1','EX',28800);res.setHeader('Set-Cookie','smi_admin='+token+'; Path=/api/admin; HttpOnly; Secure; SameSite=Strict; Max-Age=28800')}
async function logout(req,res){const t=cookie(req);if(/^[a-f0-9]{64}$/.test(t))await redis('DEL',K('session:'+sessionHash(t)));res.setHeader('Set-Cookie','smi_admin=; Path=/api/admin; HttpOnly; Secure; SameSite=Strict; Max-Age=0')}
let ingestCache=null,ingestFlight=null,ingestEpoch=0;
function invalidateIngestCache(){ingestEpoch++;ingestCache=null;ingestFlight=null}
// Redis is authoritative after the first successful migration; GitHub is a seed only.
const catalogDoc=K('catalog:v2:document'),catalogRev=K('catalog:v2:revision');
function recordedAddedAt(db,key,entry){
 if(typeof entry.addedAt==='string'&&Number.isFinite(Date.parse(entry.addedAt)))return entry.addedAt;
 const history=Array.isArray(db.history?.[key])?db.history[key]:[];
 let date=null;
 for(const event of history){
  if(event?.action==='restore'){date=null;continue}
  if(!date&&['approve','edit'].includes(event?.action)&&Number.isFinite(Date.parse(event.at)))date=event.at;
 }
 return date;
}
async function catalogSnapshot(){
 let pair=await redis('MGET',catalogDoc,catalogRev);
 if(!Array.isArray(pair)||pair.length!==2)throw upstreamError('redis','invalid_response');
 if(pair[0]===null&&pair[1]===null){
  const seed=await githubRequest('GET'),db=decodeCommunity(seed);
  for(const [key,entry] of Object.entries(db.items)){
   if(!keyOk(key)||!entry||typeof entry!=='object'||Array.isArray(entry))throw upstreamError('github','invalid_catalog');
   const added=recordedAddedAt(db,key,entry);
   if(added)entry.addedAt=added;
  }
  // Atomically seed once; concurrent requests must not overwrite the winning copy.
  await redis('EVAL',"if redis.call('EXISTS',KEYS[1],KEYS[2])==0 then redis.call('MSET',KEYS[1],ARGV[1],KEYS[2],ARGV[2]); return 1 end; return 0",2,catalogDoc,catalogRev,JSON.stringify(db),crypto.randomUUID());
  pair=await redis('MGET',catalogDoc,catalogRev);
 }
 if(!Array.isArray(pair)||typeof pair[0]!=='string'||typeof pair[1]!=='string'||!pair[1])throw upstreamError('redis','invalid_catalog');
 return {status:200,ok:true,data:{sha:pair[1],content:Buffer.from(pair[0]).toString('base64')}};
}
async function catalogStorage(method,body){
 if(method==='GET')return catalogSnapshot();
 invalidateIngestCache();
 try{
  const document=Buffer.from(body.content,'base64').toString('utf8');
  const ok=await redis('EVAL',"if redis.call('GET',KEYS[2])~=ARGV[1] or redis.call('EXISTS',KEYS[1])~=1 then return 0 end; redis.call('MSET',KEYS[1],ARGV[2],KEYS[2],ARGV[3]); return 1",2,catalogDoc,catalogRev,body.sha,document,crypto.randomUUID());
  return {ok:Number(ok)===1,status:Number(ok)===1?200:409};
 }finally{invalidateIngestCache()}
}
async function publicCatalog(){
 const db=await community(),items=Object.create(null);
 for(const [key,entry] of Object.entries(db.items)){
  if(!keyOk(key)||!entry||typeof entry!=='object'||Array.isArray(entry))continue;
  const row={};
  for(const field of ['name','price','rarity','collection','category','subcategory','description','hidden','updatedAt','addedAt'])if(Object.hasOwn(entry,field))row[field]=entry[field];
  items[key]=row;
 }
 return {items,hiddenCases:caseHiddenIds(db)};
}
async function githubRequest(method,body){
 if(method!=='GET')throw Error('GitHub используется только для первоначального импорта');
 if(!process.env.GITHUB_CONTENTS_TOKEN)throw Error('GITHUB_CONTENTS_TOKEN не настроен');
 const root='https://api.github.com/repos/nanariikirgb/smi';
 const headers={Authorization:'Bearer '+process.env.GITHUB_CONTENTS_TOKEN,Accept:method==='GET'?'application/vnd.github.object+json':'application/vnd.github+json','X-GitHub-Api-Version':'2022-11-28','Content-Type':'application/json','User-Agent':'smi-moderation'};
 const r=await fetch(root+'/contents/data/community-items.json'+(method==='GET'?'?ref=main':''),{method,headers,...(body?{body:JSON.stringify(body)}:{}),signal:upstreamSignal()});
 const d=await r.json();
 // Contents metadata omits the content for files larger than 1 MiB.
 // Read the immutable blob by its SHA so the content and update SHA always match.
 if(method==='GET'&&r.ok&&(d.encoding==='none'||!d.content)){
  if(!/^[a-f0-9]{40}$/.test(d.sha||''))throw upstreamError('github','invalid_catalog',r.status);
  const blob=await fetch(root+'/git/blobs/'+d.sha,{method:'GET',headers:{...headers,Accept:'application/vnd.github+json'},signal:upstreamSignal()});
  const data=await blob.json();
  if(!blob.ok)return {status:blob.status,data,ok:false};
  if(data.encoding!=='base64'||typeof data.content!=='string'||!data.content||data.sha!==d.sha)throw upstreamError('github','invalid_catalog',blob.status);
  d.content=data.content;d.encoding='base64';
 }
 return {status:r.status,data:d,ok:r.ok}
}
async function previouslyPublished(row){const get=await catalogStorage('GET');if(!get.ok)throw Error('Не удалось проверить каталог: '+get.status);const old=JSON.parse(Buffer.from(get.data.content,'base64').toString('utf8')).items?.[row.key];return old?.sourceId===row.id?old:null}
async function publish(row,fields,checkCatalog){
 for(let attempt=0;attempt<4;attempt++){
  const get=await catalogStorage('GET');if(!get.ok)throw Error('Не удалось прочитать каталог: '+get.status);
  const db=JSON.parse(Buffer.from(get.data.content,'base64').toString('utf8'));if(!db.items||typeof db.items!=='object'||Array.isArray(db.items))throw Error('Неверный формат базы');
  const old=db.items[row.key];if(old?.sourceId===row.id)return old;
  const missing = checkCatalog?.(db);
  if(!missing && old?.name?.trim())throw Error('Для этой модели уже есть название. Отклоните дубликат.');
  const entry={...old,...(missing || {name:fields.name,price:fields.price,rarity:fields.rarity}),sourceId:row.id,...(!old?{addedAt:new Date().toISOString()}:{}),updatedAt:new Date().toISOString()};
  db.items[row.key]=entry;db.history=db.history||{};audit(db,row.key,old,entry,'approve',entry.updatedAt);
  const put=await catalogStorage('PUT',{message:'Data',branch:'main',sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return entry;if(![409,422].includes(put.status))throw Error('Хранилище не сохранило название: '+put.status);
 }
 throw Error('База изменилась. Повторите одобрение.');
}

function decodeCommunity(get){
 if(!get.ok)throw Error('Не удалось прочитать каталог: '+get.status);
 const db=JSON.parse(Buffer.from(get.data.content,'base64').toString('utf8'));
 if(!db.items||typeof db.items!=='object'||Array.isArray(db.items))throw Error('Неверный формат базы');
 if(!db.history||typeof db.history!=='object'||Array.isArray(db.history))db.history={};
 return db;
}
async function community(){
 let get;
 try{get=await catalogStorage('GET')}catch(e){if(e?.service)throw e;throw upstreamError('redis',e?.name==='TimeoutError'||e?.name==='AbortError'?'timeout':'network')}
 if(!get.ok)throw upstreamError('github',upstreamReason(get.status,get.data?.message),get.status);
 try{return decodeCommunity(get)}catch{throw upstreamError('redis','invalid_catalog',get.status)}
}
// Cache only ingestion reads. Approval and editing always read the latest Redis revision.
async function communityForIngest(){
 if(ingestCache&&Date.now()<ingestCache.expires)return ingestCache.value;
 if(ingestFlight)return ingestFlight;
 const epoch=ingestEpoch;
 const flight=community().then(db=>{
  const value={items:db.items};
  if(epoch===ingestEpoch)ingestCache={value,expires:Date.now()+30000};
  return value;
 });
 ingestFlight=flight;
 try{return await flight}finally{if(ingestFlight===flight)ingestFlight=null}
}
async function publishGameBulk(rows, fieldsFor){
 for(let attempt=0;attempt<4;attempt++){
  const get=await catalogStorage('GET'),db=decodeCommunity(get),at=new Date().toISOString(),approved=[],seen=new Set();
  let changed=0;
  for(const row of rows){
   if(seen.has(row.key))continue;
   const before=db.items[row.key];
   if(before?.sourceId===row.id){approved.push({row,entry:before});seen.add(row.key);continue}
   const fields=fieldsFor(row,db);
   if(!fields||!Object.keys(fields).length)continue;
   const entry={...before,...fields,sourceId:row.id,...(!before?{addedAt:at}:{}),updatedAt:at};
   db.items[row.key]=entry;audit(db,row.key,before,entry,'approve',at);
   approved.push({row,entry});seen.add(row.key);changed++;
  }
  if(!changed)return {approved,changed};
  const put=await catalogStorage('PUT',{message:'Data',branch:'main',sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return {approved,changed};
  if(![409,422].includes(put.status))throw Error('Не удалось обновить каталог: '+put.status);
 }
 throw Object.assign(Error('Каталог изменился. Повторите одобрение.'),{status:409});
}
const own=(o,k)=>Object.prototype.hasOwnProperty.call(o,k);
function editorFields(input){
 if(!input||typeof input!=='object'||Array.isArray(input))throw Error('Неверные поля');
 const out={};
 for(const [k,v] of Object.entries(input)){
  if(k==='hidden'){if(typeof v!=='boolean')throw Error('Некорректная видимость');out[k]=v;continue}
  if(k==='price'){if(v!==null&&(!Number.isSafeInteger(v)||v<0||v>1000000000000))throw Error('Некорректная цена');out[k]=v;continue}
  const limits={name:100,rarity:50,category:80,subcategory:80,description:800};const max=own(limits,k)?limits[k]:0;
  if(!max||typeof v!=='string')throw Error('Неизвестное или некорректное поле: '+k);
  const val=clean(v);if(val.length>max||(k==='name'&&val.length===1))throw Error('Некорректная длина поля: '+k);
  out[k]=val;
 }
 return out;
}
const caseIds=new Set(require('../data/cases.json').filter(c=>c&&typeof c.id==='string'&&Array.isArray(c.rewards)&&c.rewards.length).map(c=>c.id));
function caseHiddenIds(db){return Array.isArray(db.hiddenCases)?[...new Set(db.hiddenCases.filter(id=>caseIds.has(id)))]:[]}
async function changeCaseVisibility(id,hidden){
 if(!caseIds.has(id)||typeof hidden!=='boolean')throw Object.assign(Error('Некорректный кейс'),{status:400});
 for(let i=0;i<4;i++){
  const get=await catalogStorage('GET'),db=decodeCommunity(get),ids=new Set(caseHiddenIds(db));
  if(hidden)ids.add(id);else ids.delete(id);db.hiddenCases=[...ids].sort();
  const put=await catalogStorage('PUT',{sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return db.hiddenCases;
 }
 throw Object.assign(Error('База изменилась. Повторите сохранение.'),{status:409});
}
function audit(db,key,before,after,action,at){
 db.history=db.history||{};
 const list=Array.isArray(db.history[key])?db.history[key]:[];
 list.push({at,action,before,after});
 db.history[key]=list.slice(-10);
}
function compactHistory(db){
 const history={};
 for(const [key,rows] of Object.entries(db.history||{})){
  if(!keyOk(key)||!Array.isArray(rows))continue;
  const compact=rows.filter(row=>row&&typeof row.at==='string'&&['approve','edit','restore','undo'].includes(row.action)).slice(-10).map(({at,action,before,after},i,a)=>i>=a.length-3&&before!==undefined&&after!==undefined?{at,action,before,after}:{at,action});
  if(compact.length)history[key]=compact;
 }
 db.history=history;
 return JSON.stringify(db)+'\n';
}
async function editCatalog(request){
 if(!Array.isArray(request.changes)||!request.changes.length||request.changes.length>50)throw Error('Выберите от 1 до 50 предметов');
 const seen=new Set();
 const changes=request.changes.map(c=>{
  if(!c||!keyOk(c.key)||seen.has(c.key)||!(c.expected===null||typeof c.expected==='string'))throw Error('Некорректная запись');seen.add(c.key);
  if(c.undo===true){if(typeof c.eventAt!=='string')throw Object.assign(Error('Неверная запись истории'),{status:400});return {key:c.key,expected:c.expected,undo:true,eventAt:c.eventAt}}
  if(c.restore===true)return {key:c.key,expected:c.expected,restore:true};
  const fields=editorFields(c.fields);if(!Object.keys(fields).length)throw Error('Нет изменений');
  return {key:c.key,expected:c.expected,fields};
 });
 for(let i=0;i<4;i++){
  const get=await catalogStorage('GET'),db=decodeCommunity(get),at=new Date().toISOString(),updated={},details={};
  for(const c of changes){
   const before=db.items[c.key]||null;
   if((before?.updatedAt||null)!==c.expected)throw Object.assign(Error('Предмет '+c.key+' уже изменён. Обновите каталог и повторите.'),{status:409});
   if(c.undo){const last=db.history[c.key]?.at(-1);if(!last||last.at!==c.eventAt||last.action==='undo'||last.before===undefined||last.after===undefined||JSON.stringify(last.after)!==JSON.stringify(before))throw Object.assign(Error('Последнее изменение больше нельзя отменить. Обновите историю.'),{status:409});const after=last.before===null?null:{...last.before,updatedAt:at};if(after===null)delete db.items[c.key];else db.items[c.key]=after;audit(db,c.key,before,after,'undo',at);details[c.key]=[{at,action:'undo',before,after}];updated[c.key]=after;continue}
   if(c.restore){if(before){delete db.items[c.key];audit(db,c.key,before,null,'restore',at);details[c.key]=[{at,action:'restore',before,after:null}]}updated[c.key]=null;continue}
   const after={...before,...c.fields,...(!before?{addedAt:at}:{}),updatedAt:at};
   db.items[c.key]=after;audit(db,c.key,before,after,'edit',at);details[c.key]=[{at,action:'edit',before,after}];updated[c.key]=after;
  }
  const put=await catalogStorage('PUT',{message:'Data',branch:'main',sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return {updated,history:details};
  if(![409,422].includes(put.status))throw Error('Хранилище не сохранило изменения: '+put.status);
 }
 throw Object.assign(Error('База изменилась. Повторите сохранение.'),{status:409});
}

module.exports={withDeadline,K,redis,parse,clean,keyOk,idOk,configured,limit,ip,submit,duplicateSubmission,resolveId,row,list,lock,unlock,finish,secretOk,authenticated,login,logout,publish,previouslyPublished,community,communityForIngest,publishGameBulk,editCatalog,publicCatalog,caseHiddenIds,changeCaseVisibility,filteredPage};)) then
      if found>=tonumber(ARGV[1]) and #page<20 then page[#page+1]=id end
      found=found+1
     end
    end
   end
  end
 end
 return {found,page}
`;
async function filteredPage(index,storage,offset,filter,type){if(!missingFilters.has(filter))return null;return redis('EVAL',filteredPageScript,2,index,storage,offset,filter,type)}
async function list(offset=0,mode='pending',filter=''){await ensureNumbers();const index=K(mode==='history'?'history':'pending');const filtered=await filteredPage(index,K('row:'),offset,filter,'string');const ids=filtered?filtered[1]:await redis('ZREVRANGE',index,offset,offset+19);const rows=ids.length?await redis('MGET',...ids.map(id=>K('row:'+id))):[];const parsed=rows.map(parse).filter(Boolean);const legacy=parsed.filter(r=>!(/^\d+$/.test(r.id)));const numbers=legacy.length?await redis('MGET',...legacy.map(r=>K('number:'+r.id))):[];const lookup=new Map(legacy.map((r,i)=>[r.id,Number(numbers[i])||null]));return {rows:parsed.map(r=>({...r,number:/^\d+$/.test(r.id)?Number(r.id):lookup.get(r.id)})),total:Number(await redis('ZCARD',index))}}
async function lock(id){const token=crypto.randomUUID();return await redis('SET',K('lock:'+id),token,'NX','EX',90)==='OK'?token:null}
async function unlock(id,token){await redis('EVAL',"if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",1,K('lock:'+id),token)}
async function finish(row,decision,token){const updated={...row,...decision,decidedAt:new Date().toISOString()};const ok=await redis('EVAL',"if redis.call('GET',KEYS[1])~=ARGV[1] then return 0 end; redis.call('SET',KEYS[2],ARGV[2]); redis.call('ZREM',KEYS[3],ARGV[3]); redis.call('ZADD',KEYS[4],ARGV[4],ARGV[3]); redis.call('DEL',KEYS[1]); return 1",4,K('lock:'+row.id),K('row:'+row.id),K('pending'),K('history'),token,JSON.stringify(updated),row.id,Date.now());if(!ok)throw Error('Блокировка истекла. Повторите действие.');return updated}
const sessionHash=t=>crypto.createHash('sha256').update(t).digest('hex');
function secretOk(password){const secret=process.env.ADMIN_PASSWORD||'';if(secret.length<16||typeof password!=='string'||password.length>256)return false;return crypto.timingSafeEqual(Buffer.from(sessionHash(password),'hex'),Buffer.from(sessionHash(secret),'hex'))}
function cookie(req){return (req.headers.cookie||'').split(';').map(x=>x.trim()).find(x=>x.startsWith('smi_admin='))?.slice(10)||''}
async function authenticated(req){const token=cookie(req);return /^[a-f0-9]{64}$/.test(token)&&!!await redis('GET',K('session:'+sessionHash(token)))}
async function login(res){const token=crypto.randomBytes(32).toString('hex');await redis('SET',K('session:'+sessionHash(token)),'1','EX',28800);res.setHeader('Set-Cookie','smi_admin='+token+'; Path=/api/admin; HttpOnly; Secure; SameSite=Strict; Max-Age=28800')}
async function logout(req,res){const t=cookie(req);if(/^[a-f0-9]{64}$/.test(t))await redis('DEL',K('session:'+sessionHash(t)));res.setHeader('Set-Cookie','smi_admin=; Path=/api/admin; HttpOnly; Secure; SameSite=Strict; Max-Age=0')}
let ingestCache=null,ingestFlight=null,ingestEpoch=0;
function invalidateIngestCache(){ingestEpoch++;ingestCache=null;ingestFlight=null}
// Redis is authoritative after the first successful migration; GitHub is a seed only.
const catalogDoc=K('catalog:v2:document'),catalogRev=K('catalog:v2:revision');
function recordedAddedAt(db,key,entry){
 if(typeof entry.addedAt==='string'&&Number.isFinite(Date.parse(entry.addedAt)))return entry.addedAt;
 const history=Array.isArray(db.history?.[key])?db.history[key]:[];
 let date=null;
 for(const event of history){
  if(event?.action==='restore'){date=null;continue}
  if(!date&&['approve','edit'].includes(event?.action)&&Number.isFinite(Date.parse(event.at)))date=event.at;
 }
 return date;
}
async function catalogSnapshot(){
 let pair=await redis('MGET',catalogDoc,catalogRev);
 if(!Array.isArray(pair)||pair.length!==2)throw upstreamError('redis','invalid_response');
 if(pair[0]===null&&pair[1]===null){
  const seed=await githubRequest('GET'),db=decodeCommunity(seed);
  for(const [key,entry] of Object.entries(db.items)){
   if(!keyOk(key)||!entry||typeof entry!=='object'||Array.isArray(entry))throw upstreamError('github','invalid_catalog');
   const added=recordedAddedAt(db,key,entry);
   if(added)entry.addedAt=added;
  }
  // Atomically seed once; concurrent requests must not overwrite the winning copy.
  await redis('EVAL',"if redis.call('EXISTS',KEYS[1],KEYS[2])==0 then redis.call('MSET',KEYS[1],ARGV[1],KEYS[2],ARGV[2]); return 1 end; return 0",2,catalogDoc,catalogRev,JSON.stringify(db),crypto.randomUUID());
  pair=await redis('MGET',catalogDoc,catalogRev);
 }
 if(!Array.isArray(pair)||typeof pair[0]!=='string'||typeof pair[1]!=='string'||!pair[1])throw upstreamError('redis','invalid_catalog');
 return {status:200,ok:true,data:{sha:pair[1],content:Buffer.from(pair[0]).toString('base64')}};
}
async function catalogStorage(method,body){
 if(method==='GET')return catalogSnapshot();
 invalidateIngestCache();
 try{
  const document=Buffer.from(body.content,'base64').toString('utf8');
  const ok=await redis('EVAL',"if redis.call('GET',KEYS[2])~=ARGV[1] or redis.call('EXISTS',KEYS[1])~=1 then return 0 end; redis.call('MSET',KEYS[1],ARGV[2],KEYS[2],ARGV[3]); return 1",2,catalogDoc,catalogRev,body.sha,document,crypto.randomUUID());
  return {ok:Number(ok)===1,status:Number(ok)===1?200:409};
 }finally{invalidateIngestCache()}
}
async function publicCatalog(){
 const db=await community(),items=Object.create(null);
 for(const [key,entry] of Object.entries(db.items)){
  if(!keyOk(key)||!entry||typeof entry!=='object'||Array.isArray(entry))continue;
  const row={};
  for(const field of ['name','price','rarity','collection','category','subcategory','description','hidden','updatedAt','addedAt'])if(Object.hasOwn(entry,field))row[field]=entry[field];
  items[key]=row;
 }
 return {items,hiddenCases:caseHiddenIds(db)};
}
async function githubRequest(method,body){
 if(method!=='GET')throw Error('GitHub используется только для первоначального импорта');
 if(!process.env.GITHUB_CONTENTS_TOKEN)throw Error('GITHUB_CONTENTS_TOKEN не настроен');
 const root='https://api.github.com/repos/nanariikirgb/smi';
 const headers={Authorization:'Bearer '+process.env.GITHUB_CONTENTS_TOKEN,Accept:method==='GET'?'application/vnd.github.object+json':'application/vnd.github+json','X-GitHub-Api-Version':'2022-11-28','Content-Type':'application/json','User-Agent':'smi-moderation'};
 const r=await fetch(root+'/contents/data/community-items.json'+(method==='GET'?'?ref=main':''),{method,headers,...(body?{body:JSON.stringify(body)}:{}),signal:upstreamSignal()});
 const d=await r.json();
 // Contents metadata omits the content for files larger than 1 MiB.
 // Read the immutable blob by its SHA so the content and update SHA always match.
 if(method==='GET'&&r.ok&&(d.encoding==='none'||!d.content)){
  if(!/^[a-f0-9]{40}$/.test(d.sha||''))throw upstreamError('github','invalid_catalog',r.status);
  const blob=await fetch(root+'/git/blobs/'+d.sha,{method:'GET',headers:{...headers,Accept:'application/vnd.github+json'},signal:upstreamSignal()});
  const data=await blob.json();
  if(!blob.ok)return {status:blob.status,data,ok:false};
  if(data.encoding!=='base64'||typeof data.content!=='string'||!data.content||data.sha!==d.sha)throw upstreamError('github','invalid_catalog',blob.status);
  d.content=data.content;d.encoding='base64';
 }
 return {status:r.status,data:d,ok:r.ok}
}
async function previouslyPublished(row){const get=await catalogStorage('GET');if(!get.ok)throw Error('Не удалось проверить каталог: '+get.status);const old=JSON.parse(Buffer.from(get.data.content,'base64').toString('utf8')).items?.[row.key];return old?.sourceId===row.id?old:null}
async function publish(row,fields,checkCatalog){
 for(let attempt=0;attempt<4;attempt++){
  const get=await catalogStorage('GET');if(!get.ok)throw Error('Не удалось прочитать каталог: '+get.status);
  const db=JSON.parse(Buffer.from(get.data.content,'base64').toString('utf8'));if(!db.items||typeof db.items!=='object'||Array.isArray(db.items))throw Error('Неверный формат базы');
  const old=db.items[row.key];if(old?.sourceId===row.id)return old;
  const missing = checkCatalog?.(db);
  if(!missing && old?.name?.trim())throw Error('Для этой модели уже есть название. Отклоните дубликат.');
  const entry={...old,...(missing || {name:fields.name,price:fields.price,rarity:fields.rarity}),sourceId:row.id,...(!old?{addedAt:new Date().toISOString()}:{}),updatedAt:new Date().toISOString()};
  db.items[row.key]=entry;db.history=db.history||{};audit(db,row.key,old,entry,'approve',entry.updatedAt);
  const put=await catalogStorage('PUT',{message:'Data',branch:'main',sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return entry;if(![409,422].includes(put.status))throw Error('Хранилище не сохранило название: '+put.status);
 }
 throw Error('База изменилась. Повторите одобрение.');
}

function decodeCommunity(get){
 if(!get.ok)throw Error('Не удалось прочитать каталог: '+get.status);
 const db=JSON.parse(Buffer.from(get.data.content,'base64').toString('utf8'));
 if(!db.items||typeof db.items!=='object'||Array.isArray(db.items))throw Error('Неверный формат базы');
 if(!db.history||typeof db.history!=='object'||Array.isArray(db.history))db.history={};
 return db;
}
async function community(){
 let get;
 try{get=await catalogStorage('GET')}catch(e){if(e?.service)throw e;throw upstreamError('redis',e?.name==='TimeoutError'||e?.name==='AbortError'?'timeout':'network')}
 if(!get.ok)throw upstreamError('github',upstreamReason(get.status,get.data?.message),get.status);
 try{return decodeCommunity(get)}catch{throw upstreamError('redis','invalid_catalog',get.status)}
}
// Cache only ingestion reads. Approval and editing always read the latest Redis revision.
async function communityForIngest(){
 if(ingestCache&&Date.now()<ingestCache.expires)return ingestCache.value;
 if(ingestFlight)return ingestFlight;
 const epoch=ingestEpoch;
 const flight=community().then(db=>{
  const value={items:db.items};
  if(epoch===ingestEpoch)ingestCache={value,expires:Date.now()+30000};
  return value;
 });
 ingestFlight=flight;
 try{return await flight}finally{if(ingestFlight===flight)ingestFlight=null}
}
async function publishGameBulk(rows, fieldsFor){
 for(let attempt=0;attempt<4;attempt++){
  const get=await catalogStorage('GET'),db=decodeCommunity(get),at=new Date().toISOString(),approved=[],seen=new Set();
  let changed=0;
  for(const row of rows){
   if(seen.has(row.key))continue;
   const before=db.items[row.key];
   if(before?.sourceId===row.id){approved.push({row,entry:before});seen.add(row.key);continue}
   const fields=fieldsFor(row,db);
   if(!fields||!Object.keys(fields).length)continue;
   const entry={...before,...fields,sourceId:row.id,...(!before?{addedAt:at}:{}),updatedAt:at};
   db.items[row.key]=entry;audit(db,row.key,before,entry,'approve',at);
   approved.push({row,entry});seen.add(row.key);changed++;
  }
  if(!changed)return {approved,changed};
  const put=await catalogStorage('PUT',{message:'Data',branch:'main',sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return {approved,changed};
  if(![409,422].includes(put.status))throw Error('Не удалось обновить каталог: '+put.status);
 }
 throw Object.assign(Error('Каталог изменился. Повторите одобрение.'),{status:409});
}
const own=(o,k)=>Object.prototype.hasOwnProperty.call(o,k);
function editorFields(input){
 if(!input||typeof input!=='object'||Array.isArray(input))throw Error('Неверные поля');
 const out={};
 for(const [k,v] of Object.entries(input)){
  if(k==='hidden'){if(typeof v!=='boolean')throw Error('Некорректная видимость');out[k]=v;continue}
  if(k==='price'){if(v!==null&&(!Number.isSafeInteger(v)||v<0||v>1000000000000))throw Error('Некорректная цена');out[k]=v;continue}
  const limits={name:100,rarity:50,category:80,subcategory:80,description:800};const max=own(limits,k)?limits[k]:0;
  if(!max||typeof v!=='string')throw Error('Неизвестное или некорректное поле: '+k);
  const val=clean(v);if(val.length>max||(k==='name'&&val.length===1))throw Error('Некорректная длина поля: '+k);
  out[k]=val;
 }
 return out;
}
const caseIds=new Set(require('../data/cases.json').filter(c=>c&&typeof c.id==='string'&&Array.isArray(c.rewards)&&c.rewards.length).map(c=>c.id));
function caseHiddenIds(db){return Array.isArray(db.hiddenCases)?[...new Set(db.hiddenCases.filter(id=>caseIds.has(id)))]:[]}
async function changeCaseVisibility(id,hidden){
 if(!caseIds.has(id)||typeof hidden!=='boolean')throw Object.assign(Error('Некорректный кейс'),{status:400});
 for(let i=0;i<4;i++){
  const get=await catalogStorage('GET'),db=decodeCommunity(get),ids=new Set(caseHiddenIds(db));
  if(hidden)ids.add(id);else ids.delete(id);db.hiddenCases=[...ids].sort();
  const put=await catalogStorage('PUT',{sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return db.hiddenCases;
 }
 throw Object.assign(Error('База изменилась. Повторите сохранение.'),{status:409});
}
function audit(db,key,before,after,action,at){
 db.history=db.history||{};
 const list=Array.isArray(db.history[key])?db.history[key]:[];
 list.push({at,action,before,after});
 db.history[key]=list.slice(-10);
}
function compactHistory(db){
 const history={};
 for(const [key,rows] of Object.entries(db.history||{})){
  if(!keyOk(key)||!Array.isArray(rows))continue;
  const compact=rows.filter(row=>row&&typeof row.at==='string'&&['approve','edit','restore','undo'].includes(row.action)).slice(-10).map(({at,action,before,after},i,a)=>i>=a.length-3&&before!==undefined&&after!==undefined?{at,action,before,after}:{at,action});
  if(compact.length)history[key]=compact;
 }
 db.history=history;
 return JSON.stringify(db)+'\n';
}
async function editCatalog(request){
 if(!Array.isArray(request.changes)||!request.changes.length||request.changes.length>50)throw Error('Выберите от 1 до 50 предметов');
 const seen=new Set();
 const changes=request.changes.map(c=>{
  if(!c||!keyOk(c.key)||seen.has(c.key)||!(c.expected===null||typeof c.expected==='string'))throw Error('Некорректная запись');seen.add(c.key);
  if(c.undo===true){if(typeof c.eventAt!=='string')throw Object.assign(Error('Неверная запись истории'),{status:400});return {key:c.key,expected:c.expected,undo:true,eventAt:c.eventAt}}
  if(c.restore===true)return {key:c.key,expected:c.expected,restore:true};
  const fields=editorFields(c.fields);if(!Object.keys(fields).length)throw Error('Нет изменений');
  return {key:c.key,expected:c.expected,fields};
 });
 for(let i=0;i<4;i++){
  const get=await catalogStorage('GET'),db=decodeCommunity(get),at=new Date().toISOString(),updated={},details={};
  for(const c of changes){
   const before=db.items[c.key]||null;
   if((before?.updatedAt||null)!==c.expected)throw Object.assign(Error('Предмет '+c.key+' уже изменён. Обновите каталог и повторите.'),{status:409});
   if(c.undo){const last=db.history[c.key]?.at(-1);if(!last||last.at!==c.eventAt||last.action==='undo'||last.before===undefined||last.after===undefined||JSON.stringify(last.after)!==JSON.stringify(before))throw Object.assign(Error('Последнее изменение больше нельзя отменить. Обновите историю.'),{status:409});const after=last.before===null?null:{...last.before,updatedAt:at};if(after===null)delete db.items[c.key];else db.items[c.key]=after;audit(db,c.key,before,after,'undo',at);details[c.key]=[{at,action:'undo',before,after}];updated[c.key]=after;continue}
   if(c.restore){if(before){delete db.items[c.key];audit(db,c.key,before,null,'restore',at);details[c.key]=[{at,action:'restore',before,after:null}]}updated[c.key]=null;continue}
   const after={...before,...c.fields,...(!before?{addedAt:at}:{}),updatedAt:at};
   db.items[c.key]=after;audit(db,c.key,before,after,'edit',at);details[c.key]=[{at,action:'edit',before,after}];updated[c.key]=after;
  }
  const put=await catalogStorage('PUT',{message:'Data',branch:'main',sha:get.data.sha,content:Buffer.from(compactHistory(db)).toString('base64')});
  if(put.ok)return {updated,history:details};
  if(![409,422].includes(put.status))throw Error('Хранилище не сохранило изменения: '+put.status);
 }
 throw Object.assign(Error('База изменилась. Повторите сохранение.'),{status:409});
}

module.exports={withDeadline,K,redis,parse,clean,keyOk,idOk,configured,limit,ip,submit,duplicateSubmission,resolveId,row,list,lock,unlock,finish,secretOk,authenticated,login,logout,publish,previouslyPublished,community,communityForIngest,publishGameBulk,editCatalog,publicCatalog,caseHiddenIds,changeCaseVisibility};