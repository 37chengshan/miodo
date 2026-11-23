
# Re-packs Momo's first eight states (art/mascot/v4/<state>_NNN.png, already keyed) into the same clip format and the
# same box registration as pack_mascot.py, so all sixteen of her states line up.
# usage: python3 art/tools/pack_mascot_v4.py art/mascot/v4 <out dir>
import json, subprocess, sys, os, glob, numpy as np
from PIL import Image
v4, outd = sys.argv[1], sys.argv[2]
man = json.load(open(os.path.join(v4,'manifest.json')))
C=320; GAP=16; BOX=168; BOTTOM=316
os.makedirs(os.path.join(outd,'miodo'), exist_ok=True)
for st, info in man['states'].items():
    files = sorted(glob.glob(os.path.join(v4, f'{st}_*.png')))
    a = np.array(Image.open(files[0]).convert('RGBA'))[:,:,3] > 128
    ys = np.where(a.any(1))[0]; bottom = int(ys.max()); row = np.where(a[bottom-20])[0]; bl, br = int(row.min()), int(row.max())
    k = BOX/(br-bl); S = round(a.shape[0]*k); x = round(C/2-(bl+br)/2*k); y = round(BOTTOM-bottom*k)
    g = (f"[0:v]scale={S}:{S}:flags=lanczos,format=rgba[k];color=c=black@0.0:s={C}x{C}:r=24,format=rgba[bg];[bg][k]overlay={x}:{y}:shortest=1:format=auto,format=rgba,premultiply=inplace=1,"
         f"split[p][q];[p]format=rgb24[rgb];[q]format=rgba,alphaextract,format=gray,format=rgb24[al];[rgb]pad={C}:{C+GAP}:0:0:black[top];[top][al]vstack,scale=out_range=pc:out_color_matrix=bt601,format=yuvj420p[v]")
    out = os.path.join(outd,'miodo',st+'.mp4')
    cmd = ['ffmpeg','-hide_banner','-loglevel','error','-y','-framerate','24','-i',os.path.join(v4,f'{st}_%03d.png'),'-filter_complex',g,'-map','[v]',
           '-c:v','libx264','-crf','24','-preset','slow','-profile:v','high','-pix_fmt','yuvj420p','-color_range','pc','-colorspace','bt470bg','-g','48','-movflags','+faststart',out]
    r = subprocess.run(cmd,capture_output=True,text=True)
    print(st, len(files), info.get('loop'), f'box {bl}-{br} bottom {bottom} k={k:.3f}', os.path.getsize(out) if r.returncode==0 else r.stderr[-300:])
