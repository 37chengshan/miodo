
import json, subprocess, sys, os
# Packs tt's mascot videos into the app's clip format (see appui/.../mascot/MascotClip.kt, StackedAlpha).
# usage: python3 art/tools/pack_mascot.py <video dir: <id>/<id>_NN_<state>.mp4> art/tools/mascot-recipe.json <out dir> [char/state]
# Output <out>/<id>/<state>.mp4: 320x320 premultiplied RGB on top, a 16 px band, alpha as luma below; full-range BT.601
# H.264. Each character is scaled so its box is BOX px wide with its bottom at y=BOTTOM, so a state change never moves
# the box. Loop windows and one-shot ends come from the recipe; 'crossfade' blends the window's tail into its head
# (on the blue source, before keying: blending premultiplied pixels after keying left a blue rim).
vdir, recp, outd = sys.argv[1], sys.argv[2], sys.argv[3]
only = sys.argv[4] if len(sys.argv) > 4 else None
R = json.load(open(recp))
C = 320; GAP = 16; BOX = 168; BOTTOM = 316
REG = R['register']
def place(c):
    b = REG[c]; k = BOX / (b['boxR'] - b['boxL']); S = round(512 * k)
    x = round(C/2 - (b['boxL'] + b['boxR']) / 2 * k); y = round(BOTTOM - b['bottom'] * k)
    return S, x, y
KEY = "colorkey=0x0146FE:0.28:0.08"
# Colour unmixing: an edge pixel is C = a*F + (1-a)*K with K the key colour, so F = (C - (1-a)K)/a. Removes the blue
# that despill cannot (lavender hair is too close to the key). Linear, so it holds after the (linear) scaling.
UNMIX = "geq=r='clip((r(X\\,Y)-(1-alpha(X\\,Y)/255)*1)/max(alpha(X\\,Y)/255\\,0.004)\\,0\\,255)':g='clip((g(X\\,Y)-(1-alpha(X\\,Y)/255)*70)/max(alpha(X\\,Y)/255\\,0.004)\\,0\\,255)':b='clip((b(X\\,Y)-(1-alpha(X\\,Y)/255)*254)/max(alpha(X\\,Y)/255\\,0.004)\\,0\\,255)':a='alpha(X\\,Y)'"
def graph(c, e):
    S, x, y = place(c)
    trim = f"trim=start_frame={e['start']}:end_frame={e['end'] + (0 if e['loop'] else 1)},setpts=PTS-STARTPTS"
    N = e.get('crossfade', 0) if e['loop'] else 0
    if N:
        L = e['end'] - e['start']
        trim += f",split[w1][w2];[w1]trim=start_frame={L-N},setpts=PTS-STARTPTS[A];[w2]trim=end_frame={L-N},setpts=PTS-STARTPTS[B];[A][B]xfade=transition=fade:duration={N/24:.4f}:offset=0"
    head = f"[0:v]{trim},{KEY},scale=512:512:flags=lanczos,scale={S}:{S}:flags=lanczos,format=rgba,{UNMIX}[k];"
    canvas = f"color=c=black@0.0:s={C}x{C}:r=24,format=rgba[bg];[bg][k]overlay={x}:{y}:shortest=1:format=auto,format=rgba,premultiply=inplace=1"
    tail = f",split[p][q];[p]format=rgb24[rgb];[q]format=rgba,alphaextract,format=gray,format=rgb24[al];[rgb]pad={C}:{C+GAP}:0:0:black[top];[top][al]vstack,scale=out_range=pc:out_color_matrix=bt601,format=yuvj420p[v]"
    return head + canvas + tail
os.makedirs(outd, exist_ok=True)
for c, S in R['characters'].items():
    for s, e in S.items():
        if only and only != f"{c}/{s}": continue
        out = os.path.join(outd, c, s + '.mp4'); os.makedirs(os.path.dirname(out), exist_ok=True)
        cmd = ['ffmpeg','-hide_banner','-loglevel','error','-y','-i',os.path.join(vdir,c,e['src']),'-filter_complex',graph(c,e),'-map','[v]','-an',
               '-c:v','libx264','-crf',str(R.get('crf',24)),'-preset','slow','-profile:v','high','-pix_fmt','yuvj420p','-color_range','pc','-colorspace','bt470bg','-g','48','-movflags','+faststart', out]
        r = subprocess.run(cmd, capture_output=True, text=True)
        print(c, s, os.path.getsize(out) if r.returncode == 0 else r.stderr[-400:])
