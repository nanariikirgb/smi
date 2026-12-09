

let casesData=null,casesPromise=null,caseActive=null,casePage=0,caseEpoch=0,caseObserver=null;
const CASE_PAGE_SIZE=48;
let hiddenCaseIds=new Set(),caseVisibilityBusy=false,caseListEpoch=0;
const caseTextureCache=new Map();
function caseRows(data){if(!Array.isArray(data))throw Error('Некорректная база кейсов');return data.filter(c=>c&&typeof c.id==='string'&&typeof c.name==='string'&&Array.isArray(c.rewards)&&c.rewards.length)}
function loadCases(){if(casesData)return Promise.resolve(casesData);if(!casesPromise)casesPromise=getMetadata('data/cases.json').then(d=>{casesData=caseRows(d);return casesData}).catch(e=>{casesPromise=null;throw e});return casesPromise}
function caseModelKey(r){const mat=ns(r.item).toLowerCase();return /^[a-z0-9_]+$/.test(mat)&&Number.isSafeInteger(r.cmd)?mat+':'+r.cmd:null}
async function caseImage(r){const key=caseModelKey(r);if(key){const model=modelIndex.get(key);if(model){const png=await thumb(model);if(png)return png}if(prebuilt?.keys.has(key)){const png=await loadStaticThumb(key);if(png)return png}return ''}
const mat=ns(r.item).toLowerCase();if(!/^[a-z0-9_]+$/.test(mat)||mat==='player_head')return '';if(!caseTextureCache.has(mat)){const task=(async()=>{await unpackLazy();for(const type of ['item','block']){const im=await loadTexture(root+'textures/'+type+'/'+mat+'.png');if(im){const c=document.createElement('canvas');c.width=im.width;c.height=im.height;c.getContext('2d').drawImage(im,0,0);return c.toDataURL()}}return ''})().catch(()=> '');caseTextureCache.set(mat,task)}return caseTextureCache.get(mat)}
function setCaseImage(target,r,epoch){caseImage(r).then(url=>{if(epoch!==caseEpoch||!$('casesDialog').open||!target.isConnected)return;if(!url){target.textContent='Нет превью';return}const im=new Image();im.alt=r.name||'Модель предмета';im.decoding='async';im.onerror=()=>{target.textContent='Нет превью'};im.src=url;target.replaceChildren(im)}).catch(()=>{if(epoch===caseEpoch&&target.isConnected)target.textContent='Нет превью'})}
function availableCases(){return (casesData||[]).filter(c=>editorMode||!hiddenCaseIds.has(c.id))}
function renderCaseList(){
 const rows=availableCases(),epoch=++caseListEpoch;
 $('caseCount').textContent='Кейсов: '+rows.length+(editorMode?' · Скрыто: '+rows.filter(c=>hiddenCaseIds.has(c.id)).length:'');
 $('caseList').replaceChildren(...rows.map(c=>{
  const b=el('button','case-choice'),pic=el('span','case-list-icon','◇'),label=el('span','case-list-name',c.name);
  b.type='button';b.setAttribute('aria-pressed',String(caseActive?.id===c.id));b.dataset.hidden=String(hiddenCaseIds.has(c.id));b.append(pic,label,el('small','',String(c.rewards.length)));
  if(hiddenCaseIds.has(c.id))label.append(el('small','case-hidden-label','Скрыт'));
  b.onclick=()=>selectCase(c);
  caseImage(c.icon||{}).then(url=>{if(epoch!==caseListEpoch||!pic.isConnected||!url)return;const im=new Image();im.src=url;im.alt='';im.loading='lazy';pic.replaceChildren(im)}).catch(()=>{});
  return b
 }));
 if(!rows.length)$('caseList').append(el('p','muted','Нет доступных кейсов'));
}
function selectCase(c,track=true){caseActive=c;casePage=0;$('caseEmpty').hidden=true;$('caseSelected').hidden=false;$('caseTitle').textContent=c.name;renderCaseList();renderCaseRewards()}
function syncCaseSelection(){const rows=availableCases();if(!rows.length){caseActive=null;$('caseEmpty').hidden=false;$('caseSelected').hidden=true;renderCaseList();return}selectCase(rows.find(c=>c.id===caseActive?.id)||rows[0])}
function renderCaseRewards(){if(!caseActive)return;const epoch=++caseEpoch;if(caseObserver)caseObserver.disconnect();const rows=caseActive.rewards,pages=Math.max(1,Math.ceil(rows.length/CASE_PAGE_SIZE));casePage=Math.max(0,Math.min(casePage,pages-1));$('caseRewardCount').textContent='Предметов: '+rows.length;$('caseVisibility').hidden=!editorMode;$('caseVisibility').disabled=caseVisibilityBusy;$('caseVisibility').textContent=hiddenCaseIds.has(caseActive.id)?'Вернуть кейс':'Скрыть кейс';$('caseHiddenNotice').hidden=!editorMode||!hiddenCaseIds.has(caseActive.id);$('casePage').textContent=(casePage+1)+' / '+pages;$('casePrev').disabled=casePage===0;$('caseNext').disabled=casePage+1>=pages;$('casePager').hidden=pages<=1;$('caseIcon').textContent='◇';setCaseImage($('caseIcon'),{...caseActive.icon,name:caseActive.name},epoch);
const grid=$('caseRewardGrid');grid.replaceChildren();const pending=new Map();for(const r of rows.slice(casePage*CASE_PAGE_SIZE,(casePage+1)*CASE_PAGE_SIZE)){const card=el('article','case-reward'),image=el('div','case-reward-image','◇');card.append(image,el('div','case-reward-name',r.name||'Без названия'));if(r.rewardTier)card.append(el('span','case-tier','Категория награды: '+r.rewardTier));if(Number(r.count)>1)card.append(el('p','case-count','Количество: '+r.count));grid.append(card);pending.set(image,r)}
if(!rows.length)grid.append(el('p','muted','Предметы не найдены'));if(typeof IntersectionObserver==='function'){const observer=new IntersectionObserver(entries=>{if(epoch!==caseEpoch)return;for(const e of entries){if(!e.isIntersecting)continue;observer.unobserve(e.target);const r=pending.get(e.target);if(r)setCaseImage(e.target,r,epoch);pending.delete(e.target)}},{root:$('casesDialog'),rootMargin:'160px'});caseObserver=observer;for(const target of pending.keys())observer.observe(target)}else for(const [target,r] of pending)setCaseImage(target,r,epoch)}
$('casesOpen').onclick=async()=>{$('casesDialog').showModal();$('caseStatus').textContent='Загрузка списка кейсов…';try{await loadCases();const visibility=editorMode?await editorApi('catalog'):await getMetadata('data/community-items.json',{items:{}});hiddenCaseIds=new Set(visibility.hiddenCases||[]);if(!$('casesDialog').open)return;$('caseStatus').textContent=communityStale&&!editorMode?'Показана сохранённая видимость кейсов.':'';syncCaseSelection()}catch(e){$('caseStatus').textContent='Не удалось загрузить кейсы: '+e.message}};
$('casesClose').onclick=()=>$('casesDialog').close();$('casesDialog').addEventListener('close',()=>{caseEpoch++;caseObserver?.disconnect()});$('caseVisibility').onclick=async()=>{if(!editorMode||!caseActive||caseVisibilityBusy)return;caseVisibilityBusy=true;const id=caseActive.id;$('caseVisibility').disabled=true;try{const result=await editorApi('case-visibility',{id,hidden:!hiddenCaseIds.has(id)});hiddenCaseIds=new Set(result.hiddenCases||[]);$('caseStatus').textContent='Видимость сохранена. Публичный кэш обновится в течение минуты.';syncCaseSelection()}catch(e){$('caseStatus').textContent=e.message}finally{caseVisibilityBusy=false;$('caseVisibility').disabled=false}};$('casePrev').onclick=()=>{casePage--;renderCaseRewards()};$('caseNext').onclick=()=>{casePage++;renderCaseRewards()};


