// V2-only UI; shared renderer, cache and authenticated APIs remain unchanged.
let v2HistoryOnly=false,v2Results=[],v2Shift=false,v2Anchor=null,v2SpinTimer=null,v2TableBusy=false;
const v2Read=(key,fallback)=>{try{return JSON.parse(localStorage.getItem('rpm-v2:'+key))??fallback}catch{return fallback}};
const v2Write=(key,value)=>{try{localStorage.setItem('rpm-v2:'+key,JSON.stringify(value))}catch{}};
let v2HistoryKeys=v2Read('history',[]);if(!Array.isArray(v2HistoryKeys))v2HistoryKeys=[];
const v2Defaults={theme:'dark',accent:'#b7a7ff',density:'normal',view:'grid',filterMode:'select',pageSize:200,rarityBorders:false,sidebarCollapsed:false,cardStyle:'gradient',glow:true,motion:true,skeleton:true,logoSound:true,backgroundGrid:true,radius:16,gap:14,imageScale:100,showPrice:true,showCategory:true,showRarity:true,sort:''};
let v2Prefs={...v2Defaults,...v2Read('preferences',{})};
function v2ApplyPrefs(){
 if(!['dark','black','light','sakura','ocean','emerald','gold','crimson','cyber'].includes(v2Prefs.theme))v2Prefs.theme='dark';
 if(!['small','normal','large'].includes(v2Prefs.density))v2Prefs.density='normal';
 if(!/^#[0-9a-f]{6}$/i.test(v2Prefs.accent))v2Prefs.accent=v2Defaults.accent;
 document.body.dataset.theme=v2Prefs.theme;document.body.dataset.density=v2Prefs.density;
 document.body.dataset.view=v2Prefs.view==='list'?'list':'grid';
 v2Prefs.pageSize=v2ValidPageSize(v2Prefs.pageSize);V2_PAGE_SIZE=v2Prefs.pageSize;
 document.body.dataset.rarityBorders=String(v2Prefs.rarityBorders===true);
 v2Prefs.cardStyle=v2ValidCardStyle(v2Prefs.cardStyle);
 document.body.dataset.cardStyle=v2Prefs.cardStyle;$('v2CardStyle').value=v2Prefs.cardStyle;
 for(const [id,key] of [['v2Glow','glow'],['v2Motion','motion'],['v2Skeleton','skeleton'],['v2LogoSound','logoSound'],['v2BackgroundGrid','backgroundGrid'],['v2ShowPrice','showPrice'],['v2ShowCategory','showCategory'],['v2ShowRarity','showRarity']]){
  const enabled=v2Prefs[key]!==false;document.body.dataset[key]=String(enabled);$(id).checked=enabled;
 }
 for(const [id,key,min,max,suffix] of [['v2Radius','radius',0,24,'px'],['v2Gap','gap',4,24,'px'],['v2ImageScale','imageScale',60,140,'%']]){
  const n=Number(v2Prefs[key]);v2Prefs[key]=Number.isFinite(n)?Math.min(max,Math.max(min,Math.round(n))):v2Defaults[key];$(id).value=String(v2Prefs[key]);$(id+'Label').textContent=v2Prefs[key]+suffix;
  document.documentElement.style.setProperty('--v2-'+key,key==='imageScale'?String(v2Prefs[key]/100):v2Prefs[key]+suffix)
 }
 v2Prefs.sort=['','name','name-desc','price','price-desc','rarity','new'].includes(v2Prefs.sort)?v2Prefs.sort:'';$('v2Sort').value=v2Prefs.sort;
 document.body.dataset.sidebarCollapsed=String(v2Prefs.sidebarCollapsed===true);
 $('v2PageSize').value=String(V2_PAGE_SIZE);$('v2RarityBorders').checked=v2Prefs.rarityBorders===true;
 $('sidebarToggle').setAttribute('aria-expanded',String(v2Prefs.sidebarCollapsed!==true));
 $('sidebarToggle').setAttribute('aria-label',v2Prefs.sidebarCollapsed?'Развернуть боковое меню':'Свернуть боковое меню');
 const buttonMode=v2Prefs.filterMode==='buttons';
 document.body.dataset.filterMode=buttonMode?'buttons':'select';
 $('v2FilterMode').setAttribute('aria-pressed',String(buttonMode));$('v2FilterModeLabel').textContent=buttonMode?'Списки':'Кнопки';
 document.documentElement.style.setProperty('--v2-accent',v2Prefs.accent);
 $('v2Theme').value=v2Prefs.theme;$('v2Accent').value=v2Prefs.accent;$('v2Density').value=v2Prefs.density;
 $('v2Grid').setAttribute('aria-pressed',String(v2Prefs.view!=='list'));$('v2List').setAttribute('aria-pressed',String(v2Prefs.view==='list'));
 v2Write('preferences',v2Prefs);
}
function v2ValidCardStyle(value){return ['minimal','gradient','glass','gaming'].includes(value)?value:'gradient'}
function v2ValidPageSize(n){n=Number(n);return [50,100,200,400].includes(n)?n:200}
let v2SearchTimer=null;
function v2ScheduleSearch(value){$('q').value=value;$('v2NavSearch').value=value;page=0;clearTimeout(v2SearchTimer);v2SearchTimer=setTimeout(()=>{v2SearchTimer=null;render()},100)}
const v2RarityNames=["Common","Uncommon","Epic","Legendary","Ultra","Secret","Limited","Event","Season","RPMPass","Collab","Collection"];
const v2RarityAliases=Object.freeze({basic:'Common',rare:'Uncommon',luxury:'Legendary',ultimate:'Ultra'});
function v2NormalizeRarity(value){
 const raw=String(value??'').replace(/[§&][0-9a-fk-orx]/gi,'').trim().replace(/^\[|\]$/g,'').trim();
 const lower=raw.toLowerCase();
 return Object.hasOwn(v2RarityAliases,lower)?v2RarityAliases[lower]:v2RarityNames.find(n=>n.toLowerCase()===lower)||raw;
}
function v2RarityOf(x){return v2NormalizeRarity(x.lore.find(l=>/^\s*\[[^\]]+\]\s*$/.test(l))||'')}
function v2RarityColor(select){select.dataset.rarity=v2NormalizeRarity(select.value)}
function v2ExtraFilter(x){
 const r=$('v2Rarity').value,f=$('v2Fill').value;
 return (!r||(r==='__none'?!v2RarityOf(x):v2RarityOf(x)===r))&&(!f||(f==='price'?!x.lore.some(l=>/^(стандартная )?цена\s*:/i.test(l)):!(x.collections||[]).length));
}
function v2Norm(s){return String(s||'').toLowerCase().replace(/ё/g,'е').trim()}
function v2Near(a,b){if(a.length<4||Math.abs(a.length-b.length)>1)return false;if(a===b)return true;let i=0,j=0,err=0;while(i<a.length&&j<b.length){if(a[i]===b[j]){i++;j++;continue}if(++err>1)return false;if(a.length>=b.length)i++;if(b.length>=a.length)j++}return err+(a.length-i)+(b.length-j)<=1}
function v2Matches(x,q){if(!q)return true;const hay=v2Norm([x.name,x.key,x.model,...x.ids,...x.aliases,...(x.collections||[]),x.sub].join(' '));return v2Norm(q).split(/\s+/).every(w=>hay.includes(w)||hay.split(/[^\p{L}\p{N}]+/u).some(word=>v2Near(w,word)))}
function v2Remember(x){if(x.hidden||x.autoHidden)return;v2HistoryKeys=[x.key,...v2HistoryKeys.filter(k=>k!==x.key)].slice(0,100);v2Write('history',v2HistoryKeys)}
function v2ResetFilters(){for(const id of ['q','cat','kind','sub','named','v2Rarity','v2Fill'])$(id).value='';updateSub();page=0}
function v2LeaveViews(){recentOnly=false;v2HistoryOnly=false;$('recentButton').setAttribute('aria-pressed','false');$('v2History').setAttribute('aria-pressed','false')}
const v2FilterIds=['cat','kind','sub','named','v2Rarity','v2Fill'];
const v2FilterEmpty={cat:'Все',kind:'Все разделы',sub:'Все подкатегории',named:'Все',v2Rarity:'Все',v2Fill:'Все'};
const v2FilterPlaceholder={kind:'Выберите одежду',sub:'Выберите категорию'};
function v2SyncOptionStrip(id){
 const select=$(id),strip=$('v2Options-'+id);
 const disabled=select.disabled;
 const options=Array.from(select.options||[]);
 const signature=JSON.stringify([disabled,options.map(o=>[o.value,o.textContent])]);
 if(strip.dataset.signature!==signature){
  strip.dataset.signature=signature;strip.replaceChildren();
  if(disabled){strip.append(el('span','v2-filter-placeholder',v2FilterPlaceholder[id]||'Нет вариантов'));return}
  for(const option of options){
   const b=el('button','v2-filter-option',option.value?option.textContent:v2FilterEmpty[id]);b.type='button';b.dataset.value=option.value;
   if(id==='v2Rarity')b.dataset.rarity=option.value;
   b.onclick=()=>{if(select.disabled)return;select.value=option.value;select.dispatchEvent(new Event(id==='v2Rarity'||id==='v2Fill'?'change':'input',{bubbles:true}))};
   strip.append(b);
  }
 }
 for(const b of strip.querySelectorAll('button'))b.setAttribute('aria-pressed',String(b.dataset.value===select.value));
}
function v2SyncFilters(){for(const id of v2FilterIds)v2SyncOptionStrip(id);v2RarityColor($('v2Rarity'))}

function v2NavChoose(cat,kind='',sub=''){
 v2LeaveViews();$('cat').value=cat;updateSub();
 if(kind){$('kind').value=kind;updateSub(true)}
 if(sub)$('sub').value=sub;
 page=0;render();
}
function v2NavRows(rows,matching=rows){
 const found=new Set(matching);
 const groups=new Map();
 for(const x of rows){if(!groups.has(x.cat))groups.set(x.cat,[]);groups.get(x.cat).push(x)}
 return [...groups].sort((a,b)=>a[0].localeCompare(b[0],'ru')).map(([cat,all])=>{
  const kinds=cat==='Одежда'?['Одежда','Одежда и обувь','Головные уборы']:cat==='Еда и напитки'||cat==='Еда'?['']:[];
  const branches=kinds.map(kind=>{
   const members=kind?all.filter(x=>x.kind===kind):all;
   const subCounts=new Map();
   if(cat!=='Одежда')for(const x of members)if(x.sub)subCounts.set(x.sub,(subCounts.get(x.sub)||0)+(found.has(x)?1:0));
   const subs=[...subCounts].sort((a,b)=>a[0].localeCompare(b[0],'ru'));
   return {kind,count:members.filter(x=>found.has(x)).length,total:members.length,subs};
  }).filter(b=>b.total);
  return {cat,count:all.filter(x=>found.has(x)).length,branches};
 });
}
const v2CategoryIcons=Object.freeze({"Все предметы":"<rect x=\"3\" y=\"3\" width=\"7\" height=\"7\" rx=\"1.5\"/><rect x=\"14\" y=\"3\" width=\"7\" height=\"7\" rx=\"1.5\"/><rect x=\"3\" y=\"14\" width=\"7\" height=\"7\" rx=\"1.5\"/><rect x=\"14\" y=\"14\" width=\"7\" height=\"7\" rx=\"1.5\"/>","Аксессуары":"<rect x=\"7\" y=\"7\" width=\"10\" height=\"10\" rx=\"3\"/><path d=\"M9 7V3h6v4m-6 10v4h6v-4m-3-8v3l2 1\"/>","Граффити":"<rect x=\"7\" y=\"7\" width=\"10\" height=\"14\" rx=\"2\"/><path d=\"M9 7V4h6v3m-4-5h4m2 2 3-1m-3 4 4 1M7 12h10\"/>","Еда и напитки":"<path d=\"M4 3v6c0 3 6 3 6 0V3M7 3v18M17 3c-3 2-3 7-3 10h5V3zm2 10v8\"/>","Еда":"<path d=\"M4 3v6c0 3 6 3 6 0V3M7 3v18M17 3c-3 2-3 7-3 10h5V3zm2 10v8\"/>","Мебель":"<path d=\"M5 13V8a3 3 0 0 1 3-3h8a3 3 0 0 1 3 3v5M5 19v2m14-2v2M3 11a2 2 0 0 1 4 0v4h10v-4a2 2 0 0 1 4 0v8H3z\"/>","Одежда":"<path d=\"m8 3-5 3-2 5 5 2v8h12v-8l5-2-2-5-5-3a4 4 0 0 1-8 0z\"/>","Одежда и обувь":"<path d=\"M4 4h6v8l8 4h3v5H3v-6zM5 16h4m-6 3h18\"/>","Головные уборы":"<path d=\"M4 15V9a8 8 0 0 1 16 0v6M2 15h20v3H2z\"/>","Рюкзаки":"<rect x=\"5\" y=\"7\" width=\"14\" height=\"14\" rx=\"4\"/><path d=\"M9 7V5a3 3 0 0 1 6 0v2M5 13h14m-9 4h4M3 10v7m18-7v7\"/>","Телефоны":"<rect x=\"6\" y=\"2\" width=\"12\" height=\"20\" rx=\"3\"/><path d=\"M10 5h4m-3 14h2\"/>","Транспорт":"<path d=\"m4 10 2-5h12l2 5M3 10h18v8H3zM5 18v2m14-2v2m-13-6h2m8 0h2\"/>","Фигурки":"<circle cx=\"12\" cy=\"5\" r=\"3\"/><path d=\"M8 10h8l3 5-3 2v4H8v-4l-3-2z\"/>","Рыба":"<path d=\"M3 12c4-5 10-5 15 0-5 5-11 5-15 0zm15 0 4-4v8zm-11-1h.01\"/>","Напитки":"<path d=\"M7 3h10l-2 18H9zM8 9h8m-4-6 4-2\"/>","__default":"<path d=\"m12 3 9 5v9l-9 5-9-5V8l9-5zM3 8l9 5 9-5m-9 5v9\"/>"});
function v2CategoryIconMarkup(label){return Object.hasOwn(v2CategoryIcons,label)?v2CategoryIcons[label]:v2CategoryIcons.__default}
function v2CategoryIcon(label){
 const node=el('span','v2-category-icon');node.setAttribute('aria-hidden','true');
 node.innerHTML='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round">'+v2CategoryIconMarkup(label)+'</svg>';
 return node;
}
function v2RenderSidebar(rows=items.filter(visibleItem),matching=rows){
 const nav=$('v2Categories'),cat=$('cat').value,kind=$('kind').value,sub=$('sub').value;
 const scroll=nav.scrollTop;nav.replaceChildren();
 const add=(parent,label,count,active,onclick,cls='v2-category',expanded=null)=>{
  const b=el('button',cls);b.type='button';b.setAttribute('aria-pressed',String(active));if(expanded!==null)b.setAttribute('aria-expanded',String(expanded));
  b.dataset.empty=String(count===0);b.append(v2CategoryIcon(label),el('span','v2-nav-name',label),el('small','v2-nav-count',String(count)));b.onclick=onclick;parent.append(b);
 };
 add(nav,'Все предметы',matching.length,!cat&&!v2HistoryOnly&&!recentOnly,()=>v2NavChoose(''));
 for(const group of v2NavRows(rows,matching)){
  const isCat=cat===group.cat&&!v2HistoryOnly&&!recentOnly;
  add(nav,group.cat,group.count,isCat,()=>v2NavChoose(group.cat),'v2-category',group.branches.length?isCat:null);
  if(!isCat||!group.branches.length)continue;
  const tree=el('div','v2-nav-tree');nav.append(tree);
  for(const branch of group.branches){
   const isKind=kind===branch.kind;
   if(branch.kind)add(tree,branch.kind,branch.count,isKind,()=>v2NavChoose(group.cat,branch.kind),'v2-nav-child',branch.subs.length?isKind:null);
   if(!branch.subs.length||(branch.kind&&!isKind))continue;
   const parent=branch.kind?el('div','v2-nav-leaves'):tree;if(branch.kind)tree.append(parent);
   for(const [name,count] of branch.subs)add(parent,name,count,isKind&&sub===name,()=>v2NavChoose(group.cat,branch.kind,name),'v2-nav-child v2-nav-leaf');
  }
 }
 nav.scrollTop=scroll;
}
function v2RefreshNav(rows,matching){
 if($('v2NavSearch').value!==$('q').value)$('v2NavSearch').value=$('q').value;
 v2SyncFilters();
 v2RenderSidebar(rows,matching);
 $('recentButton').setAttribute('aria-pressed',String(recentOnly));
 $('v2History').setAttribute('aria-pressed',String(v2HistoryOnly));const chips=$('v2Chips');chips.replaceChildren();
 for(const id of ['q','cat','kind','sub','named','v2Rarity','v2Fill']){const field=$(id);if(!field.value)continue;const label=field.tagName==='SELECT'?field.selectedOptions[0]?.textContent:field.value;const b=el('button','v2-chip',label+' ×');b.type='button';b.onclick=()=>{field.value='';if(id==='cat'||id==='kind')updateSub(id==='kind');page=0;render()};chips.append(b)}
}
function v2RangeSelect(x,checked){const prev=v2Anchor;v2Anchor=x.key;const shift=v2Shift;v2Shift=false;if(!shift||!prev)return false;const a=v2Results.findIndex(y=>y.key===prev),b=v2Results.findIndex(y=>y.key===x.key);if(a<0||b<0)return false;for(const y of v2Results.slice(Math.min(a,b),Math.max(a,b)+1)){if(checked){if(selectedKeys.size>=50)break;selectedKeys.add(y.key)}else selectedKeys.delete(y.key)}return true}
function v2SelectFound(){if(!editorMode||editBusy)return;for(const x of v2Results){if(selectedKeys.size>=50)break;selectedKeys.add(x.key)}refreshSelection();render();editorMsg('editorStatus','Выбрано '+selectedKeys.size+' из '+v2Results.length+' найденных (лимит 50).')}
async function v2OpenTable(){if(!editorMode||editBusy||v2TableBusy)return;const rows=selectedItems().length?selectedItems():currentPageItems.slice(0,50);if(!rows.length)return;if(rows.length>50){editorMsg('editorStatus','Выберите не более 50 предметов.',true);return}const body=$('v2TableRows');body.replaceChildren();$('v2TableStatus').textContent='';for(const x of rows){const fields=effectiveFields(x),tr=el('tr');tr.dataset.key=x.key;tr.dataset.expected=communityItems[x.key]?.updatedAt||'';const key=el('td','',x.key);tr.append(key);for(const k of ['name','price','rarity']){const td=el('td'),input=document.createElement(k==='rarity'?'select':'input');input.dataset.field=k;if(k==='rarity'){const values=[...$('suggestRarity').options].map(o=>o.value);const current=v2NormalizeRarity(fields.rarity);if(current&&!values.includes(current)){const legacy=new Option(current+' (старое значение)',current);legacy.disabled=true;input.add(legacy)}for(const value of values)input.add(new Option(value||'—',value));input.value=current;v2RarityColor(input);input.addEventListener('change',()=>v2RarityColor(input))}else if(k==='price')priceInput(input,fields.price);else{input.value=fields.name;input.maxLength=100}input.dataset.original=input.value;td.append(input);tr.append(td)}body.append(tr)}$('v2TableDialog').showModal()}
async function v2SaveTable(){if(v2TableBusy||editBusy||!editorMode)return;const changes=[],names={};try{for(const tr of $('v2TableRows').rows){const fields={};for(const input of tr.querySelectorAll('[data-field]')){const k=input.dataset.field;if(k==='price'){const n=parsePrice(input.value);if(n!==parsePrice(input.dataset.original))fields.price=n}else if(input.value.trim()!==input.dataset.original)fields[k]=input.value.trim()}if(Object.keys(fields).length){changes.push({key:tr.dataset.key,expected:tr.dataset.expected||null,fields});names[tr.dataset.key]=items.find(x=>x.key===tr.dataset.key)?.name||''}}if(!changes.length){$('v2TableStatus').textContent='Нет изменений';return}}catch(e){$('v2TableStatus').textContent=e.message;return}v2TableBusy=editBusy=true;refreshSelection();$('v2SaveTable').disabled=$('v2CloseTable').disabled=true;$('v2TableStatus').textContent='Сохранение…';try{const d=await editorApi('edit-catalog',{changes,names});applyCatalogUpdate(d.updated);$('v2TableDialog').close();editorMsg('editorStatus','Сохранено: '+changes.length+(d.logNotified===false?' · Лог не отправлен.':''))}catch(e){$('v2TableStatus').textContent=e.message;if(e.status===401){$('v2TableDialog').close();disableEditor();showEditorLogin()}else if(e.status===409){$('v2TableStatus').textContent=e.message+' — закройте таблицу и откройте заново.';try{await syncEditor()}catch{}}}finally{v2TableBusy=editBusy=false;$('v2SaveTable').disabled=$('v2CloseTable').disabled=false;refreshSelection();render()}}
$('v2Settings').onclick=()=>$('v2SettingsDialog').showModal();$('v2CloseSettings').onclick=()=>$('v2SettingsDialog').close();
for(const [id,key] of [['v2Theme','theme'],['v2Accent','accent'],['v2Density','density'],['v2CardStyle','cardStyle']])$(id).onchange=()=>{v2Prefs[key]=$(id).value;if(key==='theme')v2Prefs.accent=({dark:'#b7a7ff',black:'#dddddd',light:'#587aab',sakura:'#ff9ecb',ocean:'#74d9ff',emerald:'#72d5a5',gold:'#eac17b',crimson:'#ff777f',cyber:'#a6ee70'})[v2Prefs.theme]||'#b7a7ff';v2ApplyPrefs()};
$('v2ResetSettings').onclick=()=>{v2Prefs={...v2Defaults};v2ApplyPrefs();page=0;if(items.length)render()};
$('v2PageSize').onchange=()=>{v2Prefs.pageSize=v2ValidPageSize($('v2PageSize').value);v2ApplyPrefs();page=0;if(items.length)render()};
$('v2RarityBorders').onchange=()=>{v2Prefs.rarityBorders=$('v2RarityBorders').checked;v2ApplyPrefs()};
for(const [id,key] of [['v2Glow','glow'],['v2Motion','motion'],['v2Skeleton','skeleton'],['v2LogoSound','logoSound'],['v2BackgroundGrid','backgroundGrid'],['v2ShowPrice','showPrice'],['v2ShowCategory','showCategory'],['v2ShowRarity','showRarity']])$(id).onchange=()=>{v2Prefs[key]=$(id).checked;v2ApplyPrefs()};
for(const [id,key] of [['v2Radius','radius'],['v2Gap','gap'],['v2ImageScale','imageScale']])$(id).oninput=()=>{v2Prefs[key]=Number($(id).value);v2ApplyPrefs()};
$('v2Sort').onchange=()=>{v2Prefs.sort=$('v2Sort').value;v2ApplyPrefs();page=0;render()};
$('sidebarToggle').onclick=()=>{v2Prefs.sidebarCollapsed=!v2Prefs.sidebarCollapsed;v2ApplyPrefs()};
let v2HeaderCompact=false,v2ScrollFrame=false;
window.addEventListener?.('scroll',()=>{if(v2ScrollFrame)return;v2ScrollFrame=true;requestAnimationFrame(()=>{v2ScrollFrame=false;const y=window.scrollY;v2UpdateProgress();if((!v2HeaderCompact&&y>100)||(v2HeaderCompact&&y<40)){v2HeaderCompact=!v2HeaderCompact;document.body.dataset.compactHeader=String(v2HeaderCompact)}})},{passive:true});
$('detail').addEventListener('click',e=>{if(e.target!==$('detail'))return;const r=$('detail').getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)$('detail').close()});
$('v2Grid').onclick=()=>{v2Prefs.view='grid';v2ApplyPrefs()};$('v2List').onclick=()=>{v2Prefs.view='list';v2ApplyPrefs()};
$('v2FilterMode').onclick=()=>{v2Prefs.filterMode=document.body.dataset.filterMode==='buttons'?'select':'buttons';v2ApplyPrefs();v2SyncFilters()};
$('v2Reset').onclick=()=>{v2LeaveViews();v2ResetFilters();render()};
for(const id of ['v2Rarity','v2Fill'])$(id).onchange=()=>{page=0;render()};
$('v2History').onclick=()=>{const next=!v2HistoryOnly;v2LeaveViews();v2HistoryOnly=next;v2ResetFilters();render()};
$('v2Random').onclick=()=>{const pool=v2Results.filter(x=>!x.hidden&&!x.autoHidden);if(pool.length)detail(pool[Math.floor(Math.random()*pool.length)])};
$('v2Top').onclick=()=>window.scrollTo({top:0,behavior:'smooth'});
$('v2CopyName').onclick=async()=>{if(!active?.named)return;try{await navigator.clipboard.writeText(active.name);$('v2CopyName').textContent='Скопировано';setTimeout(()=>$('v2CopyName').textContent='Копировать название',1000)}catch{$('v2CopyName').textContent='Не удалось скопировать'}};
$('v2Spin').onclick=()=>{if(v2SpinTimer){clearInterval(v2SpinTimer);v2SpinTimer=null}else v2SpinTimer=setInterval(()=>{if($('model3dDialog').open){viewYaw+=.04;redraw3d()}},60);$('v2Spin').setAttribute('aria-pressed',String(!!v2SpinTimer))};
$('model3dDialog').addEventListener('close',()=>{clearInterval(v2SpinTimer);v2SpinTimer=null;$('v2Spin').setAttribute('aria-pressed','false')});
$('v2Download').onclick=()=>{if(!viewModel||!viewParts)return;const a=document.createElement('a');a.download=viewModel.key.replace(':','_')+'.png';a.href=$('model3dCanvas').toDataURL('image/png');a.click()};
$('v2NavSearch').oninput=()=>v2ScheduleSearch($('v2NavSearch').value);
$('selectPage').onclick=()=>{if(!editorMode||editBusy)return;for(const x of currentPageItems){if(selectedKeys.size>=50)break;selectedKeys.add(x.key)}refreshSelection();render()};
$('v2SelectResults').onclick=v2SelectFound;$('v2Table').onclick=v2OpenTable;$('v2SaveTable').onclick=v2SaveTable;$('v2CloseTable').onclick=()=>{if(!v2TableBusy)$('v2TableDialog').close()};$('v2TableDialog').addEventListener('cancel',e=>{if(v2TableBusy)e.preventDefault()});
document.addEventListener('keydown',e=>{if(document.querySelector('dialog[open]')||/^(INPUT|TEXTAREA|SELECT)$/.test(e.target?.tagName)||e.target?.isContentEditable||e.isComposing)return;if(e.key==='/'&&!e.ctrlKey&&!e.metaKey&&!e.altKey&&!document.body.classList.contains('loading')){e.preventDefault();$('q').focus();$('q').select();return}if(editorMode&&!editBusy&&(e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='a'){e.preventDefault();v2SelectFound()}});
v2ApplyPrefs();

for(const id of ['suggestRarity','v2Rarity']){const select=$(id);select.addEventListener('change',()=>v2RarityColor(select));v2RarityColor(select)}

function v2UpdateProgress(){const total=document.documentElement.scrollHeight-window.innerHeight;const ratio=total>0?Math.min(1,Math.max(0,window.scrollY/total)):0;$('scrollProgress').style.transform='scaleX('+ratio+')'}
window.addEventListener?.('resize',v2UpdateProgress,{passive:true});
let v2LogoAudio=null,v2LogoLast=0;
function v2ArmSound(){if(v2Prefs.logoSound===false)return;try{const AC=window.AudioContext||window.webkitAudioContext;if(!AC)return;if(!v2LogoAudio)v2LogoAudio=new AC();if(v2LogoAudio.state==='suspended')v2LogoAudio.resume().catch(()=>{})}catch{}}
document.addEventListener('pointerdown',v2ArmSound,{passive:true});
$('archiveLogo').addEventListener('pointerenter',()=>{if(v2Prefs.logoSound===false||v2LogoAudio?.state!=='running'||Date.now()-v2LogoLast<1400)return;v2LogoLast=Date.now();try{const t=v2LogoAudio.currentTime;for(const [i,hz] of [350,620,280].entries()){const o=v2LogoAudio.createOscillator(),g=v2LogoAudio.createGain(),start=t+i*.085;o.type='sine';o.frequency.setValueAtTime(hz,start);o.frequency.exponentialRampToValueAtTime(hz*.62,start+.10);g.gain.setValueAtTime(.0001,start);g.gain.exponentialRampToValueAtTime(.035,start+.012);g.gain.exponentialRampToValueAtTime(.0001,start+.11);o.connect(g);g.connect(v2LogoAudio.destination);o.start(start);o.stop(start+.12)}}catch{}});
function v2SortResults(rows){const mode=v2Prefs.sort;if(!mode)return rows;const priceValues=mode.startsWith('price')?new Map(rows.map(x=>[x.key,effectiveFields(x).price])):null;const price=x=>priceValues?.get(x.key),compareName=(a,b)=>a.name.localeCompare(b.name,'ru'),rank=x=>v2RarityNames.indexOf(v2RarityOf(x));return rows.sort((a,b)=>{if(mode==='name'||mode==='name-desc')return compareName(a,b)*(mode==='name'?1:-1);if(mode==='price'||mode==='price-desc'){const p=price(a),q=price(b);return p==null?(q==null?compareName(a,b):1):q==null?-1:(p-q)*(mode==='price'?1:-1)||compareName(a,b)}if(mode==='new')return recentDate(b.key)-recentDate(a.key)||compareName(a,b);return rank(b)-rank(a)||compareName(a,b)})}
let v2ToastTimer=null;
function v2Notify(message){const node=$('v2Toast');node.textContent=message;node.hidden=false;clearTimeout(v2ToastTimer);v2ToastTimer=setTimeout(()=>node.hidden=true,2200)}
async function v2CopyText(value){try{await navigator.clipboard.writeText(value);v2Notify('Скопировано')}catch{v2Notify('Не удалось скопировать')}}
function v2HideContext(){$('v2ContextMenu').hidden=true}
function v2Context(e,x){e.preventDefault();const menu=$('v2ContextMenu');menu.replaceChildren();const actions=[['Открыть предмет',()=>detail(x)],['Просмотр в 3D',()=>{detail(x);openModelViewer()}],['Копировать название',()=>v2CopyText(x.name)],['Сохранить изображение',async()=>{const url=await thumb(x);if(!url){v2Notify('Превью недоступно');return}const a=document.createElement('a');a.download=x.key.replace(':','_')+'.png';a.href=url;a.click()}]];if(editorMode)actions.push(['Редактировать',()=>openEditor([x])]);for(const [name,fn] of actions){const b=el('button','',name);b.type='button';b.setAttribute('role','menuitem');b.onclick=()=>{v2HideContext();fn()};menu.append(b)}menu.hidden=false;menu.style.left=Math.max(4,Math.min(e.clientX,window.innerWidth-menu.offsetWidth-8))+'px';menu.style.top=Math.max(4,Math.min(e.clientY,window.innerHeight-menu.offsetHeight-8))+'px';menu.firstElementChild?.focus()}
document.addEventListener('pointerdown',e=>{if(!$('v2ContextMenu').contains(e.target))v2HideContext()});window.addEventListener?.('scroll',v2HideContext,{passive:true});
function v2ShowCommands(){v2HideContext();$('v2CommandQuery').value='';v2RenderCommands();$('v2CommandDialog').showModal();$('v2CommandQuery').focus()}
function v2RenderCommands(){const q=$('v2CommandQuery').value.trim().toLowerCase(),rows=$('v2CommandRows');const commands=[['Поиск предметов',()=>{$('q').focus();$('q').select()}],['Все предметы',()=>v2NavChoose('')],['Недавно добавленные',()=>$('recentButton').click()],['Недавно просмотренные',()=>$('v2History').click()],['Кейсы',()=>$('casesOpen').click()],['Статистика',()=>$('statsButton').click()],['Настройки',()=>$('v2Settings').click()],['Случайный предмет',()=>$('v2Random').click()],['Свернуть / развернуть каталог',()=>$('sidebarToggle').click()],...v2NavRows(items.filter(visibleItem)).map(g=>[g.cat,()=>v2NavChoose(g.cat)])];rows.replaceChildren();for(const [name,fn] of commands.filter(([name])=>name.toLowerCase().includes(q))){const b=el('button','v2-command-option',name);b.type='button';b.onclick=()=>{$('v2CommandDialog').close();fn()};rows.append(b)}if(!rows.children.length)rows.append(el('p','muted','Команды не найдены'))}
$('v2Commands').onclick=v2ShowCommands;$('v2CommandClose').onclick=()=>$('v2CommandDialog').close();$('v2CommandQuery').oninput=v2RenderCommands;$('v2CommandQuery').onkeydown=e=>{if(e.key==='Enter'){e.preventDefault();$('v2CommandRows').querySelector('button')?.click()}};
document.addEventListener('keydown',e=>{if(e.key==='Escape')v2HideContext();if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='k'&&!document.querySelector('dialog[open]')&&!document.body.classList.contains('loading')){e.preventDefault();v2ShowCommands()}});
function v2DetailExtras(x){const index=v2Results.findIndex(r=>r.key===x.key);$('v2ItemPath').textContent=[x.cat,x.kind&&x.kind!==x.cat?x.kind:'',x.sub].filter(Boolean).join(' / ');$('v2ItemPosition').textContent=index<0?'':(index+1)+' / '+v2Results.length;$('v2PrevItem').disabled=index<=0;$('v2NextItem').disabled=index<0||index+1>=v2Results.length;const fields=effectiveFields(x),facts=$('v2ItemFacts');facts.replaceChildren();for(const [label,value] of [['Гос. цена',fields.price==null?'Не указана':formatPrice(fields.price)],['Редкость',v2RarityOf(x)||'Не указана'],['Коллекция',(x.collections||[]).join(', ')||'Не указана'],['Вместимость',x.slots==null?'':x.slots+' слотов']]){if(!value)continue;const cell=el('div','v2-fact');cell.append(el('small','',label),el('strong','',value));facts.append(cell)}const words=new Set(v2Norm(x.name).split(/\s+/).filter(w=>w.length>2));const similar=items.filter(y=>y.key!==x.key&&visibleItem(y)&&y.cat===x.cat&&y.named).map(y=>({y,score:(y.kind===x.kind?1:0)+(y.sub===x.sub?2:0)+v2Norm(y.name).split(/\s+/).filter(w=>words.has(w)).length*4})).filter(o=>o.score>0).sort((a,b)=>b.score-a.score).slice(0,5);$('v2Similar').hidden=!similar.length;$('v2SimilarRows').replaceChildren(...similar.map(({y})=>{const b=el('button','v2-similar-item',y.name);b.type='button';b.onclick=()=>detail(y);return b}))}
$('v2PrevItem').onclick=()=>{const i=v2Results.findIndex(x=>x.key===active?.key);if(i>0)detail(v2Results[i-1])};$('v2NextItem').onclick=()=>{const i=v2Results.findIndex(x=>x.key===active?.key);if(i>=0&&i+1<v2Results.length)detail(v2Results[i+1])};
