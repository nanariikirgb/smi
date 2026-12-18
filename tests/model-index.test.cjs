const test=require('node:test');
const assert=require('node:assert/strict');
const handler=require('../api/catalog');
const {hasModel}=require('../lib/game-models');
const index=require('../lib/game-model-index.json');
test('public index shares source with server validation and does not require Redis',async()=>{
 const res={headers:{},setHeader(k,v){this.headers[k]=v},status(code){this.code=code;return this},send(body){this.body=body;return this}};
 await handler({method:'GET',query:{models:'1'}},res);
 assert.equal(res.code,200);
 assert.match(res.headers['Content-Type'],/^text\/plain/);
 const [magic,...keys]=res.body.trimEnd().split('\n');
 assert.equal(magic,'RPM-ARCHIVE-MODELS/1');
 assert.equal(keys.length,Object.values(index).reduce((a,b)=>a+b.length,0));
 assert.equal(new Set(keys).size,keys.length);
 assert.ok(keys.every(hasModel));
 assert.ok(keys.includes('diamond_horse_armor:1047'));
 assert.ok(keys.includes('iron_leggings:1'));
});
