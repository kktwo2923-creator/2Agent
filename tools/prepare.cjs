// SPDX-License-Identifier: GPL-3.0-only
// Node.js >= 22.15. No npm install. Extract only named files with pinned SHA-256.
'use strict';
const fs=require('node:fs'), path=require('node:path'), z=require('node:zlib');
const {createHash}=require('node:crypto'),{execFileSync}=require('node:child_process');
const lock=require('./dependencies.json');
const root=path.resolve(__dirname,'..');process.chdir(root);
const cache=path.resolve(process.env.TWOAGENT_CACHE||'.cache/2agent');
const sha=b=>createHash('sha256').update(b).digest('hex');
function check(v,msg){if(!v)throw new Error(msg)}
function save(file,b,h){
 check(sha(b)===h,`Hash mismatch: ${file}`);
 const to=path.resolve(file);check(to.startsWith(root+path.sep),'Invalid output');
 fs.mkdirSync(path.dirname(to),{recursive:true});
 fs.writeFileSync(to+'.part',b);fs.renameSync(to+'.part',to);
}
function get(name,digest,urls){
 fs.mkdirSync(cache,{recursive:true});const f=path.join(cache,name);
 if(fs.existsSync(f)){let b=fs.readFileSync(f);check(sha(b)===digest,`Remove damaged cache entry ${f}`);return b}
 check(!process.argv.includes('--offline'),`Missing cached file: ${name}`);
 for(const url of urls){
  try{
   console.log(`Fetching ${name}`);
   execFileSync('curl',['-q','--proto','=https','--proto-redir','=https','-fsSL','--retry','2','--connect-timeout','15','--max-time','360','-o',f+'.part',url],{stdio:'inherit'});
   let b=fs.readFileSync(f+'.part');check(sha(b)===digest,`Untrusted bytes for ${name}`);fs.renameSync(f+'.part',f);return b;
  }catch(e){fs.rmSync(f+'.part',{force:true});console.warn(`Rejected or unavailable: ${name}`)}
 }
 throw new Error(`Cannot fetch ${name}. See BUILDING.md for offline mode.`);
}
function walkTar(gz,accept){
 const b=z.gunzipSync(gz,{maxOutputLength:150*1024*1024});let longName;
 for(let p=0;p+512<=b.length;){
  const field=(n,len)=>b.subarray(p+n,p+n+len).toString().split('\0')[0];
  let k=field(0,100),size=parseInt(field(124,12),8)||0,type=field(156,1),prefix=field(345,155);
  check(size>=0 && p+512+size<=b.length,'Broken tar');
  let bytes=b.subarray(p+512,p+512+size);p+=512+Math.ceil(size/512)*512;
  if(!k)continue;
  if(type==='L'){longName=bytes.toString().split('\0')[0];continue}
  if(type==='x'||type==='g')continue;
  k=(longName||((prefix?prefix+'/':'')+k)).replace(/^\.\//,'');longName=null;
  if(type==='0'||type==='')accept(k,bytes);
 }
}
// Stored ZIP, fixed timestamps, no filesystem metadata from the build machine.
function stored(rows){
 const items=[],index=[];let at=0;
 for(const [file,bytes]of rows){
  let n=Buffer.from(file),a=Buffer.alloc(30),c=Buffer.alloc(46);
  a.writeUInt32LE(0x04034b50);a.writeUInt16LE(20,4);a.writeUInt16LE(33,12);a.writeUInt32LE(z.crc32(bytes),14);
  a.writeUInt32LE(bytes.length,18);a.writeUInt32LE(bytes.length,22);a.writeUInt16LE(n.length,26);
  c.writeUInt32LE(0x02014b50);c.writeUInt16LE(0x314,4);a.copy(c,6,4);c.writeUInt32LE(0x01800000,38);c.writeUInt32LE(at,42);
  items.push(a,n,bytes);index.push(c,n);at+=a.length+n.length+bytes.length;
 }
 let end=Buffer.alloc(22),dir=Buffer.concat(index);end.writeUInt32LE(0x06054b50);end.writeUInt16LE(rows.length,8);end.writeUInt16LE(rows.length,10);
 end.writeUInt32LE(dir.length,12);end.writeUInt32LE(at,16);return Buffer.concat([...items,dir,end]);
}
const app='src/android/app/',assets=app+'src/main/assets/';
const py=new Map();
for(const {file,sha256,entries} of lock.alpine){
 const part=file.endsWith('.apk')?'main/aarch64':'releases/aarch64';
 const mirrors=['https://dl-cdn.alpinelinux.org/alpine','https://mirrors.aliyun.com/alpine'];
 const archive=get(file,sha256,mirrors.map(m=>`${m}/v3.21/${part}/${file}`));
 const want=new Map(entries.map(([n,t,h])=>[n,[t,h]]));
 walkTar(archive,(name,data)=>{
  const target=want.get(name);if(!target)return;
  const [dest,h]=target;check(sha(data)===h,`Invalid member ${name}`);
  if(dest.startsWith('python:'))py.set(dest.slice(7),Buffer.from(data));
  else {check(dest.startsWith(app),'Invalid path in lock');save(dest,data,h)}
  want.delete(name);
 });check(!want.size,`Missing entries in ${file}`);
}
save(assets+'agent-runtime/python312.zip',stored(lock.python.entries.map(n=>[n,py.get(n)])),lock.python.sha256);
save(assets+'phone/mcp.zip',stored(lock.mcp.entries.map(n=>[n,fs.readFileSync('tools/mcp/'+n)])),lock.mcp.sha256);
const vad=lock.vad;save(app+'libs/'+vad.file,get(vad.file,vad.sha256,[vad.url]),vad.sha256);
for (const key of lock.coreFiles) {
 check(sha(fs.readFileSync(key.path))===key.sha256,`Unexpected core file: ${key.path}`);
}
console.log(`2Agent: ${py.size} CPython entries, ${lock.alpine.length} archives, VAD, MCP and core checks passed.`);
