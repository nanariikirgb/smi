const m=require('../lib/moderation');
module.exports=async function(req,res){
 res.setHeader('Access-Control-Allow-Origin','*');
 res.setHeader('Access-Control-Allow-Methods','GET, OPTIONS');
 res.setHeader('X-Content-Type-Options','nosniff');
 res.setHeader('Cache-Control','no-store');
 if(req.method==='OPTIONS')return res.status(204).end();
 if(req.method!=='GET'){res.setHeader('Allow','GET, OPTIONS');return res.status(405).json({error:'Требуется GET'})}
 try{
  const data=await m.publicCatalog();
  res.setHeader('Cache-Control','public, max-age=0, s-maxage=30, stale-while-revalidate=30');
  return res.status(200).json(data);
 }catch(e){console.warn('Public catalog unavailable',e?.service||'internal',e?.reason||'unexpected');return res.status(503).json({error:'Каталог временно недоступен'})}
};
