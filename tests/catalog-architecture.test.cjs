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
 for(const id of ['recentButton','casesOpen','view3d','editorStart'])assert.equal(typeof elements.get(id).onclick,'function',id);
});
