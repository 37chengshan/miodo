exec(open('sim.py').read())
import json
from scipy.ndimage import median_filter
a=np.fromfile('icon.gray',np.uint8).reshape(-1,100,100)
recs=json.load(open('blobs.json'))['recs']
cx=[];cy=[]
for bl in recs:
    if len(bl)<8: cx.append(np.nan);cy.append(np.nan);continue
    xs=np.array([q[0] for q in bl]);ys=np.array([q[1] for q in bl]); cx.append((xs.min()+xs.max())/2);cy.append((ys.min()+ys.max())/2)
cx=np.array(cx);cy=np.array(cy)
for arr in (cx,cy):
    m=np.isnan(arr); arr[m]=np.interp(np.nonzero(m)[0],np.nonzero(~m)[0],arr[~m])
cx=median_filter(cx,15);cy=median_filter(cy,15)
SC=29*1.18
def grok(i,S=120):
    M=np.float32([[S/2/SC,0,S/2-cx[i]*S/2/SC],[0,S/2/SC,S/2-cy[i]*S/2/SC]])
    return cv2.warpAffine(a[i],M,(S,S),flags=cv2.INTER_AREA,borderValue=255)
starts={'think':(70,TH),'search':(271,SE)}
import sys
for nm,(st,fr) in starts.items():
    cs=[]
    for i in range(len(fr)):
        g=grok(st+i,64).astype(float); s=render(draw(fr,i/len(fr)),64).astype(float)
        cs.append(np.corrcoef(255-g.ravel(),255-s.ravel())[0,1])
    print(nm,'per-frame corr mean',np.mean(cs).round(3),'min',np.min(cs).round(3))
    cv2.imwrite(f'cmp_{nm}.png',np.vstack([np.hstack([grok(st+i) for i in range(0,30,3)]),np.hstack([render(draw(fr,i/len(fr)),120) for i in range(0,30,3)])]))
