import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync, chmodSync } from 'node:fs';
import { resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
process.chdir(fileURLToPath(new URL('.', import.meta.url)));
const lock = JSON.parse(readFileSync('package-lock.json')).packages;
const out = resolve('../../src/android/app/src/main/assets/cores/pi.mjs');
const modules = ['@earendil-works/pi-agent-core','@earendil-works/pi-ai','@earendil-works/pi-schema', 'esbuild', '@esbuild/linux-arm64'];
for (const name of modules) {
  const {version,integrity} = lock['node_modules/'+name];
  const file = name.replace('@','').replace('/','-') + '-' + version + '.tgz';
  if ('sha512-'+createHash('sha512').update(readFileSync(file)).digest('base64') !== integrity) throw Error(name);
  const dir = 'node_modules/'+name;
  execFileSync('mkdir',['-p',dir]);
  execFileSync('tar',['xzf',file,'--strip-components=1','-C',dir]);
}
const license = readFileSync('pi.LICENSE','utf8');
if (createHash('sha256').update(license).digest('hex') !== '4780a6e9d4b2213784027092b8f305d49059728495fab1ddb93f3c6fb8b283c7') throw Error('pi LICENSE');
const typebox = readFileSync('node_modules/@earendil-works/pi-schema/THIRD_PARTY_NOTICES/typebox-LICENSE','utf8');
const {build} = await import('esbuild');
const result = await build({
  entryPoints: ['pi-entry.mjs'], outfile: out, platform:'node',target:'node22.19',format:'esm',
  bundle:true, minify:false, treeShaking:true, legalComments:'inline', metafile:true, write:false,
  banner:{js: `/*! @earendil-works/{pi-agent-core,pi-ai,pi-schema} 1.11.0 + host NDJSON adapter\n${license}\n\n${typebox}\n*/`},
  plugins:[{name:'only-pi-loop',setup(ctx) {
    ctx.onResolve({filter:/^@earendil-works\/pi-agent-core$/}, () => ({path:resolve('node_modules/@earendil-works/pi-agent-core/dist/agent-loop.js')}));
    ctx.onResolve({filter:/^@earendil-works\/pi-ai$/}, () => ({path:'utils',namespace:'pi-only'}));
    ctx.onLoad({filter:/.*/,namespace:'pi-only'}, () => ({
      resolveDir:resolve('node_modules/@earendil-works/pi-ai/dist/utils'),
      contents:['event-stream','transcript','validation','identity'].map(f => `export * from './${f}.js';`).join('\n'),
    }));
  }}],
});
const output = Object.values(result.metafile.outputs)[0];
if (!output.inputs['node_modules/@earendil-works/pi-agent-core/dist/agent-loop.js']?.bytesInOutput || output.imports.some(i=>i.path!=='node:readline')) throw Error('unexpected bundle graph');
writeFileSync('meta.json',JSON.stringify(result.metafile,null,2));
writeFileSync(out,result.outputFiles[0].contents); chmodSync(out,0o755);
console.log(output.imports,output.bytes,output.inputs['node_modules/@earendil-works/pi-agent-core/dist/agent-loop.js']);
