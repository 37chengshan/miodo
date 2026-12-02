import numpy as np, json, cv2, base64, sys
from scipy.ndimage import median_filter
a=np.fromfile('icon.gray',np.uint8).reshape(-1,100,100)
recs=json.load(open('blobs.json'))['recs']
cx=[];cy=[]
for bl in recs:
    if len(bl)<8: cx.append(np.nan);cy.append(np.nan);continue
    xs=np.array([b[0] for b in bl]);ys=np.array([b[1] for b in bl])
    cx.append((xs.min()+xs.max())/2);cy.append((ys.min()+ys.max())/2)
cx=np.array(cx);cy=np.array(cy)
for arr in (cx,cy):
    m=np.isnan(arr); arr[m]=np.interp(np.nonzero(m)[0],np.nonzero(~m)[0],arr[~m])
cx=median_filter(cx,15);cy=median_filter(cy,15)
UNIT=29.0
def frame(i):
    out=[]
    for x,y,ar,pk,ms in recs[i]:
        out.append(((x-cx[i])/UNIT,(y-cy[i])/UNIT,np.sqrt(ar/np.pi)/UNIT,pk/255.0))
    return out
def render(fr,S=64):
    im=np.zeros((S,S),np.float32)
    for x,y,r,al in fr: cv2.circle(im,(int(S/2+x*S/2*0.95),int(S/2+y*S/2*0.95)),max(1,int(r*S/2*0.95)),al,-1)
    return im
segs={'think':(0,225),'search':(255,405)}
R={i:render(frame(i)) for i in range(len(recs))}
out={}
for nm,(s,e) in segs.items():
    best=None
    for L in range(90,e-s):
        for st in range(s,e-L):
            d=np.abs(R[st]-R[st+L]).mean()
            if best is None or d<best[0]: best=(d,st,L)
    cons=np.mean([np.abs(R[i]-R[i+1]).mean() for i in range(s,e-1)])
    print(nm,'seam',round(best[0],4),'consecutive',round(cons,4),'start',best[1],'len',best[2],'centre std',cx[s:e].std().round(2),cy[s:e].std().round(2))
    st,L=best[1],best[2]
    out[nm]=[frame(i) for i in range(st,st+L)]
json.dump(out,open('loops.json','w'))
allr=[d[2] for v in out.values() for f in v for d in f]; alld=[np.hypot(d[0],d[1]) for v in out.values() for f in v for d in f]
print('max reach',max(np.array(alld)+np.array(allr)))
