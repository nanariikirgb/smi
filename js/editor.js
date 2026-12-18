const EDIT_ORIGIN='https://smi-pearl.vercel.app';
let selectedKeys=new Set(),currentPageItems=[],editing=[],editBusy=false,editGeneration=0;
let hiddenCategoryNames=new Set();
function categoryHidden(x){return hiddenCategoryNames.has(x.cat)}
function itemHidden(x){return !!(x.hidden||x.autoHidden||categoryHidden(x))}
function visibleItem(x){const hidden=itemHidden(x);return editorMode&&$('onlyHidden').checked?hidden:!hidden||(editorMode&&$('showHidden').checked)}
function refreshCategories(){const old=$('cat').value;const values=[...new Set(items.filter(visibleItem).map(x=>x.cat))].sort((a,b)=>a.localeCompare(b,'ru'));$('cat').replaceChildren(new Option('Все категории',''),...values.map(v=>new Option(v,v)));$('cat').value=values.includes(old)?old:'';updateSub(true)}
function selectedItems(){return items.filter(x=>selectedKeys.has(x.key))}
function visibilityTargets(hidden){return selectedItems().filter(x=>hidden?!x.hidden&&!x.autoHidden:!!x.hidden)}
function refreshSelection(){
 const chosen=selectedItems(),n=chosen.length,hide=visibilityTargets(true).length,show=visibilityTargets(false).length;
 $('selectionCount').textContent='Выбрано: '+n;
 $('bulkEdit').disabled=editBusy||!n;$('bulkEdit').textContent='Изменить ('+n+')';
 $('bulkHide').disabled=editBusy||!hide;$('bulkHide').textContent='Скрыть ('+hide+')';
 $('bulkShow').disabled=editBusy||!show;$('bulkShow').textContent='Вернуть ('+show+')';
 $('clearSelection').disabled=editBusy||!n;$('selectPage').disabled=editBusy||!currentPageItems.length;
 $('showHidden').disabled=editBusy;$('onlyHidden').disabled=editBusy;$('editorLogout').disabled=editBusy;
 $('categoryVisibilityOpen').disabled=editBusy;$('editorToolbar').setAttribute('aria-busy',String(editBusy));
}
function applyCatalogUpdate(updated){
 for(const [key,value] of Object.entries(updated||{})){if(value===null)delete communityItems[key];else communityItems[key]=value}
 const oldPage=page;buildCatalog(modelIndex,catalogRaw);page=oldPage;
}
async function setSelectedVisibility(hidden){
 if(!editorMode||editBusy)return;
 const targets=visibilityTargets(hidden);
 if(!targets.length)return;
 if(targets.length>50){editorMsg('editorStatus','За одно действие можно изменить до 50 предметов. Снимите лишнее выделение.',true);return}
 const changes=targets.map(x=>({key:x.key,expected:communityItems[x.key]?.updatedAt||null,fields:{hidden}}));
 const names=Object.fromEntries(targets.map(x=>[x.key,x.name]));
 editBusy=true;refreshSelection();render();
 editorMsg('editorStatus',hidden?'Скрытие предметов…':'Возвращение предметов…');
 try{
  const d=await editorApi('edit-catalog',{changes,names});
  applyCatalogUpdate(d.updated);
  for(const key of Object.keys(d.updated||{}))selectedKeys.delete(key);
  const automatic=hidden?0:targets.filter(x=>x.autoHidden).length;
  editorMsg('editorStatus',(hidden?'Скрыто: ':'Возвращено: ')+Object.keys(d.updated||{}).length+(automatic?' · '+automatic+' по-прежнему скрыто автоматическими правилами.':'')+(d.logNotified===false?' Лог в Discord не отправлен.':''));
 }catch(e){
  if(e.status===401){disableEditor();showEditorLogin()}
  else if(e.status===409){try{await syncEditor()}catch{}}
  editorMsg('editorStatus',e.message,true);
 }finally{editBusy=false;refreshSelection();render()}
}
async function editorApi(action,data,extra=''){if(location.origin!==EDIT_ORIGIN)throw Error('Редактор доступен на Vercel');const response=await fetch('/api/admin?action='+encodeURIComponent(action)+extra,{method:data===undefined?'GET':'POST',credentials:'same-origin',cache:'no-store',...(data===undefined?{}:{headers:{'Content-Type':'application/json'},body:JSON.stringify(data)})});const result=await response.json().catch(()=>({}));if(!response.ok)throw Object.assign(Error(result.error||'Ошибка сервера'),{status:response.status});return result}
function editorMsg(id,msg,error=false){const e=$(id);e.textContent=msg;e.classList.toggle('edit-error',error)}
function enableEditor(){editorMode=true;devMode=true;$('editorToolbar').hidden=false;refreshDev();refreshSelection();refreshCategories();render()}
function disableEditor(){if($('categoryVisibilityDialog').open)$('categoryVisibilityDialog').close();editorMode=false;selectedKeys.clear();$('showHidden').checked=false;$('onlyHidden').checked=false;$('editorToolbar').hidden=true;refreshDev();refreshCategories();render()}
async function syncEditor(){const d=await editorApi('catalog');communityItems=d.items||{};hiddenCaseIds=new Set(d.hiddenCases||[]);hiddenCategoryNames=new Set(d.hiddenCategories||[]);if(catalogRaw)buildCatalog(modelIndex,catalogRaw)}
function renderCategoryVisibility(){
 const counts=new Map();for(const x of items)counts.set(x.cat,(counts.get(x.cat)||0)+1);
 const names=[...new Set([...counts.keys(),...hiddenCategoryNames])].sort((a,b)=>a.localeCompare(b,'ru'));
 const list=$('categoryVisibilityRows');list.replaceChildren();
 for(const name of names){
  const hidden=hiddenCategoryNames.has(name),row=el('div','category-visibility-row'),label=el('div','category-visibility-label');
  label.append(el('strong','',name),el('small','muted',(counts.get(name)||0)+' предметов'+(hidden?' · Скрыта':'')));
  const btn=el('button',hidden?'editor-show':'editor-hide',hidden?'Показать':'Скрыть');btn.type='button';btn.disabled=editBusy;btn.setAttribute('aria-label',(hidden?'Показать категорию ':'Скрыть категорию ')+name);
  btn.onclick=()=>setCategoryVisibility(name,!hidden);row.append(label,btn);list.append(row);
 }
}
async function setCategoryVisibility(name,hidden){
 if(!editorMode||editBusy)return;
 editBusy=true;refreshSelection();renderCategoryVisibility();editorMsg('categoryVisibilityStatus','Сохранение…');
 try{
  const result=await editorApi('category-visibility',{category:name,hidden});
  hiddenCategoryNames=new Set(result.hiddenCategories||[]);
  const saved=await cacheGet('state','meta:data/community-items.json');if(saved)await cachePut('state','meta:data/community-items.json',{...saved,hiddenCategories:[...hiddenCategoryNames]});
  refreshCategories();page=0;render();
  editorMsg('categoryVisibilityStatus',hidden?'Категория скрыта: '+name:'Категория видна: '+name);
 }catch(e){
  editorMsg('categoryVisibilityStatus',e.message,true);
  if(e.status===401){disableEditor();showEditorLogin()}
 }finally{editBusy=false;refreshSelection();renderCategoryVisibility();render()}
}
$('categoryVisibilityOpen').onclick=()=>{if(!editorMode||editBusy)return;renderCategoryVisibility();editorMsg('categoryVisibilityStatus','');$('categoryVisibilityDialog').showModal()};
$('categoryVisibilityClose').onclick=()=>$('categoryVisibilityDialog').close();
function showEditorLogin(){if(!$('editorLogin').open)$('editorLogin').showModal();$('editorPassword').focus()}
async function enterEditor(){if(location.origin!==EDIT_ORIGIN){const url=new URL(EDIT_ORIGIN+'/');url.searchParams.set('edit','1');if(active&&$('detail').open)url.searchParams.set('item',active.key);if($('q').value)url.searchParams.set('q',$('q').value);location.href=url.href;return}try{await syncEditor();enableEditor();await openRequestedItem()}catch(e){if(e.status===401)showEditorLogin();else editorMsg('editorLoginStatus',e.message,true),showEditorLogin()}}
async function openRequestedItem(){const key=new URLSearchParams(location.search).get('item');if(key){const x=items.find(i=>i.key===key);if(x)await openEditor([x])}}
async function autoEditor(){if(location.origin!==EDIT_ORIGIN)return;const params=new URLSearchParams(location.search);if(params.get('edit')!=='1')return;if(params.has('q'))$('q').value=params.get('q');await enterEditor()}
$('editorStart').onclick=enterEditor;
$('closeEditorLogin').onclick=()=>$('editorLogin').close();
$('editorLoginForm').onsubmit=async e=>{e.preventDefault();const btn=$('editorLoginButton');btn.disabled=true;editorMsg('editorLoginStatus','Вход…');try{await editorApi('login',{password:$('editorPassword').value});$('editorPassword').value='';await syncEditor();$('editorLogin').close();enableEditor();await openRequestedItem()}catch(err){editorMsg('editorLoginStatus',err.message,true)}finally{btn.disabled=false}};
$('editorLogout').onclick=async()=>{try{await editorApi('logout',{});disableEditor();history.replaceState(null,'',location.pathname);editorMsg('editorStatus','')}catch(e){editorMsg('editorStatus',e.message,true)}};
$('showHidden').onchange=()=>{if(!$('showHidden').checked)$('onlyHidden').checked=false;refreshCategories();page=0;render()};$('onlyHidden').onchange=()=>{if($('onlyHidden').checked)$('showHidden').checked=true;refreshCategories();page=0;render()};
$('selectPage').onclick=()=>{if(editBusy)return;for(const x of currentPageItems)selectedKeys.add(x.key);refreshSelection();render()};
$('clearSelection').onclick=()=>{if(editBusy)return;selectedKeys.clear();refreshSelection();render()};
$('bulkHide').onclick=()=>setSelectedVisibility(true);
$('bulkShow').onclick=()=>setSelectedVisibility(false);
$('bulkEdit').onclick=()=>{if(editBusy)return;const chosen=selectedItems();if(chosen.length>50){editorMsg('editorStatus','Можно изменить до 50 предметов за раз.',true);return}openEditor(chosen)};
$('editActive').onclick=()=>{if(active)openEditor([active])};
const editDefs=[['name','Название предмета','text',100],['price','Государственная цена ($)','text'],['rarity','Редкость','text',50],['category','Категория','text',80],['subcategory','Подкатегория','text',80],['description','Дополнительное описание','textarea',800],['hidden','Скрыть предмет','checkbox']];
function effectiveFields(x){const c=communityItems[x.key]||{};const priceLine=x.lore.find(t=>/^(стандартная )?цена\s*:/i.test(t));const priceText=priceLine?.split(':').slice(1).join(':').trim()||'';const price=/^[\d .,\u00a0]+\s*\$?$/.test(priceText)?Number(priceText.replace(/[^\d]/g,'')):null;const rarity=x.lore.find(t=>/^\s*\[[^\]]+\]\s*$/.test(t))?.trim().slice(1,-1)||'';return {name:x.named?x.name:'',price:Number.isSafeInteger(price)?price:null,rarity,category:x.baseCat==='Головные аксессуары'?'Головные уборы':x.baseCat==='Декор и предметы'?'Мебель':x.baseCat,subcategory:x.sub,description:c.description||'',hidden:!!x.hidden}}
function formValue(input,k){if(k==='hidden')return input.checked;if(k==='price')return parsePrice(input.value);return input.value.trim()}
let editControls={},editInitial={};
async function openEditor(targets){if(!editorMode||!targets.length||editBusy)return;editing=targets.slice();const token=++editGeneration,multi=editing.length>1,one=editing[0];if($('detail').open)$('detail').close();$('editTitle').textContent=multi?'Массовое редактирование: '+editing.length:'Редактирование предмета';$('editKey').textContent=multi?editing.map(x=>x.key).join(', '):one.key+' · '+one.name;$('bulkHint').hidden=!multi;$('showEditHistory').hidden=multi;$('editHistory').hidden=true;$('editPreview').hidden=multi;$('editPreview').replaceChildren();$('editFields').replaceChildren();editControls={};editInitial=multi?{}:effectiveFields(one);$('editCategories').replaceChildren(...[...new Set([...Object.values(cats).filter(c=>!['Декор и предметы','Головные аксессуары'].includes(c)),'Головные уборы',...items.map(x=>x.baseCat==='Головные аксессуары'?'Головные уборы':x.baseCat==='Декор и предметы'?'Мебель':x.baseCat)])].sort().map(v=>new Option(v,v)));$('editSubcategories').replaceChildren(...[...new Set(items.map(x=>x.sub))].sort().map(v=>new Option(v,v)));for(const [key,label,type,max] of editDefs){const box=el('div','edit-field'+(['name','description','hidden'].includes(key)?' wide':'')),l=el('label','',label),input=document.createElement(type==='textarea'?'textarea':'input');input.id='editField-'+key;if(type!=='textarea')input.type=type;else input.rows=3;if(max)input.maxLength=max;if(key==='price')priceInput(input,editInitial[key]??null);if(key==='category')input.setAttribute('list','editCategories');if(key==='subcategory')input.setAttribute('list','editSubcategories');if(type==='checkbox')input.checked=multi?targets.every(x=>x.hidden):!!editInitial[key];else if(key!=='price')input.value=editInitial[key]??'';let apply=null;if(multi){apply=document.createElement('input');apply.type='checkbox';apply.setAttribute('aria-label','Изменить: '+label);l.prepend(apply);input.disabled=true;apply.onchange=()=>{input.disabled=!apply.checked}}l.htmlFor=input.id;if(key==='hidden'&&multi){const choice=el('label','edit-visibility-choice','Скрыть выбранные (снимите отметку, чтобы вернуть)');choice.htmlFor=input.id;choice.prepend(input);box.append(l,choice)}else if(key==='hidden'){l.append(input);box.append(l)}else box.append(l,input);editControls[key]={input,apply};$('editFields').append(box)}editorMsg('editStatus','');$('saveEdit').disabled=false;$('restoreEdit').disabled=false;if(!$('editDialog').open)$('editDialog').showModal();if(!multi){const image=await thumb(one);if(token===editGeneration&&image&&$('editDialog').open){const im=new Image();im.src=image;im.alt=one.name;$('editPreview').append(im)}}}
$('closeEdit').onclick=()=>{if(!editBusy)$('editDialog').close()};
$('editDialog').addEventListener('cancel',e=>{if(editBusy)e.preventDefault()});
async function saveEdits(restore=false){if(!editorMode||editBusy||!editing.length)return;const multi=editing.length>1,fields={};if(!restore){if(!$('editForm').reportValidity())return;for(const [key,c] of Object.entries(editControls)){if(multi&&!c.apply.checked)continue;let value;try{value=formValue(c.input,key)}catch(e){editorMsg('editStatus',e.message,true);return}if(multi||value!==editInitial[key])fields[key]=value}if(!Object.keys(fields).length){editorMsg('editStatus','Нет изменений');return}}else if(!confirm('Удалить все ручные изменения у '+editing.length+' предметов и вернуть исходные данные?'))return;const changes=editing.map(x=>({key:x.key,expected:communityItems[x.key]?.updatedAt||null,...(restore?{restore:true}:{fields})}));editBusy=true;refreshSelection();$('saveEdit').disabled=$('restoreEdit').disabled=true;editorMsg('editStatus','Сохранение в базе…');try{const names=Object.fromEntries(editing.map(x=>[x.key,x.name]));const d=await editorApi('edit-catalog',{changes,names});applyCatalogUpdate(d.updated);selectedKeys.clear();refreshSelection();render();$('editDialog').close();editorMsg('editorStatus','Сохранено: '+changes.length+'. Публичный каталог обновится при следующей загрузке (кэш до минуты).'+(d.logNotified===false?' Лог в Discord не отправлен.':''))}catch(e){editorMsg('editStatus',e.message,true);if(e.status===401){$('editDialog').close();disableEditor();showEditorLogin()}else if(e.status===409){try{await syncEditor();render();editorMsg('editStatus',e.message+' Закройте и откройте редактор заново.',true);$('editDialog').close();editorMsg('editorStatus',e.message,true)}catch{}}}finally{editBusy=false;$('saveEdit').disabled=$('restoreEdit').disabled=false;refreshSelection();render()}}
$('editForm').onsubmit=e=>{e.preventDefault();saveEdits(false)};$('restoreEdit').onclick=()=>saveEdits(true);
const editHistoryLabels={name:'Название',price:'Гос. цена',rarity:'Редкость',collection:'Коллекция',category:'Категория',subcategory:'Подкатегория',description:'Описание',hidden:'Скрыт'};
function historyValue(k,v){return v==null||v===''?'—':k==='price'?formatPrice(v):k==='hidden'?(v?'Да':'Нет'):String(v)}
function historyDiff(row){return Object.keys(editHistoryLabels).filter(k=>(row.before?.[k]??null)!==(row.after?.[k]??null))}
$('showEditHistory').onclick=async()=>{if(editing.length!==1)return;const token=editGeneration,key=editing[0].key;$('editHistory').hidden=false;$('editHistoryRows').textContent='Загрузка…';try{const d=await editorApi('item-history',undefined,'&key='+encodeURIComponent(key));if(token!==editGeneration)return;const rows=(d.history||[]).slice().reverse();$('editHistoryRows').replaceChildren(...rows.map((row,i)=>{const card=el('article','edit-history-row');card.append(el('strong','',({edit:'Редактирование',restore:'Восстановление',approve:'Одобрение',undo:'Отмена изменения'})[row.action]||row.action),el('p','muted',new Date(row.at).toLocaleString('ru-RU')));if(row.before!==undefined&&row.after!==undefined){for(const k of historyDiff(row)){const diff=el('div','edit-history-diff');diff.append(el('span','',editHistoryLabels[k]),el('del','',historyValue(k,row.before?.[k])),el('ins','',historyValue(k,row.after?.[k])));card.append(diff)}if(i===0&&row.action!=='undo'){const undo=el('button','', 'Отменить последнее изменение');undo.type='button';undo.onclick=async()=>{if(editBusy||!confirm('Вернуть состояние до последнего изменения?'))return;editBusy=true;undo.disabled=true;refreshSelection();try{const result=await editorApi('edit-catalog',{changes:[{key,expected:d.current?.updatedAt||null,undo:true,eventAt:row.at}],names:{[key]:editing[0]?.name||key}});applyCatalogUpdate(result.updated);$('editDialog').close();editorMsg('editorStatus','Последнее изменение отменено.');render()}catch(err){editorMsg('editStatus',err.message,true)}finally{editBusy=false;undo.disabled=false;refreshSelection()}};card.append(undo)}}else card.append(el('p','muted','Старое изменение: значения не сохранялись.'));return card}));if(!rows.length)$('editHistoryRows').textContent='История пока пуста.'}catch(e){if(token===editGeneration)$('editHistoryRows').textContent=e.message}};

let rareRepairRows=[],rareRepairBusy=false;
function rareRepairRefresh(){const n=rareRepairRows.filter(r=>r.check?.checked).length;$('rareRepairApply').disabled=rareRepairBusy||!n||n>50;$('rareRepairApply').textContent='Восстановить выбранные ('+n+')'}
async function rareRepairLoad(){
 const wrap=$('rareRepairRows');wrap.replaceChildren();rareRepairRows=[];rareRepairRefresh();editorMsg('rareRepairStatus','Проверка базы…');
 try{const result=await editorApi('rarity-repair-preview');if(!$('rareRepairDialog').open)return;
 rareRepairRows=result.rows||[];
 for(const row of rareRepairRows){const label=el('label','rare-repair-row'),check=document.createElement('input'),info=el('span');check.type='checkbox';check.onchange=rareRepairRefresh;row.check=check;info.append(el('strong','',row.name),el('small','muted',row.key+' · '+row.evidence.join(' · ')+(row.conflict?' · Противоречивые исходные данные':'')));label.append(check,info);wrap.append(label)}
 editorMsg('rareRepairStatus',rareRepairRows.length?'Найдено кандидатов: '+rareRepairRows.length:'Записей с подтверждающими данными не найдено.');rareRepairRefresh()
 }catch(err){editorMsg('rareRepairStatus',err.message,true)}
}
$('rareRepairOpen').onclick=()=>{if(!editorMode||editBusy)return;$('rareRepairDialog').showModal();rareRepairLoad()};
$('rareRepairClose').onclick=()=>{if(!rareRepairBusy)$('rareRepairDialog').close()};
$('rareRepairDialog').addEventListener('cancel',e=>{if(rareRepairBusy)e.preventDefault()});
$('rareRepairApply').onclick=async()=>{if(!editorMode||editBusy||rareRepairBusy)return;const rows=rareRepairRows.filter(r=>r.check?.checked);if(!rows.length||rows.length>50)return;if(!confirm('Изменить редкость на Rare у '+rows.length+' предметов?'))return;rareRepairBusy=editBusy=true;rareRepairRefresh();refreshSelection();for(const row of rareRepairRows)row.check.disabled=true;
 try{const result=await editorApi('edit-catalog',{changes:rows.map(r=>({key:r.key,expected:r.expected,fields:{rarity:'Rare'}})),names:Object.fromEntries(rows.map(r=>[r.key,r.name]))});applyCatalogUpdate(result.updated);render();await rareRepairLoad();editorMsg('editorStatus','Редкость Rare восстановлена: '+rows.length+(result.logNotified===false?' · Лог Discord не отправлен.':''))}
 catch(err){editorMsg('rareRepairStatus',err.message,true)}
 finally{rareRepairBusy=editBusy=false;for(const row of rareRepairRows)if(row.check)row.check.disabled=false;rareRepairRefresh();refreshSelection()}
};
