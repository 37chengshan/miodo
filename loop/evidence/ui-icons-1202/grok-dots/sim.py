import numpy as np, base64, re, cv2
src=open('/Users/cc/orca/workspaces/miodo/thresher/appui/src/main/java/dev/pocketagent/appui/ui/GrokDotsData.kt').read()
b64=''.join(re.findall(r'"([A-Za-z0-9+/=]+)"',src.split('B64 =')[1])); b=base64.b64decode(b64)
TF=int(re.search(r'THINKING_FRAMES = (\d+)',src).group(1)); SF=int(re.search(r'SEARCHING_FRAMES = (\d+)',src).group(1))
p=0
def s8(v): return v-256 if v>127 else v
def read(n):
    global p; fr=[]
    for _ in range(n):
        c=b[p];p+=1;f=[]
        for _ in range(c): f.append((s8(b[p])/127,s8(b[p+1])/127,b[p+2]/255,b[p+3]/255,b[p+4]));p+=5
        fr.append(f)
    return fr
TH=read(TF); SE=read(SF)
def draw(fr,t):
    n=len(fr); pos=t*n; f=int(pos)%n; u=pos-int(pos); g=(f+1)%n; out=[]; inc=set()
    for x,y,r,a,nx in fr[f]:
        if nx==255: out.append((x,y,r,a*(1-u))); continue
        inc.add(nx); X,Y,R,A,_=fr[g][nx]; out.append((x+(X-x)*u,y+(Y-y)*u,r+(R-r)*u,a+(A-a)*u))
    for j,(X,Y,R,A,_) in enumerate(fr[g]):
        if j not in inc: out.append((X,Y,R,A*u))
    return out
def render(dots,S=200):
    im=np.full((S,S),255.0)
    for x,y,r,a in dots:
        m=np.zeros((S*4,S*4),np.uint8); cv2.circle(m,(int((S/2+x*S/2)*4),int((S/2+y*S/2)*4)),max(1,int(r*S/2*4)),255,-1)
        m=cv2.resize(m,(S,S),interpolation=cv2.INTER_AREA)/255.0
        im=im*(1-m*a)
    return im.clip(0,255).astype(np.uint8)
