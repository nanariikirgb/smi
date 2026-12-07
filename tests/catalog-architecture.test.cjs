const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const vm=require('node:vm');
const root=path.resolve(__dirname,'..');
const read=p=>fs.readFileSync(path.join(root,p),'utf8');
const html=read('index.html');
const scripts=[...html.matchAll(/<script src="(js\/[^"]+)"><\/script>/g)].map(m=>m[1]);
test('catalog assets exist, have valid syntax and load in dependency order',()=>{
 assert.equal(scripts.length,11);
 assert.equal(new Set(scripts).size,scripts.length);
 assert.equal(scripts[0],'js/core.js');
 assert.equal(scripts.at(-1),'js/main.js');
 assert.match(html,/<link rel="stylesheet" href="css\/style.css">/);
 assert.ok(read('css/style.css').length>1000);
 assert.doesNotMatch(html,/<script\s*>|<style\s*>/);
 const elements=new Map([...html.matchAll(/\bid="([^"]+)"/g)].map(m=>[m[1],{
  addEventListener(){},setAttribute(){},classList:{toggle(){},add(){},remove(){}}
 }]));
 const location={origin:'https://smi-pearl.vercel.app',hostname:'smi-pearl.vercel.app',search:'?adminPreview=1'};
 const context=vm.createContext({document:{getElementById:id=>{assert.ok(elements.has(id),'Missing DOM element: '+id);return elements.get(id)},addEventListener(){}},location,URLSearchParams,console,window:{parent:{location}},fetch(){throw Error('Unexpected network during startup')}});
 for(const script of scripts)new vm.Script(read(script),{filename:script}).runInContext(context);
 assert.equal(typeof context.window.archiveAdminPreview,'function');
 for(const name of ['boot','render','modelPreview','openEditor','loadCases','setupSuggestion','getMetadata','openModelViewer','drawNative'])assert.equal(typeof vm.runInContext(name,context),'function',name);
 for(const id of ['recentButton','casesOpen','view3d','editorStart','bulkHide','bulkShow'])assert.equal(typeof elements.get(id).onclick,'function',id);
 vm.runInContext("items=[{key:'paper:1',hidden:false,autoHidden:false},{key:'paper:2',hidden:false,autoHidden:false},{key:'paper:3',hidden:true,autoHidden:false},{key:'paper:4',hidden:false,autoHidden:true}]; selectedKeys=new Set(items.map(x=>x.key));",context);
 assert.equal(vm.runInContext("visibilityTargets(true).map(x=>x.key).join(',')",context),'paper:1,paper:2');
 assert.equal(vm.runInContext("visibilityTargets(false).map(x=>x.key).join(',')",context),'paper:3');
 vm.runInContext("refreshSelection()",context);
 assert.equal(elements.get('selectionCount').textContent,'Выбрано: 4');
 assert.equal(elements.get('bulkHide').textContent,'Скрыть (2)');
 assert.equal(elements.get('bulkShow').textContent,'Вернуть (1)');
});
