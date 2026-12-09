// RPM Item Inspector data import. Pure merge shared by browser and backend.
const InspectorData=(()=>{
 const array=v=>Array.isArray(v)?v:[];
 const plain=v=>String(v??'').replace(/(?:§|&)[0-9a-fk-orx]/gi,'').replace(/^\s*❙\s*/,'').trim();
 const key=(mat,cmd)=>typeof mat==='string'&&/^[a-z0-9_]+$/.test(mat.replace(/^minecraft:/i,'').toLowerCase())&&Number.isSafeInteger(cmd)&&cmd>=0?mat.replace(/^minecraft:/i,'').toLowerCase()+':'+cmd:'';
 const itemKey=r=>key(r?.material,r?.customModelData);
 const rewardKey=r=>key(r?.item,r?.cmd);
 const aliases={basic:'common',premium:'rare',luxury:'legendary',ultimate:'ultra'};
 const valid=new Set(['common','uncommon','rare','epic','legendary','ultra','secret','limited','event','season','rpmpass','collab','collection']);
 const rarity=v=>{const x=plain(v).replace(/^\[|\]$/g,'').trim().toLowerCase();return aliases[x]||x};
 function field(line){
  const s=plain(line),tag=s.match(/^\[([^\]]+)\]$/),price=s.match(/^(?:(?:стандартная|гос\.?|государственная)\s+)?цена\s*:\s*([\d.,\s]+)\s*\$\s*$/i);
  if(tag&&valid.has(rarity(tag[1])))return ['rarity',rarity(tag[1]),line];
  if(price){const n=Number(price[1].replace(/\D/g,''));if(Number.isSafeInteger(n))return ['price',n,'Стандартная цена: '+n.toLocaleString('de-DE')+'$']}
  return null;
 }
 function normalizeLore(lines){return array(lines).filter(v=>typeof v==='string').map(v=>field(v)?.[2]??v)}
 function mergeRows(old,next,k){const map=new Map();for(const r of array(next)){const id=k(r);if(id)map.set(id,r)}for(const r of array(old)){const id=k(r);if(id&&!map.has(id))map.set(id,r)}return [...map.values()]}
 function consensus(rows){
  // Case tier is not item rarity. Only actual item Lore may supply price/rarity.
  const names=new Set(rows.map(r=>plain(r.name)).filter(Boolean));
  if(names.size!==1)return null;
  const name=[...names][0];if(!name||/^[\d.,\s]+\$?$/.test(name))return null;
  const chosen=rows.filter(r=>plain(r.name)===name),first=chosen[0];
  const fields=new Map();
  for(const row of chosen)for(const line of array(row.lore)){const f=field(line);if(!f)continue;let values=fields.get(f[0]);if(!values)fields.set(f[0],values=new Map());values.set(f[1],f[2])}
  const lines=[...fields.values()].filter(v=>v.size===1).map(v=>[...v.values()][0]);
  const common=array(first.lore).filter(l=>plain(l)&&!field(l)&&chosen.every(r=>array(r.lore).some(x=>plain(x)===plain(l))));
  return {name:first.name||name,lore:[...common,...lines],id:chosen.find(r=>typeof r.customItemsId==='string'&&r.customItemsId)?.customItemsId||null};
 }
 const caseMaps=new WeakMap();
 function caseMap(pack){if(caseMaps.has(pack))return caseMaps.get(pack);const map=new Map();for(const c of array(pack?.crates))for(const row of array(c.rewards)){const k=rewardKey(row);if(!k)continue;if(!map.has(k))map.set(k,[]);map.get(k).push(row)}caseMaps.set(pack,map);return map}
 function fillLore(base,added,preferNew=false){
  const primary=normalizeLore(base),secondary=normalizeLore(added),fields=new Set(primary.map(field).filter(Boolean).map(f=>f[0]));
  const replacement=new Map(secondary.map(field).filter(Boolean).map(f=>[f[0],f[2]]));
  const out=preferNew?primary.filter(l=>!replacement.has(field(l)?.[0])):primary.slice();
  const seen=new Set(out.map(plain));
  for(const line of secondary){const f=field(line);if(f&&!preferNew&&fields.has(f[0]))continue;if(!plain(line)||seen.has(plain(line)))continue;out.push(line);seen.add(plain(line));if(f)fields.add(f[0])}
  return out;
 }
 function mergeCustom(base,pack){
  const fresh=array(pack?.custom?.items).filter(itemKey),old=array(base?.items),freshKeys=new Set(fresh.map(itemKey));
  const rows=mergeRows(old,fresh,r=>itemKey(r)?itemKey(r)+'|'+String(r.id??''):'');
  const primary=new Map();for(let i=0;i<rows.length;i++){const k=itemKey(rows[i]);if(!primary.has(k))primary.set(k,i)}
  for(const [k,group] of caseMap(pack)){
   const data=consensus(group);if(!data)continue;
   const i=primary.get(k),existing=rows[i];
   if(existing){
    const same=plain(existing.name)===plain(data.name),freshDirect=freshKeys.has(k);
    // New direct inspector records win. Case-only records can update older base metadata
    // only when the case evidence is unambiguous and the model name is consistent.
    if(!same&&plain(existing.name))continue;
    const next={...existing,name:plain(existing.name)?existing.name:data.name,lore:fillLore(existing.lore,data.lore,!freshDirect)};
    rows[i]=next;
   }else{
    const [mat,cmd]=k.split(':');
    const row={id:data.id||'inspector_case_'+mat+'_'+cmd,material:mat.toUpperCase(),customModelData:Number(cmd),name:data.name,lore:normalizeLore(data.lore)};
    primary.set(k,rows.length);rows.push(row);
   }
  }
  return {...base,items:rows};
 }
 function mergeExtra(base,pack){
  const out={...base},extra=pack?.extra||{};
  for(const name of ['vehicle-stats','bag-capacities','furniture-groups'])out[name]=mergeRows(base?.[name],extra[name],rewardKey);
  out['season-symbols']={...base?.['season-symbols'],...extra['season-symbols']};
  const rewards={...base?.rewards};
  for(const [k,group] of caseMap(pack)){
   const map=new Map();
   const add=r=>{const name=plain(r.name);if(!name)return;const id=String(r.id??'');const identity=name+'\0'+id,prev=map.get(identity);map.set(identity,prev?{...prev,lore:fillLore(prev.lore,r.lore)}:r)};
   for(const row of group)add({name:row.name,id:row.customItemsId||null,lore:normalizeLore(row.lore)});
   for(const row of array(rewards[k]))add(row);
   rewards[k]=[...map.values()];
  }
  out.rewards=rewards;return out;
 }
 function mergeCases(base,pack){
  const oldById=new Map(array(base).map(c=>[c.id,c]));
  const rows=array(pack?.crates).filter(c=>typeof c?.id==='string'&&Array.isArray(c.rewards)).map(c=>{
   const old=oldById.get(c.id),icon=c.icon||{};
   return {id:c.id,name:old?.name||plain(icon.name).replace(/_/g,' ')||c.id,icon:{item:icon.item,cmd:icon.cmd},rewards:c.rewards.filter(r=>r&&typeof r.item==='string').map(r=>({item:r.item,cmd:r.cmd,name:plain(r.name),id:r.customItemsId||null,count:r.count??1,lore:normalizeLore(r.lore),rewardTier:typeof r.rarity==='string'?r.rarity:''}))}
  });
  return mergeRows(base,rows,c=>c?.id);
 }
 function merge(path,base,pack){
  if(pack?.schema!==1||!pack?.source?.name)return base;
  switch(path){
   case 'data/custom-items.json':return mergeCustom(base,pack);
   case 'data/catalog-extra.json':return mergeExtra(base,pack);
   case 'data/cases.json':return mergeCases(base,pack);
   case 'data/vehicle-assemblies.json':return mergeRows(base,pack.assemblies,rewardKey);
   default:return base;
  }
 }
 return {merge,field,consensus};
})();
if(typeof module==='object'&&module.exports)module.exports=InspectorData;
