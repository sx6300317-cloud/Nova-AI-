/* A small on-device voiceprint (no internet, no model download).
   It averages the spectral shape of your voice (MFCC mean and spread) over what you say in Voice setup,
   and later compares new speech to it. It is a convenience check, not a security lock. */
(function(){
  const NF=26,NC=13,N=512,HOP=160,WIN=400,R=16000;
  function resample(x,rate){
    if(rate===R)return x;const k=rate/R,n=Math.floor(x.length/k),o=new Float32Array(n);
    for(let i=0;i<n;i++){const a=i*k,b=Math.min(x.length,(i+1)*k);let s=0,c=0;for(let j=Math.floor(a);j<b;j++){s+=x[j];c++}o[i]=c?s/c:0}
    return o;
  }
  function fft(re,im){
    const n=re.length;
    for(let i=1,j=0;i<n;i++){let bit=n>>1;for(;j&bit;bit>>=1)j^=bit;j^=bit;if(i<j){let t=re[i];re[i]=re[j];re[j]=t;t=im[i];im[i]=im[j];im[j]=t}}
    for(let len=2;len<=n;len<<=1){
      const ang=-2*Math.PI/len,wr=Math.cos(ang),wi=Math.sin(ang);
      for(let i=0;i<n;i+=len){let cr=1,ci=0;
        for(let k=0;k<len/2;k++){
          const ur=re[i+k],ui=im[i+k],vr=re[i+k+len/2]*cr-im[i+k+len/2]*ci,vi=re[i+k+len/2]*ci+im[i+k+len/2]*cr;
          re[i+k]=ur+vr;im[i+k]=ui+vi;re[i+k+len/2]=ur-vr;im[i+k+len/2]=ui-vi;
          const t=cr*wr-ci*wi;ci=cr*wi+ci*wr;cr=t;
        }}
    }
  }
  const mel=f=>2595*Math.log10(1+f/700),imel=m=>700*(Math.pow(10,m/2595)-1);
  const bank=(()=>{
    const lo=mel(100),hi=mel(7000),pts=[];for(let i=0;i<NF+2;i++)pts.push(imel(lo+(hi-lo)*i/(NF+1)));
    const bins=pts.map(f=>Math.floor((N+1)*f/R)),fb=[];
    for(let m=1;m<=NF;m++){const f=new Float32Array(N/2+1);
      for(let k=bins[m-1];k<bins[m];k++)f[k]=(k-bins[m-1])/Math.max(1,bins[m]-bins[m-1]);
      for(let k=bins[m];k<bins[m+1];k++)f[k]=(bins[m+1]-k)/Math.max(1,bins[m+1]-bins[m]);
      fb.push(f)}
    return fb;
  })();
  const hann=new Float32Array(WIN);for(let i=0;i<WIN;i++)hann[i]=0.5-0.5*Math.cos(2*Math.PI*i/(WIN-1));
  /* returns {v:[24 numbers], frames} or null when there is too little speech */
  function feat(samples,rate){
    const x=resample(samples,rate);if(x.length<R*0.6)return null;
    const fr=[];
    for(let s=0;s+WIN<=x.length;s+=HOP){let e=0;for(let i=0;i<WIN;i++)e+=x[s+i]*x[s+i];fr.push({s,e:e/WIN})}
    if(fr.length<20)return null;
    const sorted=fr.map(f=>f.e).sort((a,b)=>a-b),floor=sorted[Math.floor(sorted.length*0.1)],top=sorted[Math.floor(sorted.length*0.95)];
    const thr=Math.max(floor*4,top*0.04,1e-7);
    const cs=[];const re=new Float32Array(N),im=new Float32Array(N);
    for(const f of fr){
      if(f.e<thr)continue;
      re.fill(0);im.fill(0);
      let prev=0;for(let i=0;i<WIN;i++){const v=x[f.s+i];re[i]=(v-0.97*prev)*hann[i];prev=v}
      fft(re,im);
      const le=new Float32Array(NF);
      for(let m=0;m<NF;m++){let a=0;const b=bank[m];for(let k=0;k<=N/2;k++)if(b[k])a+=b[k]*(re[k]*re[k]+im[k]*im[k]);le[m]=Math.log(a+1e-10)}
      const c=new Float32Array(NC-1);
      for(let n=1;n<NC;n++){let a=0;for(let m=0;m<NF;m++)a+=le[m]*Math.cos(Math.PI*n*(m+0.5)/NF);c[n-1]=a}
      cs.push(c);
    }
    if(cs.length<30)return null;
    const D=NC-1,mean=new Array(D).fill(0),sd=new Array(D).fill(0);
    cs.forEach(c=>{for(let i=0;i<D;i++)mean[i]+=c[i]/cs.length});
    cs.forEach(c=>{for(let i=0;i<D;i++)sd[i]+=(c[i]-mean[i])*(c[i]-mean[i])/cs.length});
    return{v:mean.concat(sd.map(Math.sqrt)),frames:cs.length};
  }
  function build(list){
    const n=list.length,D=list[0].length,mean=new Array(D).fill(0),dev=new Array(D).fill(0);
    list.forEach(v=>{for(let i=0;i<D;i++)mean[i]+=v[i]/n});
    list.forEach(v=>{for(let i=0;i<D;i++)dev[i]+=(v[i]-mean[i])*(v[i]-mean[i])/n});
    return{mean,dev:dev.map(Math.sqrt)};
  }
  /* 0..1 like how close the voice is to the saved one */
  function score(v,p){
    let d=0;const D=v.length;
    for(let i=0;i<D;i++){const s=Math.max(p.dev[i]*1.5,Math.abs(p.mean[i])*0.08,0.6);const z=(v[i]-p.mean[i])/s;d+=z*z}
    d=Math.sqrt(d/D);return Math.exp(-d*d/4);
  }
  window.novaVoiceId={feat,build,score};
  if(typeof module!=='undefined')module.exports=window.novaVoiceId;
})();
