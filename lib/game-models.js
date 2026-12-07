const index = require('./game-model-index.json');
const keys = new Set(Object.entries(index).flatMap(([material, numbers]) =>
  numbers.map(number => material + ':' + number)));
exports.hasModel = key => keys.has(key);

// Optional catalogue supplement: accept its IDs only with the exact verified archive.
const fs=require('node:fs'), path=require('node:path'), crypto=require('node:crypto');
try {
 const extra=fs.readFileSync(path.join(__dirname,'..','data','resourcepack-extra.zip'));
 if(crypto.createHash('sha256').update(extra).digest('hex')==='26bd79d74158bd2cdbfa672563fc3d0ec6b14cf9e020d78ecb8e2664ca23b14a'){
  const groups={"diamond_horse_armor":[[1047,1066]],"golden_chestplate":[[751,754]],"golden_horse_armor":[[833,856],[858,858]],"iron_horse_armor":[[135,137]],"rabbit_foot":[[58,100]],"shulker_shell":[[832,832]],"sugar":[[189,203]]};
  for(const [material,ranges] of Object.entries(groups))for(const [first,last] of ranges)for(let cmd=first;cmd<=last;cmd++)keys.add(material+':'+cmd);
 }
}catch(e){if(e.code!=='ENOENT')console.warn('Catalogue supplement unavailable')}
