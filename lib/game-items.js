const crypto = require('node:crypto');
const m = require('./moderation');
const {hasModel} = require('./game-models');
const {withInspector}=require('./inspector-data');
const custom=withInspector('data/custom-items.json',require('../data/custom-items.json'));
const extra=withInspector('data/catalog-extra.json',require('../data/catalog-extra.json'));

const prefix = 'smi:game-items:v1:';
const rowsKey = prefix + 'rows';
const pendingKey = prefix + 'pending';
const historyKey = prefix + 'history';
const rarities = new Set(['', 'Event', 'Rare', 'Premium', 'Uncommon', 'Epic', 'RPMPass', 'Common', 'Legendary', 'Season', 'Secret', 'Limited', 'Ultra', 'Collab', 'Collection']);
const baseNames = new Set();
function plain(value) {
  return typeof value === 'string' ? value.replace(/[§&][0-9a-fk-orx]/gi, '').replace(/^\s*❙\s*/, '').trim() : '';
}
for (const row of custom.items) {
  if (plain(row.name)) baseNames.add(row.material.toLowerCase() + ':' + row.customModelData);
}
for (const row of extra['vehicle-stats']) {
  if (plain(row.name)) baseNames.add(row.item.replace(/^minecraft:/, '').toLowerCase() + ':' + row.cmd);
}
for (const [key, rewards] of Object.entries(extra.rewards)) {
  if (rewards.length === 1 && plain(rewards[0].name)) baseNames.add(key);
}

// Catalog fields can originate in the resource-pack metadata as well as in community edits.
const sourceValues = new Map();
const {field}=require('../js/inspector-data');
const baseRarity = new Set();
const basePrice = new Set();
const baseCollection = new Set();
const collectionIds = new Set(['japan','cyber','xmas','ahal','bhal','chal','nhal','valet','vesna','alter','bomj']);
const sourceNames = new Map();
function indexMetadata(key, row, lines) {
  lines = Array.isArray(lines) ? lines : typeof lines === 'string' ? lines.split('\n') : [];
  const values=sourceValues.get(key)||{};
  for(const k of ['name','price','rarity','collection'])if(row[k]!=null&&row[k]!==''&&!Object.hasOwn(values,k))values[k]=row[k];
  for(const line of lines){const f=field(line);if(f&&!Object.hasOwn(values,f[0]))values[f[0]]=f[1];const c=plain(line).match(/^Коллекция\s*:\s*(.+)$/i);if(c&&!values.collection)values.collection=c[1];}
  sourceValues.set(key,values);
  if (!sourceNames.has(key) && plain(row.name)) sourceNames.set(key, plain(row.name));
  if (row.rarity || lines.some(line => { const label = plain(line); return label.startsWith('[') && label.endsWith(']') && rarities.has(label.slice(1,-1)) && label.length>2; })) baseRarity.add(key);
  if (row.price != null || lines.some(line => /^(стандартная )?цена\s*:/i.test(plain(line)))) basePrice.add(key);
  if (collectionIds.has(String(row.id).replace(/\d+$/, '').toLowerCase()) ||
      lines.some(line => /коллекция\s*[:—-]?\s*.+/i.test(plain(line)))) baseCollection.add(key);
}
for (const row of custom.items) indexMetadata(row.material.toLowerCase()+':'+row.customModelData, row, row.lore || []);
for (const row of extra['vehicle-stats']) indexMetadata(row.item.replace(/^minecraft:/,'')+':'+row.cmd, row, row.description || []);
for (const [key, rewards] of Object.entries(extra.rewards)) {
  if (rewards.length === 1) indexMetadata(key, rewards[0], rewards[0].lore || []);
  else for (const row of rewards) if (collectionIds.has(String(row.id).replace(/\d+$/, '').toLowerCase())) baseCollection.add(key);
}

function missingFields(row, db) {
  const old=db.items[row.key]||{}, base=sourceValues.get(row.key)||{}, fields={};
  const normalize=v=>plain(String(v??'')).normalize('NFC').replace(/\p{Co}/gu,'').trim().toLowerCase();
  const proposed={name:row.name,price:row.suggestedPrice,rarity:row.suggestedRarity,collection:row.collection};
  if(!alreadyNamed(row.key,db)&&!row.name)return fields;
  for(const [key,value] of Object.entries(proposed)){
    if(value==null||value==='')continue;
    const current=Object.hasOwn(old,key)?old[key]:base[key];
    if(key==='collection'&&current==null&&baseCollection.has(row.key))continue;
    if(normalize(value)!==normalize(current))fields[key]=value;
  }
  return fields;
}

// index.html gives an explicit community name, including an empty one, precedence.
function alreadyNamed(key, community) {
  const entry = community.items[key];
  return typeof entry?.name === 'string' ? Boolean(plain(entry.name)) : baseNames.has(key);
}
function problem(status, message) {
  return Object.assign(new Error(message), {status});
}
function objectWithOnly(value, fields) {
  return value && typeof value === 'object' && !Array.isArray(value)
    && Object.keys(value).every(key => fields.includes(key));
}
function priceOk(price) {
  return price === null || (Number.isSafeInteger(price) && price >= 0 && price <= 1e12);
}
function safeName(name) {
  return typeof name === 'string' && name.length >= 2 && name.length <= 100 && name === name.trim()
    && !/[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069§@]/u.test(name)
    && !/(?:https?:\/\/|www\.|discord\.gg\/|t\.me\/|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|\d{7,}|(?:владелец|владелица|игрок|ник|owner|player)\s*[:=])/iu.test(name);
}
function validateBatch(body) {
  if (!objectWithOnly(body, ['items']) || !Array.isArray(body.items) || body.items.length < 1 || body.items.length > 32) {
    throw problem(400, 'Требуется пакет от 1 до 32 предметов');
  }
  return body.items.map(item => {
    if (!objectWithOnly(item, ['material', 'customModelData', 'name', 'price', 'rarity', 'collection'])) {
      throw problem(400, 'Недопустимые поля предмета');
    }
    const {material, customModelData, price = null, rarity = '', collection = ''} = item;
    const name=typeof item.name==='string'?item.name.replace(/\p{Co}/gu,'').trim():item.name;
    if (typeof material !== 'string' || !/^[a-z0-9_]{1,64}$/.test(material)
      || !Number.isInteger(customModelData) || customModelData < 0 || customModelData > 2147483647
      || !(safeName(name) || (name === '' && (price !== null || collection || rarity)))
      || typeof collection !== 'string' || (collection && (!/^[\p{L}\p{M}\p{N} ☠&'’_-]{1,64}$/u.test(collection) || collection.trim() !== collection || /\d{7,}/.test(collection))) || !priceOk(price) || !rarities.has(rarity)) {
      throw problem(400, 'Некорректный предмет или поля Lore');
    }
    return {key: material + ':' + customModelData, material, customModelData, name, suggestedPrice: price, suggestedRarity: rarity==='Premium'?'Rare':rarity, collection};
  });
}

// Bound the queue and preserve an entire batch if capacity is exhausted.
const enqueue = `
  local added = 0
  for i = 2, #ARGV, 2 do
    if redis.call('HEXISTS', KEYS[1], ARGV[i]) == 0 then added = added + 1 end
  end
  if redis.call('ZCARD', KEYS[2]) + added > 2000 then return -1 end
  for i = 2, #ARGV, 2 do
    if redis.call('HSETNX', KEYS[1], ARGV[i], ARGV[i+1]) == 1 then
      redis.call('ZADD', KEYS[2], ARGV[1], ARGV[i])
    end
  end
  return added
`;
async function ingest(items) {
  const unique = new Map();
  let skipped = 0;
  for (const item of items) {
    if (!hasModel(item.key)) { skipped++; continue; }
    const identityParts = [item.key, item.name.normalize('NFC').toLowerCase(), item.suggestedPrice, item.suggestedRarity];
    if (item.collection) identityParts.push(item.collection);
    const identity = JSON.stringify(identityParts);
    const id = 'game-' + crypto.createHash('sha256').update(identity).digest('hex');
    unique.set(id, {...item, id});
  }
  const rows = [...unique.values()];
  const db = rows.length ? await m.communityForIngest() : null;
  const candidates = rows.filter(row => !db.items[row.key]?.hidden && Object.keys(missingFields(row, db)).length)
    .map(row => ({...row, name: row.name || db.items[row.key]?.name || sourceNames.get(row.key)}));
  const now = new Date();
  const records = candidates.flatMap(row => [row.id, JSON.stringify({...row, status:'pending', createdAt:now.toISOString()})]);
  const queued = records.length ? Number(await m.redis('EVAL', enqueue, 2, rowsKey, pendingKey, now.getTime(), ...records)) : 0;
  if (queued < 0) throw problem(429, 'Очередь модерации заполнена. Повторите отправку позже.');
  return {ok:true, processed:items.length, published:0, queued, known:rows.length-candidates.length,
    skipped, duplicates:items.length-skipped-rows.length+candidates.length-queued};
}

const listPage = `
  local ids = redis.call('ZREVRANGE', KEYS[1], ARGV[1], ARGV[2])
  local rows = {}
  if #ids > 0 then rows = redis.call('HMGET', KEYS[2], unpack(ids)) end
  return {redis.call('ZCARD', KEYS[1]), rows}
`;
async function list(offset, mode, filter='') {
  const index = mode === 'history' ? historyKey : pendingKey;
  const filtered=await m.filteredPage(index,rowsKey,offset,filter,'hash');
  const [total, values] = filtered?[filtered[0],filtered[1].length?await m.redis('HMGET',rowsKey,...filtered[1]):[]]:await m.redis('EVAL', listPage, 2, index, rowsKey, offset, offset + 19);
  const rows = values.map(m.parse).filter(Boolean).map(row => ({...row, indexed: hasModel(row.key)}));
  return {rows, total: Number(total)};
}

const saveDecision = `
  if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
  redis.call('HSET', KEYS[2], ARGV[2], ARGV[3])
  redis.call('ZREM', KEYS[3], ARGV[2])
  redis.call('ZADD', KEYS[4], ARGV[4], ARGV[2])
  local excess = redis.call('ZCARD', KEYS[4]) - 5000
  if excess > 0 then
    local oldest = redis.call('ZRANGE', KEYS[4], 0, excess-1)
    for _, id in ipairs(oldest) do redis.call('HDEL', KEYS[2], id); redis.call('ZREM', KEYS[4], id) end
  end
  return 1
`;
async function decide(action, data) {
  if (!data || typeof data.id !== 'string' || !/^game-[a-f0-9]{64}$/.test(data.id)) throw problem(400, 'Неверный ID');
  const id = data.id;
  const token = await m.lock(id);
  if (!token) throw problem(409, 'Предмет уже обрабатывается');
  try {
    const row = m.parse(await m.redis('HGET', rowsKey, id));
    if (!row) throw problem(404, 'Предмет не найден');
    if (row.status !== 'pending') throw problem(409, 'Предмет уже рассмотрен');
    let published;
    if (action === 'game-approve') {
      const name = m.clean(data.name);
      const price = data.price ?? null;
      const rawRarity = m.clean(data.rarity);
      const rarity = rawRarity==='Premium'?'Rare':rawRarity;
      if (!safeName(name) || !priceOk(price) || rarity.length > 50) throw problem(400, 'Проверьте название, цену и редкость');
      published = await m.publish(row, {name, price, rarity}, db => {
        if (!hasModel(row.key)) throw problem(409, 'Модель пока отсутствует в каталоге ресурс-пака');
        if (db.items[row.key]?.hidden) throw problem(409, 'Модель скрыта в каталоге');
        const fields = missingFields({...row, name, suggestedPrice:price, suggestedRarity:rarity}, db);
        if (!Object.keys(fields).length) throw problem(409, 'Все поля этой модели уже заполнены');
        return fields;
      });
    } else {
      // A GitHub commit can succeed even if the subsequent Redis write was interrupted.
      published = await m.previouslyPublished(row);
    }
    const decision = published
      ? {status: 'approved', approvedName: published.name || sourceNames.get(row.key), price: published.price, rarity: published.rarity, approvedCollection: published.collection || ''}
      : {status: 'rejected', reason: m.clean(data.reason).slice(0, 400)};
    const now = new Date();
    const updated = {...row, ...decision, decidedAt: now.toISOString()};
    const saved = await m.redis('EVAL', saveDecision, 4, m.K('lock:' + id), rowsKey, pendingKey, historyKey,
      token, id, JSON.stringify(updated), now.getTime());
    if (!Number(saved)) throw problem(409, 'Блокировка истекла. Повторите действие.');
    return {...updated, indexed: hasModel(row.key)};
  } finally {
    await m.unlock(id, token);
  }
}

const bulkClaim = `
 local ids=redis.call('ZRANGE',KEYS[2],0,1999)
 local rows={}
 for _,id in ipairs(ids) do
  local raw=redis.call('HGET',KEYS[1],id)
  if raw and cjson.decode(raw).status=='pending' then
   if redis.call('SET',ARGV[1]..id,ARGV[2],'NX','EX',120) then table.insert(rows,raw) end
  end
 end
 return {#ids,rows}
`;
const bulkFinish = `
 local done=0
 for i=4,#ARGV,2 do
  local id=ARGV[i]
  if redis.call('GET',ARGV[1]..id)==ARGV[2] then
   local old=redis.call('HGET',KEYS[1],id)
   if old and cjson.decode(old).status=='pending' then
    redis.call('HSET',KEYS[1],id,ARGV[i+1]);redis.call('ZREM',KEYS[2],id)
    redis.call('ZADD',KEYS[3],ARGV[3],id);done=done+1
   end
  end
 end
 local excess=redis.call('ZCARD',KEYS[3])-5000
 if excess>0 then
  for _,id in ipairs(redis.call('ZRANGE',KEYS[3],0,excess-1)) do redis.call('HDEL',KEYS[1],id);redis.call('ZREM',KEYS[3],id) end
 end
 return done
`;
const bulkRelease = `
 for i=3,#ARGV do
  local key=ARGV[1]..ARGV[i]
  if redis.call('GET',key)==ARGV[2] then redis.call('DEL',key) end
 end
 return 1
`;
async function approveAll(){
 const token=crypto.randomUUID(),lockPrefix=m.K('lock:');
 const [total,raw]=await m.redis('EVAL',bulkClaim,2,rowsKey,pendingKey,lockPrefix,token);
 const rows=raw.map(m.parse).filter(Boolean);
 try{
  if(!rows.length)return {approved:0,changed:0,skipped:Number(total),remaining:Number(await m.redis('ZCARD',pendingKey))};
  const result=await m.publishGameBulk(rows,(row,db)=>{
   if(!hasModel(row.key)||db.items[row.key]?.hidden||!safeName(row.name)||!priceOk(row.suggestedPrice??null)||!rarities.has(row.suggestedRarity||''))return null;
   if(row.collection&&(!/^[\p{L}\p{M}\p{N} ☠&'’_-]{1,64}$/u.test(row.collection)||/\d{7,}/.test(row.collection)))return null;
   return missingFields(row,db);
  });
  const now=new Date(),at=now.toISOString();
  const records=result.approved.flatMap(({row,entry})=>[row.id,JSON.stringify({...row,status:'approved',approvedName:entry.name||sourceNames.get(row.key)||row.name,price:entry.price,rarity:entry.rarity,approvedCollection:entry.collection||'',decidedAt:at})]);
  const approved=records.length?Number(await m.redis('EVAL',bulkFinish,3,rowsKey,pendingKey,historyKey,lockPrefix,token,now.getTime(),...records)):0;
  if(approved!==result.approved.length)throw problem(409,'Часть решений не сохранилась в истории. Повторите действие.');
  return {approved,changed:result.changed,skipped:Number(total)-approved,remaining:Number(await m.redis('ZCARD',pendingKey))};
 }finally{
  if(rows.length)try{await m.redis('EVAL',bulkRelease,0,lockPrefix,token,...rows.map(r=>r.id))}catch{}
 }
}
// Delete pending submissions only; never touch the catalogue or moderation history.
const deletePending = `
 local ids=redis.call('ZRANGE',KEYS[2],0,1999)
 local deleted=0
 for _,id in ipairs(ids) do
  if redis.call('EXISTS',ARGV[1]..id)==0 then
   local raw=redis.call('HGET',KEYS[1],id)
   if raw and cjson.decode(raw).status=='pending' then
    redis.call('HDEL',KEYS[1],id)
    redis.call('ZREM',KEYS[2],id)
    deleted=deleted+1
   elseif not raw then
    redis.call('ZREM',KEYS[2],id)
   end
  end
 end
 return {deleted,#ids-deleted,redis.call('ZCARD',KEYS[2])}
`;
async function deleteAll(){
 const [deleted,skipped,remaining]=await m.redis('EVAL',deletePending,2,rowsKey,pendingKey,m.K('lock:'));
 return {deleted:Number(deleted),skipped:Number(skipped),remaining:Number(remaining)};
}
module.exports = {validateBatch, ingest, list, decide, approveAll, deleteAll};
