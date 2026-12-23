/* Speech-to-text helpers (pure functions, tested in tests/stt.test.js). */
(function(){
  /* Proper 16 kHz conversion: windowed-sinc low-pass first, so sounds above 8 kHz cannot fold back into the voice range.
     (The old code just picked every n-th sample, which makes "s", "f", "sh" sounds turn into noise and words come out wrong.) */
  const Z=6,RES=256,TAB=(()=>{const n=2*Z*RES+1,h=new Float32Array(n);for(let i=0;i<n;i++){const x=(i/RES)-Z,a=Math.PI*x,s=x===0?1:Math.sin(a)/a;h[i]=s*(0.5+0.5*Math.cos(Math.PI*x/Z))}return h})();
  function resample16(x,rate){
    if(rate===16000)return x;
    const k=rate/16000,n=Math.floor(x.length/k),o=new Float32Array(n),hw=Math.ceil(Z*k);
    for(let i=0;i<n;i++){
      const c=i*k;let s=0,w=0;
      for(let j=Math.max(0,Math.ceil(c-hw));j<=Math.min(x.length-1,Math.floor(c+hw));j++){
        const u=(j-c)/k;if(u<=-Z||u>=Z)continue;
        const h=TAB[Math.round((u+Z)*RES)];s+=x[j]*h;w+=h;
      }
      o[i]=w?s/w:0;
    }
    return o;
  }
  const HALLU=/^\W*(thank you(?: so much| very much)?|thanks(?: for watching)?|thanks for watching|please subscribe|subscribe to my channel|you|bye|bye bye|okay|ok|hmm+|uh|um|so|the end|subtitles? by .*|transcribed by .*|amara\.org.*|www\..*|ধন্যবাদ|সাবটাইটেল.*|দেখার জন্য ধন্যবাদ)\W*$/i;
  /* Reads Whisper's verbose_json answer. Returns {text, lang, noSpeech, low, conf} */
  function judge(resp,speechMs){
    const text=String(resp.text||'').trim(),segs=resp.segments||[];
    let lp=0,ns=0,cr=0,n=0;
    segs.forEach(s=>{lp+=+s.avg_logprob||0;ns=Math.max(ns,+s.no_speech_prob||0);cr=Math.max(cr,+s.compression_ratio||0);n++});
    if(n)lp/=n;
    const conf=n?Math.max(0,Math.min(1,Math.exp(lp))):1;
    const silent=!text||(n&&ns>0.6&&lp<-0.8)||(HALLU.test(text)&&(speechMs<2200||ns>0.3));
    const low=!silent&&n>0&&(lp<-1.3||cr>2.4||(ns>0.5&&lp<-0.8));
    return{text,lang:String(resp.language||'').toLowerCase(),noSpeech:!!silent,low,conf};
  }
  /* A sentence that stops on a joining word was probably cut off: wait for the rest. */
  const INCOMPLETE=/(?:\b(?:and|but|or|so|because|if|then|to|of|the|a|an|with|for|about|my|your|that|which|when|while|is|are|was|from|into)|(?:আর|এবং|কিন্তু|যে|তাহলে|আমার|তোমার|জন্য|সাথে|যদি|থেকে|এবং))[\s,.…]*$|[,،:;-]\s*$/i;
  const incomplete=t=>INCOMPLETE.test(String(t||'').trim());
  /* Spelling hints for the recogniser: app names, the user's own words and the end of the conversation. Never changes what was said. */
  function vocab(user,recent){
    const base='Nova, YouTube, WhatsApp, Facebook, Instagram, TikTok, Google, Gmail, Chrome, Telegram, Messenger, Groq, Gemini, MrBeast, Sifat, Bangladesh, Dhaka';
    const mine=String(user||'').split(/[\n,;]+/).map(s=>s.trim()).filter(Boolean).slice(0,40).join(', ');
    const ctx=(recent||[]).slice(-2).map(s=>String(s||'').replace(/\s+/g,' ').slice(0,120)).join(' ');
    return (mine?mine+', ':'')+base+'. '+ctx;
  }
  window.novaStt={resample16,judge,incomplete,vocab,HALLU};
  if(typeof module!=='undefined')module.exports=window.novaStt;
})();
