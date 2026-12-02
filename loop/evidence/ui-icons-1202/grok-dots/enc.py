import json, numpy as np, base64
L=json.load(open('loops.json')); K=1.18
blob=bytearray(); meta=[]
for nm in ['think','search']:
    fr=L[nm]; meta.append((nm,len(fr)))
    for i,f in enumerate(fr):
        g=fr[(i+1)%len(fr)]
        blob.append(len(f))
        used=set()
        for x,y,r,a in f:
            best=255;bd=0.12
            for j,(X,Y,_,_) in enumerate(g):
                d=np.hypot(X-x,Y-y)
                if d<bd and j not in used: bd=d;best=j
            if best!=255: used.add(best)
            q=lambda v: int(round(max(-1,min(1,v/K))*127))&0xFF
            blob+=bytes([q(x),q(y),int(round(min(1,r/K)*255)),int(round(min(1,a)*255)),best])
print(meta,len(blob))
b64=base64.b64encode(bytes(blob)).decode()
chunks=[b64[i:i+150] for i in range(0,len(b64),150)]
body='\n'.join(f'        "{c}" +' for c in chunks)[:-2]
kt=f'''/*
 * GENERATED from Grok's own thinking indicator (grok-thinking-1202/grok-screenrecording.mp4, 1080x2400) — do not edit.
 * Every frame of the icon was cut at 30 fps, each dot detected (centre, radius, darkness), and two seamless loops kept:
 * "thinking" ({meta[0][1]} frames, while it reasons / summarises) and "searching" ({meta[1][1]} frames, while a tool runs).
 * Per frame: one count byte, then per dot five bytes: x, y (signed, /127 of the icon radius), radius (/255 of it),
 * darkness (/255) and the index of the same dot in the next frame (255 = none), so playback can interpolate at 60 fps.
 */
package dev.pocketagent.appui.ui

internal object GrokDotsData {{
    const val THINKING_FRAMES = {meta[0][1]}
    const val SEARCHING_FRAMES = {meta[1][1]}
    const val FPS = 30
    const val B64 =
{body}
}}
'''
open('/Users/cc/orca/workspaces/miodo/thresher/appui/src/main/java/dev/pocketagent/appui/ui/GrokDotsData.kt','w').write(kt)
