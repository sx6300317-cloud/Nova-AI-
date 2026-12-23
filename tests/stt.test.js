global.window=global;const S=require('../app/src/main/assets/www/stt.js');let bad=0;const t=(n,c)=>{console.log(c?'ok  ':'FAIL',n);if(!c)bad++};
// 1. resampler: a 3 kHz voice tone must survive, a 21 kHz tone (above 8 kHz) must not fold into the band
const R=48000,N=R*1,tone=(f)=>Float32Array.from({length:N},(_,i)=>Math.sin(2*Math.PI*f*i/R));
const rms=a=>Math.sqrt(a.reduce((s,v)=>s+v*v,0)/a.length);
const naive=(x,rate)=>{const k=rate/16000,len=Math.floor(x.length/k),o=new Float32Array(len);for(let i=0;i<len;i++)o[i]=x[Math.floor(i*k)];return o};
const keep=rms(S.resample16(tone(3000),R)),alias=rms(S.resample16(tone(21000),R)),aliasOld=rms(naive(tone(21000),R));
console.log('  3k kept',keep.toFixed(2),'| 21k new',alias.toFixed(3),'old',aliasOld.toFixed(2));
t('voice band kept',keep>0.6);t('aliasing removed (new << old)',alias<0.1&&aliasOld>0.5);
// 2. judging Whisper output
const seg=(lp,ns,cr)=>({segments:[{avg_logprob:lp,no_speech_prob:ns,compression_ratio:cr||1.2}]});
let j=S.judge({text:'Open YouTube and play Tum Hi Ho',...seg(-0.2,0.02)},3000);t('good sentence accepted',!j.noSpeech&&!j.low&&j.conf>0.7);
j=S.judge({text:'Thank you.',...seg(-0.5,0.4)},900);t('hallucination on short noise ignored',j.noSpeech);
j=S.judge({text:'Thank you for the help with my homework',...seg(-0.3,0.02)},3000);t('real sentence starting with thank you kept',!j.noSpeech);
j=S.judge({text:'blah blah',...seg(-1.6,0.1)},2500);t('low confidence flagged',j.low&&!j.noSpeech);
j=S.judge({text:'',segments:[]},2000);t('empty is silence',j.noSpeech);
j=S.judge({text:'আমি ইউটিউব খুলতে চাই',language:'Bengali',...seg(-0.25,0.01)},3000);t('bengali accepted',!j.noSpeech&&!j.low&&j.lang==='bengali');
// 3. incomplete sentences
['open youtube and','what is the','আমাকে বলো আর','call my friend,','I want to'].forEach(s=>t('incomplete: '+s,S.incomplete(s)));
['open youtube','what is the weather today','আমি ভালো আছি','who made you?'].forEach(s=>t('complete: '+s,!S.incomplete(s)));
// 4. vocabulary hint
const v=S.vocab('Tanvir\nRafiq, Zahid',['write a python script','use asyncio gather']);t('vocab has user words, apps, context',/Tanvir/.test(v)&&/YouTube/.test(v)&&/asyncio/.test(v));
process.exit(bad?1:0);
