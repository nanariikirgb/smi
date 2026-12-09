// Read-only evidence for reviewing previously merged Rare/Uncommon values.
const snapshot=require('../data/community-items.json');
const {withInspector}=require('./inspector-data');
const custom=withInspector('data/custom-items.json',require('../data/custom-items.json'));
const extra=withInspector('data/catalog-extra.json',require('../data/catalog-extra.json'));
function rarity(value){return String(value??'').replace(/[§&][0-9a-fk-orx]/gi,'').trim().replace(/^\[|\]$/g,'').trim().toLowerCase()}
const isRare=value=>['rare','premium'].includes(rarity(value));
function sourceIndex(){
 const result=new Map();
 const add=(key,row,lines)=>{const tags=[row.rarity,...(Array.isArray(lines)?lines:[]) .filter(line=>/^\s*\[[^\]]+\]\s*$/.test(String(line).replace(/[§&][0-9a-fk-orx]/gi,'')))].map(rarity).filter(Boolean);if(tags.length)result.set(key,new Set([...(result.get(key)||[]),...tags]))};
 for(const row of custom.items||[])add(row.material.toLowerCase()+':'+row.customModelData,row,row.lore);
 for(const row of extra['vehicle-stats']||[])add(row.item.replace(/^minecraft:/,'').toLowerCase()+':'+row.cmd,row,row.description);
 for(const [key,rows] of Object.entries(extra.rewards||{}))if(rows.length===1)add(key,rows[0],rows[0].lore);
 return result;
}
function candidates(db,old=snapshot,source=sourceIndex()){
 const result=[];
 for(const [key,row] of Object.entries(db.items||{})){
  if(rarity(row.rarity)!=='uncommon')continue;
  const evidence=[],tags=source.get(key),events=Array.isArray(db.history?.[key])?db.history[key]:[];
  if(isRare(old.items?.[key]?.rarity))evidence.push('Резервная копия: '+old.items[key].rarity);
  if(tags?.size&&[...tags].every(isRare))evidence.push('Исходные данные: '+[...tags].join(' / '));
  const transition=events.slice().reverse().find(e=>e.before&&e.after&&rarity(e.before.rarity)!==rarity(e.after.rarity));
  if(transition&&isRare(transition.before.rarity)&&rarity(transition.after.rarity)==='uncommon')evidence.push('История: '+transition.before.rarity+' → Uncommon');
  if(evidence.length)result.push({key,name:row.name||old.items?.[key]?.name||key,expected:row.updatedAt||null,evidence,conflict:!!tags&&[...tags].some(v=>!isRare(v))});
 }
 return result.sort((a,b)=>a.name.localeCompare(b.name,'ru'));
}
module.exports={candidates};
