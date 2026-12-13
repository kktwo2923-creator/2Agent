import {test} from 'node:test';
import {strict as assert} from 'node:assert';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {setTimeout as pause} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';
import {createInterface} from 'node:readline';

const root = fileURLToPath(new URL('../src/android/app/src/main/assets/cores/',import.meta.url));
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
const cwd = mkdtempSync(join(tmpdir(),'twoagent-test-'));
process.on('exit',()=>rmSync(cwd,{recursive:true,force:true}));
const tool = id=>({type:'tool',id});
const model = {type:'model'};
const start = {type:'start',tools:[{name:'bash',description:'中文',parameters:{type:'object',required:['x']}}]};
const ids = ['一', '二😀', 'x\n"\r\u0000'];
const reply = {type:'reply',text:null,calls:ids.map((id,i)=>({name:['bash','__proto__','constructor'][i],id,arguments:'{}'}))};
const answer = {type:'reply',text:'',calls:[]};
const result = (id,text='')=>({type:'result',id,text});
for (const [exe,...args] of [['python3','-B','-s','-u',join(root,'freehand.py')],['node', join(root,'pi.mjs')]]) {
  function run(t) {
    const child=spawn(exe,args,{cwd,env:{PATH:process.env.PATH,HOME:cwd},stdio:'pipe'});
    t.after(()=>{if(child.exitCode===null) child.kill('SIGKILL')});
    const closed=once(child,'close');
    const events=[];
    let errors='';
    child.stderr.on('data',data=>errors+=data);
    const lines=createInterface({input:child.stdout,crlfDelay:Infinity});
    lines.on('line',line=>events.push(JSON.parse(line)));
    const send=o=>child.stdin.write(JSON.stringify(o)+'\n');
    const expect=async expected=>{
      for(let i=0;!events.length && i<300;i++) await pause(5);
      assert.deepEqual(events.shift(),expected);
    };
    async function finish(code){
      assert.deepEqual(await closed,[code,null]); // deliberately keep stdin open
      assert.equal(errors,'');
    }
    return {child,send,expect,events,finish};
  }
  test(exe+' interactive one model or tool at a time, no EOF needed',{timeout:12000}, async t=>{
    const {child,send,expect,events,finish}=run(t);
    const startBuf=Buffer.from(JSON.stringify(start)+'\r\n');
    const split=startBuf.indexOf('中')+1;
    child.stdin.write(startBuf.subarray(0,split));
    await pause(80); assert.deepEqual(events,[]);
    child.stdin.write(startBuf.subarray(split));
    await expect(model);
    for(let turn=0;turn<2;turn++) {
      send(reply);
      for (const id of ids){
        await expect(tool(id));
        await pause(35); assert.deepEqual(events,[]);
        send(result(id,'回执\r\n😀'));
      }
      await expect(model);
    }
    send(answer);
    await finish(0); assert.deepEqual(events,[{type:'done'}]);
  });
  test(exe+' mismatched result stops immediately',{timeout:5000},async t=>{
    const {send,expect,events,finish}=run(t);
    send(start); await expect(model); send(reply); await expect(tool(ids[0]));
    send(result(ids[1])); await finish(1);
    assert.equal(events.length,1);assert.equal(events[0].type,'error');assert.ok(events[0].message);
  });
  test(exe+' EOF while waiting for host',{timeout:5000},async t=>{
    const {send,expect,events,finish,child}=run(t);
    send(start); await expect(model); child.stdin.end(); await finish(1);
    assert.equal(events.length,1);assert.equal(events[0].type,'error');assert.ok(events[0].message);
  });
}
