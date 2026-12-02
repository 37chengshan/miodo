import numpy as np, cv2, json
a=np.fromfile('icon.gray',np.uint8).reshape(-1,100,100)
recs=[]
for f in a:
    d=(255-f.astype(np.float32))
    sm=cv2.GaussianBlur(d,(0,0),0.8)
    mx=cv2.dilate(sm,np.ones((5,5),np.uint8))
    pk=np.argwhere((sm==mx)&(sm>30))
    bl=[]
    for y,x in pk:
        y0,y1,x0,x1=max(0,y-4),min(100,y+5),max(0,x-4),min(100,x+5)
        win=d[y0:y1,x0:x1]; peak=float(d[y,x])
        # radius: equivalent area of pixels above half of local peak, inside window
        ar=float((win>peak*0.5).sum())
        w=np.clip(win,0,None); yy,xx=np.mgrid[y0:y1,x0:x1]
        cxp=(w*xx).sum()/w.sum(); cyp=(w*yy).sum()/w.sum()
        bl.append([float(cxp),float(cyp),ar,peak,0.0])
    recs.append(bl)
print('dots/frame',np.percentile([len(b) for b in recs],[5,50,95]))
json.dump({'C':[50,52],'recs':recs},open('blobs.json','w'))
