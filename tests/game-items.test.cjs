// Run with Node >= 20 and Redis 7 (redis-server and redis-cli on PATH).
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { execFile, spawn } = require('node:child_process');
const { once } = require('node:events');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { promisify } = require('node:util');

const exec = promisify(execFile);
// Keep integration scenarios independent of frequently updated production resource packs.
// Only metadata and model index are fixtures; the real API, Redis, validation and moderation run unchanged.
function fixture(modulePath, exports) {
  const filename = require.resolve(modulePath);
  require.cache[filename] = {id:filename,filename,loaded:true,exports};
}
fixture('../lib/game-model-index.json', {paper:[1,2,4,6,99],golden_chestplate:[633],emerald:[10],sugar:[80]});
fixture('../data/custom-items.json', {items:[
  {material:'GOLDEN_CHESTPLATE',customModelData:633,name:'Куртка',price:125000,rarity:'Event'},
  {material:'SUGAR',customModelData:80,name:'Фигурка'}
]});
fixture('../data/catalog-extra.json', {'vehicle-stats':[{item:'minecraft:emerald',cmd:10,name:'Автомобиль',price:50000,rarity:'Rare'}],rewards:{}});
fixture('../data/inspector-import.json',{schema:1,source:null});
const ingest = require('../api/game-items');
const admin = require('../api/admin');
const publicCatalog = require('../api/catalog');
const origin = 'https://smi-pearl.vercel.app';
const redisUrl = 'https://redis.invalid';
const modToken = 'local-test-only-01234567890123456789';

async function startRedis(t) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'smi-game-items-'));
  const socket = path.join(dir, 'redis.sock');
  t.after(() => fs.rm(dir, { recursive: true, force: true }));
  const child = spawn('redis-server', [
    '--dir', dir, '--port', '0', '--unixsocket', socket,
    '--save', '', '--appendonly', 'no', '--loglevel', 'warning',
  ], { stdio: 'ignore' });
  await once(child, 'spawn');
  const exited = once(child, 'exit');
  t.after(async () => {
    child.kill('SIGTERM');
    await exited;
  });
  const command = async args => {
    const { stdout } = await exec('redis-cli', ['-s', socket, '--json', ...args.map(String)]);
    return JSON.parse(stdout);
  };
  for (let attempt = 0; attempt < 100; attempt++) {
    try { if (await command(['PING']) === 'PONG') return command; } catch (error) {
      if (error.code === 'ENOENT' || child.exitCode !== null) throw error;
    }
    await delay(25);
  }
  throw new Error('Test Redis did not start');
}

async function invoke(handler, { method = 'POST', query = {}, headers, body }) {
  const res = {
    statusCode: 200,
    headers: {},
    setHeader(key, value) { this.headers[key.toLowerCase()] = value; },
    status(code) { this.statusCode = code; return this; },
    json(value) { this.body = value; return this; },
  };
  await handler({ method, query, headers, body }, res);
  return res;
}

const item = (customModelData, fields = {}) => ({
  material: 'paper', customModelData, name: 'Образец ' + customModelData,
  rarity: 'Rare', price: 125000, ...fields,
});

function upload(items, token = modToken) {
  return invoke(ingest, {
    headers: { 'x-rpm-submission': 'manual', authorization: 'Bearer ' + token, 'content-type': 'application/json' },
    body: { items },
  });
}

test('game observations and moderation share the existing catalogue and Redis', async t => {
  const redis = await startRedis(t);
  Object.assign(process.env, {
    RPM_ARCHIVE_TOKEN: modToken, ADMIN_PASSWORD: 'local-test-admin-password',
    UPSTASH_REDIS_REST_URL: redisUrl, UPSTASH_REDIS_REST_TOKEN: 'test-redis',
    GITHUB_CONTENTS_TOKEN: 'test-github',
  });
  let community = { version: 1, items: { 'paper:99': { name: 'Известная модель' } }, history: {} };
  let revision = 1, loseCommitResponse = false, redisOffline = false;
  let githubReads=0;
  const live=async()=>JSON.parse(await redis(['GET','smi:moderation:v1:catalog:v2:document']));
  const calls = [];
  const reply = (body, status = 200) => Response.json(body, { status });
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    const target = new URL(url);
    if (target.origin === redisUrl) {
      assert.equal(options.headers.Authorization, 'Bearer test-redis');
      if (redisOffline) return reply({ error: 'offline' }, 503);
      const cmd = JSON.parse(options.body);
      calls.push(cmd);
      const result = await redis(cmd);
      if (loseCommitResponse && cmd[0] === 'EVAL' && JSON.stringify(cmd).includes('Образец 4')) {
        loseCommitResponse = false;
        throw Error('Simulated lost Redis acknowledgement');
      }
      return reply({ result });
    }
    assert.equal(target.origin, 'https://api.github.com');
    assert.equal(target.pathname, '/repos/nanariikirgb/smi/contents/data/community-items.json');
    assert.equal(options.headers.Authorization, 'Bearer test-github');
    if (options.method === 'GET') {
      githubReads++; return reply({ sha: String(revision), content: Buffer.from(JSON.stringify(community)).toString('base64') });
    }
    assert.fail('GitHub must never receive catalog writes after migration');
  });
  function moderate(action, { method = 'GET', body, cookie = '', query = {} } = {}) {
    return invoke(admin, { method, query: { action, ...query }, headers: { cookie, origin, 'content-type': 'application/json' }, body });
  }

  await t.test('ingestion and moderation use separate credentials', async () => {
    assert.equal((await upload([item(1)], 'incorrect')).statusCode, 401);
    assert.equal((await moderate('game-list')).statusCode, 401);
    assert.equal((await moderate('game-reject', { method: 'POST', body: { id: '1' } })).statusCode, 401);
    assert.equal((await redis(['DBSIZE'])), 0);
  });
  const login = await moderate('login', { method: 'POST', body: { password: process.env.ADMIN_PASSWORD } });
  assert.equal(login.statusCode, 200);
  const cookie = login.headers['set-cookie'].split(';')[0];
  const list = async (mode = 'pending') => {
    const res = await moderate('game-list', { cookie, query: { mode } });
    assert.equal(res.statusCode, 200, JSON.stringify(res.body));
    return res.body;
  };

  await t.test('an invalid member rejects the entire batch', async () => {
    for (const extra of [{ owner: 'private' }, { lore: ['owner: private'] }, { rarity: 'private text' }, { price: -1 }]) {
      assert.equal((await upload([item(1), item(2, extra)])).statusCode, 400);
    }
    const oversized = await upload(Array.from({ length: 33 }, (_, i) => item(i + 1)));
    assert.ok([400, 413].includes(oversized.statusCode));
    assert.equal((await list()).total, 0);
  });

  await t.test('old automatic clients and non-catalog objects cannot publish', async () => {
    const old = await invoke(ingest, {headers: {authorization: 'Bearer ' + modToken, 'content-type': 'application/json'}, body: {items: [item(1)]}});
    assert.equal(old.statusCode, 409);
    const ignored = await upload([item(1, {material:'stone'}), item(2147483647, {name:'Неизвестная модель'})]);
    assert.equal(ignored.body.skipped, 2);
    assert.equal(ignored.body.published, 0);
    assert.equal(revision, 1);
  });

  await t.test('concurrent batches queue once, skip known names and require approval', async () => {
    const items = [item(633, {material:'golden_chestplate'}), item(10, {material:'emerald'}),
      item(80, {material:'sugar',price:null,rarity:''}), item(99, {price:null,rarity:''}), item(1), item(2)];
    const replies = await Promise.all([upload(items), upload(items)]);
    for (const response of replies) {
      assert.equal(response.statusCode, 200);
      assert.equal(response.body.processed, 6);
      assert.equal(response.body.published, 0);
    }
    assert.equal(revision, 1);
    const pending = await list();
    assert.equal(pending.total, 2);
    assert.equal((await list('history')).total, 0);
    const first = pending.rows.find(r => r.key === 'paper:1');
    const approved = await moderate('game-approve', {method:'POST', cookie, body:{
      id:first.id, name:first.name, price:first.suggestedPrice, rarity:first.suggestedRarity
    }});
    assert.equal(approved.statusCode, 200, JSON.stringify(approved.body));
    assert.equal(revision, 1);
    assert.equal((await live()).items['paper:1'].name, item(1).name);
    assert.equal((await live()).items['paper:2'], undefined);
    assert.equal((await live()).items['paper:99'].name, 'Известная модель');
    assert.equal((await list()).total, 1);
    assert.equal((await list('history')).total, 1);
    const second = (await list()).rows[0];
    assert.equal((await moderate('game-reject', {method:'POST', cookie, body:{id:second.id,reason:'Проверка'}})).statusCode,200);
    await upload([item(1, {name:'Другое название'}),item(2)]);
    assert.equal((await list()).total,0);
    assert.equal(revision,1);
  });

  await t.test('lost acknowledgement keeps a queued batch idempotent', async () => {
    redisOffline = true;
    assert.equal((await upload([item(4)])).statusCode,503);
    redisOffline = false;
    loseCommitResponse = true;
    assert.equal((await upload([item(4)])).statusCode,503);
    assert.equal(loseCommitResponse,false);
    assert.equal((await upload([item(4)])).body.processed,1);
    assert.equal(revision,1);
    assert.equal((await list()).total,1);
    assert.equal((await list('history')).total,2);
  });
  await t.test('1.3 cache rows preserve collections and enrich an existing name on approval', async () => {
    const cached = [item(1, {name:'', collection:'Old Style', price:0}), item(6, {collection:''})];
    const sent = await upload(cached);
    assert.equal(sent.statusCode, 200);
    assert.equal(sent.body.processed, 2);
    const row = (await list()).rows.find(r => r.collection === 'Old Style');
    assert.equal(row.name, item(1).name);
    const res = await moderate('game-approve', {method:'POST', cookie, body:{
      id:row.id, name:row.name, price:row.suggestedPrice, rarity:row.suggestedRarity
    }});
    assert.equal(res.statusCode, 200);
    const updated=(await live()).items['paper:1'];
    assert.equal(updated.collection, 'Old Style');
    assert.ok(updated.addedAt);
    const firstAdded=updated.addedAt;
    const edit=await moderate('edit-catalog',{method:'POST',cookie,body:{changes:[{key:'paper:1',expected:updated.updatedAt,fields:{description:'Проверка'}}]}});
    assert.equal(edit.statusCode,200);
    assert.equal((await live()).items['paper:1'].addedAt,firstAdded);
    assert.equal((await live()).items['paper:1'].price, 125000);
  });

  await t.test('new rarity tags are accepted, missing rarity can be filled without overwriting a name or existing rarity', async () => {
    const validator = require('../lib/game-items').validateBatch;
    for(const [rarity,expected] of [['Rare','Rare'],['Premium','Rare'],['Uncommon','Uncommon']])assert.equal(validator({items:[item(99,{rarity})]})[0].suggestedRarity,expected);
    for (const rarity of ['Ultra','Collab','Collection']) {
      assert.equal(validator({items:[item(99,{name:'',price:null,rarity})]})[0].suggestedRarity,rarity);
    }
    const sent=await upload([item(99,{name:'',price:null,rarity:'Ultra'})]);
    assert.equal(sent.statusCode,200);
    const row=(await list()).rows.find(r=>r.key==='paper:99'&&r.suggestedRarity==='Ultra');
    assert.ok(row);
    const res=await moderate('game-approve',{method:'POST',cookie,body:{id:row.id,name:row.name,price:null,rarity:'Ultra'}});
    assert.equal(res.statusCode,200);
    assert.equal((await live()).items['paper:99'].name,'Известная модель');
    assert.equal((await live()).items['paper:99'].rarity,'Ultra');
    assert.equal((await upload([item(99,{name:'',price:null,rarity:'Collab'})])).body.queued,0);
    const published=await invoke(publicCatalog,{method:'GET',headers:{}});
    assert.equal(published.statusCode,200);
    assert.equal(published.headers['access-control-allow-origin'],'*');
    assert.equal(published.body.items['paper:99'].name,'Известная модель');
    assert.equal(published.body.items['paper:99'].sourceId,undefined);
    assert.equal(published.body.history,undefined);
    assert.ok(githubReads>=1);
    assert.equal(revision,1);
  });

  await t.test('case visibility is authenticated, persisted and public without changing case data',async()=>{
    const id=require('../data/cases.json').find(c=>c.rewards?.length).id;
    assert.equal((await moderate('case-visibility',{method:'POST',body:{id,hidden:true}})).statusCode,401);
    assert.equal((await moderate('case-visibility',{method:'POST',cookie,body:{id:'unknown',hidden:true}})).statusCode,400);
    const hide=await moderate('case-visibility',{method:'POST',cookie,body:{id,hidden:true}});assert.equal(hide.statusCode,200,JSON.stringify(hide.body));
    assert.ok(hide.body.hiddenCases.includes(id));const publicData=await invoke(publicCatalog,{method:'GET',headers:{}});assert.ok(publicData.body.hiddenCases.includes(id));assert.equal(publicData.body.history,undefined);
    const show=await moderate('case-visibility',{method:'POST',cookie,body:{id,hidden:false}});assert.equal(show.statusCode,200);assert.ok(!show.body.hiddenCases.includes(id));
  });
  await t.test('category visibility is authenticated, independently persisted and reversible',async()=>{
    const category='Мебель',before=(await live()).items;
    assert.equal((await moderate('category-visibility',{method:'POST',body:{category,hidden:true}})).statusCode,401);
    assert.equal((await moderate('category-visibility',{method:'POST',cookie,body:{category:'',hidden:true}})).statusCode,400);
    assert.equal((await moderate('category-visibility',{method:'POST',cookie,body:{category,hidden:'true'}})).statusCode,400);
    const hide=await moderate('category-visibility',{method:'POST',cookie,body:{category,hidden:true}});
    assert.equal(hide.statusCode,200);assert.ok(hide.body.hiddenCategories.includes(category));
    const publicData=await invoke(publicCatalog,{method:'GET',headers:{}});
    assert.ok(publicData.body.hiddenCategories.includes(category));
    assert.deepEqual((await live()).items,before);
    const show=await moderate('category-visibility',{method:'POST',cookie,body:{category,hidden:false}});
    assert.equal(show.statusCode,200);assert.ok(!show.body.hiddenCategories.includes(category));
    assert.deepEqual((await live()).items,before);
  });
  await t.test('recent edit history includes values and undo checks revisions',async()=>{
    const key='paper:1',before=(await live()).items[key];
    const edit=await moderate('edit-catalog',{method:'POST',cookie,body:{changes:[{key,expected:before.updatedAt,fields:{description:'Undo test'}}]}});assert.equal(edit.statusCode,200,JSON.stringify(edit.body));
    const hist=await moderate('item-history',{cookie,query:{key}});const event=hist.body.history.at(-1);
    assert.equal(event.before.description,before.description);assert.equal(event.after.description,'Undo test');
    const stale=await moderate('edit-catalog',{method:'POST',cookie,body:{changes:[{key,expected:before.updatedAt,undo:true,eventAt:event.at}]}});assert.equal(stale.statusCode,409);
    const undo=await moderate('edit-catalog',{method:'POST',cookie,body:{changes:[{key,expected:hist.body.current.updatedAt,undo:true,eventAt:event.at}]}});assert.equal(undo.statusCode,200,JSON.stringify(undo.body));assert.equal((await live()).items[key].description,before.description);
  });
  await t.test('missing-field filter counts across moderation queue',async()=>{
    const result=await moderate('game-list',{cookie,query:{mode:'pending',missing:'collection'}});assert.equal(result.statusCode,200,JSON.stringify(result.body));assert.ok(result.body.rows.every(r=>!r.collection));
  });

  await t.test('Rare repair detects evidence but leaves true Uncommon alone',async()=>{
    const {candidates}=require('../lib/rarity-repair');
    const rows=candidates({items:{'paper:1':{rarity:'Uncommon'},'paper:2':{rarity:'Uncommon'},'paper:4':{rarity:'Uncommon'},'paper:6':{rarity:'Rare'}},history:{'paper:4':[{before:{rarity:'Premium'},after:{rarity:'Uncommon'}}]}},{items:{'paper:1':{rarity:'Rare'},'paper:2':{rarity:'Uncommon'}}},new Map());
    assert.deepEqual(rows.map(r=>r.key).sort(),['paper:1','paper:4']);
    assert.equal((await moderate('rarity-repair-preview')).statusCode,401);
    assert.equal((await moderate('rarity-repair-preview',{cookie})).statusCode,200);
  });

  await t.test('malformed moderation requests are rejected without touching data',async()=>{
    const before=await live();
    assert.equal((await moderate('login',{method:'POST',body:'null'})).statusCode,400);
    assert.equal((await moderate('edit-catalog',{method:'POST',cookie,body:'[]'})).statusCode,400);
    assert.equal((await moderate('edit-catalog',{method:'POST',cookie,body:{changes:[]}})).statusCode,400);
    assert.deepEqual(await live(),before);
  });

});
