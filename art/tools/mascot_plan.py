
# How the recipe's loop windows were found: for each looping state, the window (72-168 frames) whose last frame is
# closest to its first (64 px grey distance), with crossfade when the seam is still > 2.5x the clip's median step.
# One-shot ends in the recipe were then picked by eye from 0.5 s filmstrips (this script's guesses were not reliable).
# usage: python3 art/tools/mascot_plan.py <video dir> <out.json>
import sys, subprocess, numpy as np, json, os
vdir, out = sys.argv[1], sys.argv[2]
LOOP = {'idle','thinking','working','phone_use','sleep','waiting','listening','talking'}
PICK = {('kuma','idle'):'kuma_01_idle', ('kitsu','listening'):'kitsu_14_listening_b', ('kitsu','peek'):'kitsu_02_peek_b', ('usagi','tap'):'usagi_12_tap_b'}
def feats(f):
    raw = subprocess.run(['ffmpeg','-hide_banner','-loglevel','error','-i',f,'-vf','scale=64:64,format=gray','-f','rawvideo','-'],capture_output=True).stdout
    return np.frombuffer(raw,dtype=np.uint8).reshape(-1,4096).astype(np.float32)
def dist(a,b): return float(np.sqrt(((a-b)**2).sum())/64.0)
recipe = {}
for c in ['miodo','usagi','kitsu','kuma']:
    files = sorted(os.listdir(os.path.join(vdir,c)))
    states = {}
    for fn in files:
        base = fn[:-4]; parts = base.split('_'); st = '_'.join(parts[2:]).replace('_b','') if base.endswith('_b') else '_'.join(parts[2:])
        key=(c,st)
        if key in PICK and PICK[key]!=base: continue
        if key not in PICK and base.endswith('_b'): continue
        states[st]=os.path.join(c,fn)
    F = {s: feats(os.path.join(vdir,p)) for s,p in states.items()}
    R = {}
    def loopwin(a, Lmin=72, Lmax=168):
        n=len(a); sq=(a*a).sum(1); D=np.sqrt(np.maximum(sq[:,None]+sq[None,:]-2*a@a.T,0))/64.0
        step=float(np.median([D[i,i+1] for i in range(n-1)]))
        best=None
        for i in range(n):
            for j in range(i+Lmin, min(n,i+Lmax+1)):
                # prefer longer windows slightly when seam is equal
                score = D[i,j] - 0.002*(j-i)
                if best is None or score<best[0]: best=(score,i,j,float(D[i,j]))
        _,i,j,d=best
        return {'start':i,'end':j,'frames':j-i,'seam':round(d,2),'step':round(step,2),'crossfade': 8 if d>2.5*max(step,1.0) else 0}
    for s,a in F.items():
        if s in LOOP: R[s]=dict(loopwin(a), loop=True)
    idle0 = F['idle'][R['idle']['start']] if 'idle' in R else None
    use0 = F['phone_use'][R['phone_use']['start']] if 'phone_use' in R else None
    for s,a in F.items():
        if s in LOOP: continue
        tgt = use0 if s=='phone_pickup' and use0 is not None else idle0
        n=len(a)
        if tgt is None: tgt = a[0]
        d=[dist(a[e],tgt) for e in range(n)]
        step=float(np.median([dist(a[i],a[i+1]) for i in range(n-1)]))
        peak=int(np.argmax(d))
        first=max(peak+12, 48)
        if first>=n: end=n-1; lo=d[-1]
        else:
            lo=min(d[first:])
            end=next(e for e in range(first,n) if d[e]<=lo*1.15+0.5*step)
        R[s]={'start':0,'end':end,'frames':end+1,'loop':False,'peak':peak,'endDist':round(d[end],2),'minDist':round(lo,2),'curve':[round(d[e]) for e in range(0,n,12)]}
    for s in R: R[s]['src']=states[s]
    recipe[c]=R
json.dump(recipe, open(out,'w'), indent=1)
tot=sum(r['frames'] for c in recipe.values() for r in c.values())
print('total frames', tot)
for c,R in recipe.items():
    print(c, ' '.join(f"{s}:{r['frames']}{'L' if r['loop'] else ''}{'x' if r.get('crossfade') else ''}" for s,r in sorted(R.items())))
