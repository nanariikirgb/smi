const m=require('../lib/moderation');
const discord=require('../lib/discord');
const gameItems=require('../lib/game-items');
const {merge,field}=require('../js/inspector-data');
const pack=require('../data/inspector-import.json');
const baseCustom=require('../data/custom-items.json');
const baseExtra=require('../data/catalog-extra.json');
const fields=['name','price','rarity','collection'];
const plain=v=>String(v??'').replace(/[§&][0-9a-fk-orx]/gi,'').trim();
function sourceIndex(custom,extra){
 const map=new Map();
 const add=(key,row,lore)=>{
  const out=map.get(key)||{};
  const set=(k,v)=>{if(v!=null&&v!==''&&!Object.hasOwn(out,k))out[k]=v};
  set('name',plain(row.name));set('price',row.price);set('rarity',row.rarity);set('collection',row.collection);
  for(const line of lore||[]){const f=field(line);if(f)set(f[0],f[1]);const c=plain(line).match(/^Коллекция\s*:\s*(.+)$/i);if(c)set('collection',c[1]);}
  map.set(key,out);
 };
 for(const row of custom.items||[])add(row.material.toLowerCase().replace(/^minecraft:/,'')+':'+row.customModelData,row,row.lore);
 for(const row of extra['vehicle-stats']||[])add(row.item.toLowerCase().replace(/^minecraft:/,'')+':'+row.cmd,row,row.description);
 for(const [key,rows] of Object.entries(extra.rewards||{}))if(rows.length===1)add(key,rows[0],rows[0].lore);
 return map;
}
const resourceIndex=sourceIndex(baseCustom,baseExtra);
const inspectorIndex=sourceIndex(merge('data/custom-items.json',{items:[]},pack),merge('data/catalog-extra.json',{},pack));
const mergedIndex=sourceIndex(merge('data/custom-items.json',baseCustom,pack),merge('data/catalog-extra.json',baseExtra,pack));
function currentFields(key,entry){
 const values={},sources={},base=resourceIndex.get(key)||{},inspector=inspectorIndex.get(key)||{},merged=mergedIndex.get(key)||{};
 for(const k of fields){
  if(entry&&Object.hasOwn(entry,k)){values[k]=entry[k];sources[k]='manual';}
  else if(Object.hasOwn(merged,k)){values[k]=merged[k];sources[k]=Object.hasOwn(inspector,k)&&String(inspector[k]).toLowerCase()===String(merged[k]).toLowerCase()?'inspector':Object.hasOwn(base,k)&&String(base[k]).toLowerCase()===String(merged[k]).toLowerCase()?'resource':'inspector';}
 }
 return {values,sources};
}
async function withCurrent(result){
 const db=await m.community();
 const rows=result.rows||[result.row];
 for(const row of rows){if(!row)continue;const current=currentFields(row.key,db.items[row.key]);row.currentCatalog=current.values;row.currentSources=current.sources}
 return result
}
module.exports=async function(req,res){
 res.setHeader('Cache-Control','no-store, private');res.setHeader('X-Content-Type-Options','nosniff');
 const fail=(s,error)=>res.status(s).json({error});
 const action=String(req.query?.action||'');
 try{
  if(!m.configured()||!(process.env.ADMIN_PASSWORD||'').length)return fail(503,'Админ-панель ещё не настроена');
  if(req.method==='POST'&&req.headers.origin!==(process.env.ADMIN_ORIGIN||'https://smi-pearl.vercel.app'))return fail(403,'Недопустимый источник');
  if(req.method==='POST'&&!String(req.headers['content-type']||'').startsWith('application/json'))return fail(415,'Требуется JSON');
  let data=req.body||{};if(typeof data==='string'){try{data=JSON.parse(data)}catch{return fail(400,'Некорректный JSON')}}
  if(req.method==='POST'&&(!data||typeof data!=='object'||Array.isArray(data)))return fail(400,'Некорректный JSON');
  if(action==='login'&&req.method==='POST'){
   if(!await m.limit('login:'+m.ip(req),5,600))return fail(429,'Слишком много попыток. Повторите через 10 минут.');
   if(!m.secretOk(data.password))return fail(401,'Неверный пароль');
   await m.login(res);return res.json({ok:true});
  }
  if(!await m.authenticated(req))return fail(401,'Войдите в админ-панель');
  if(req.method==='POST'&&action==='logout'){await m.logout(req,res);return res.json({ok:true})}
  if(req.method==='GET'&&action==='game-list'){
   const offset=Math.max(0,Math.floor(Number(req.query.offset)||0));
   if(!Number.isSafeInteger(offset))return fail(400,'Некорректная страница');
   return res.json(await withCurrent(await gameItems.list(offset,req.query.mode,String(req.query.missing||''))));
  }
  if(req.method==='POST'&&action==='game-delete-all'){
   if(!await m.limit('game-delete-all',3,60))return fail(429,'Повторите через минуту');
   const result=await gameItems.deleteAll();
   let notification={ok:true};
   if(result.deleted)try{notification=await discord.send(discord.gameDeleteLog(result),{log:true})}catch{notification={ok:false};console.warn('Bulk delete log delivery failed')}
   return res.json({ok:true,...result,logNotified:notification.ok});
  }
  if(req.method==='POST'&&action==='game-approve-all'){
   if(!await m.limit('game-approve-all',3,60))return fail(429,'Повторите через минуту');
   const result=await gameItems.approveAll();
   let notification={ok:true};
   if(result.approved)try{notification=await discord.send(discord.gameBulkLog(result),{log:true})}catch{notification={ok:false};console.warn('Bulk game log delivery failed')}
   return res.json({ok:true,...result,logNotified:notification.ok});
  }
  if(req.method==='POST'&&(action==='game-approve'||action==='game-reject')){
   const row=await gameItems.decide(action,data);
   let notification={ok:false};
   try{
    const files=await discord.editPreviews({updated:{[row.key]:true}},{[row.key]:row.approvedName||row.name});
    notification=await discord.send(discord.gameDecisionLog(row,files),{log:true,files});
   }catch{console.warn('Game item log delivery failed')}
   return res.json({ok:true,row,logNotified:notification.ok});
  }
  if(req.method==='GET'&&action==='session')return res.json({ok:true});
  if(req.method==='GET'&&action==='catalog'){const db=await m.community();return res.json({items:db.items,hiddenCases:m.caseHiddenIds(db),hiddenCategories:m.categoryHiddenNames(db)})}
  if(req.method==='POST'&&action==='category-visibility'){if(!await m.limit('category-visibility:'+m.ip(req),30,60))return fail(429,'Слишком много изменений');return res.json({ok:true,hiddenCategories:await m.changeCategoryVisibility(data.category,data.hidden)})}
  if(req.method==='POST'&&action==='case-visibility'){if(!await m.limit('case-visibility:'+m.ip(req),30,60))return fail(429,'Слишком много изменений');return res.json({ok:true,hiddenCases:await m.changeCaseVisibility(data.id,data.hidden)})}
  if(req.method==='GET'&&action==='rarity-repair-preview'){const db=await m.community();return res.json({rows:require('../lib/rarity-repair').candidates(db)})}
  if(req.method==='GET'&&action==='item-history'){const key=req.query.key;if(!m.keyOk(key))return fail(400,'Неверная модель');const db=await m.community();return res.json({history:db.history[key]||[],current:db.items[key]||null})}
  if(req.method==='POST'&&action==='edit-catalog'){
   if(Number(req.headers['content-length']||0)>100000)return fail(413,'Слишком большой запрос');
   if(!await m.limit('catalog-edit:'+m.ip(req),30,60))return fail(429,'Слишком много изменений');
   const result=await m.editCatalog(data);const names=Object.create(null);for(const key of Object.keys(result.updated||{})){const value=data.names?.[key];if(typeof value==='string')names[key]=m.clean(value).slice(0,100)}let notification={ok:false};try{const files=await discord.editPreviews(result,names);notification=await discord.send(discord.editLog(result,files,names),{log:true,files})}catch{console.warn('Catalog edit log delivery failed')}return res.json({ok:true,updated:result.updated,logNotified:notification.ok});
  }
  if(req.method==='GET'&&action==='submission'){const id=req.query.id;if(!m.idOk(id))return fail(400,'Неверный ID');const row=await m.row(id);return row?res.json(await withCurrent({row})):fail(404,'Заявка не найдена')}
  if(req.method==='GET'&&action==='list'){const offset=Math.min(100000,Math.max(0,Math.floor(Number(req.query.offset)||0)));return res.json(await withCurrent(await m.list(offset,req.query.mode==='history'?'history':'pending',String(req.query.missing||''))))}
  if(req.method==='GET'&&action==='preview'){
   const id=req.query.id;if(!m.idOk(id))return fail(400,'Неверный ID');
   const resolved=await m.resolveId(id);const p=await m.redis('GET',m.K('png:'+resolved));if(!p)return fail(404,'Изображение отсутствует');
   res.setHeader('Content-Type','image/png');return res.status(200).send(Buffer.from(p.slice(22),'base64'));
  }
  if(req.method==='POST'&&['approve','reject'].includes(action)){
   const requestId=String(data.id??'');if(!m.idOk(requestId))return fail(400,'Неверный ID');const id=await m.resolveId(requestId);
   const token=await m.lock(id);if(!token)return fail(409,'Заявка уже обрабатывается');
   try{
    const row=await m.row(id);if(!row)return fail(404,'Заявка не найдена');
    if(row.status!=='pending')return fail(409,'Заявка уже рассмотрена');
    let decision;
    if(action==='approve'){
     const name=m.clean(data.name),rarity=m.clean(data.rarity),price=data.price===null||data.price===''||data.price===undefined?null:Number(data.price);
     if(name.length<2||name.length>100||rarity.length>50||(price!==null&&(!Number.isSafeInteger(price)||price<0||price>1000000000000)))return fail(400,'Проверьте название, цену и редкость');
     const entry=await m.publish(row,{name,price,rarity});
     decision={status:'approved',approvedName:entry.name,price:entry.price,rarity:entry.rarity};
    }else {const entry=await m.previouslyPublished(row);decision=entry?{status:'approved',approvedName:entry.name,price:entry.price,rarity:entry.rarity}:{status:'rejected',reason:m.clean(data.reason).slice(0,400)}};
    const finished=await m.finish(row,decision,token);let png;try{const saved=await m.redis('GET',m.K('png:'+finished.id));if(typeof saved==='string'&&saved.startsWith('data:image/png;base64,'))png=Buffer.from(saved.slice(22),'base64')}catch{}const notification=await discord.send(discord.decisionLog(finished,!!png),{log:true,png});return res.json({ok:true,row:finished,logNotified:notification.ok});
   }finally{await m.unlock(id,token)}
  }
  return fail(405,'Неизвестное действие');
 }catch(e){const status=Number.isInteger(e?.status)&&e.status>=400&&e.status<=599?e.status:500;if(status>=500){console.error('Moderation error',{status,service:['redis','github'].includes(e?.service)?e.service:'internal'});return fail(status,'Ошибка сервера')}return fail(status,e.message||'Ошибка запроса')}
};