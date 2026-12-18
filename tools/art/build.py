"""Install Brass as the default and build Astral and Vector resource packs. Run with Python 3 and Pillow; no game files needed."""
from pathlib import Path
import base64, io, json, random, zipfile
from PIL import Image, ImageDraw, ImageColor, ImageFilter

HERE = Path(__file__).resolve().parent
OUT = HERE.parents[1] / 'art-preview'
RESOURCES = HERE.parents[1] / 'src/main/resources'
DEFAULT = 'A-Brass'
ITEMS = ['builder_wand', 'master_builder_wand', 'blueprint']
BLOCKS = ['blueprint_cannon', 'creative_blueprint_cannon', 'blueprint_editor_table']
LOOKS = [('A-Brass', '黄铜工坊'), ('B-Astral', '星辉秘术'), ('C-Vector', '极地机甲')]
# Each family has the same functional layers: a chassis, shell, trim, lens and overdrive lens.
PALETTES = [
    ('30262b 544044 846059', '5c2e21 99502e e29854', '885026 e5a541 ffe796', '08636b 0dc7c5 b5fff1', '773481 e168f7 ffe1ff'),
    ('1e182f 3b2b55 71538a', '322369 6242a3 b482e9', '9e5928 eeb854 fff0ad', '6328a6 bf6af8 f4e4ff', '11698b 2fe3ee cdffff'),
    ('161f31 344258 6a8094', '738499 c9d6d8 f9fffa', '8b282a e74929 ff9e53', '086188 16cdff bcfaff', '942d16 ff7924 fff78a')]
INK = '#121320'

def colors(s): return ['#' + c for c in s.split()]
def palette(i, creative=False):
    a,b,c,d,e = map(colors, PALETTES[i])
    if creative:
        b = colors(['35223b 653c66 a26990', '133462 186293 459eb9', '20212f 39475c 7c92ac'][i])
        if i == 2: c = colors('a75b13 ffad22 fff1a8')
    return dict(base=a, shell=b, trim=c, light=e if creative else d, dark=colors('080913 141322 2d3144'),
                silver=colors('5c6074 9aadc1 e4f2ee'), paper=colors('a06439 e6bd80 fff0be'),
                plan=colors(['13336c 235fa6 65a7da','302270 563185 9363ce','143557 16668d 27a8bf'][i]))

def outlined(im):
    a=im.getchannel('A'); edge=Image.new('RGBA', im.size, INK)
    edge.putalpha(a.filter(ImageFilter.MaxFilter(3))); edge.alpha_composite(im)
    return edge

def icon(i, name):
    master = name == ITEMS[1]
    p=palette(i,master); d,m,t,g,s=map(p.get,('base','shell','trim','light','silver'))
    im=Image.new('RGBA',(32,32)); draw=ImageDraw.Draw(im)
    def rect(x,y,w,h,c): draw.rectangle((x,y,x+w-1,y+h-1), c)
    def line(path,c): draw.line(path,fill=c,width=1)
    def stone(x,y,r,c):
        for j in range(-r,r+1):
            w=r-abs(j);rect(x-w,y+j,2*w+1,1,c[0]);rect(x-w,y+j,w+1,1,c[1])
            if w: rect(x-w,y+j,1,1,c[2] if j<=0 else c[1]);rect(x+1,y+j,w,1,c[1] if j<0 else c[0])
        rect(x-1,y-1,2,2,c[2]);rect(x-1,y-2,1,1,'#ffffff')
    def shaft(start,end,w,c):
        for k in range(start,end+1):
            for j in range(-w,w+1):
                x,y= k+j,31-k+j
                rect(x,y,1,2,c[2 if j==-w else 0 if j==w else 1])
    def sparkle(x,y):
        rect(x-1,y,3,1,g[1]);rect(x,y-2,1,5,g[1]);rect(x,y,1,1,'white')
    if name == 'blueprint':
        a=p['plan']; b=[p['paper'],t,s][i]
        # Rolled vellum, a bound grimoire, or a framed field terminal.
        rect(5,5,22,23,b[0]);rect(6,5,21,21,b[1]);rect(7,6,19,19,a[0]);rect(8,7,17,17,a[1])
        for j in range(9,25,4):
            rect(j,7,1,17,a[2]);rect(8,j,17,1,a[2])
        if i==0:
            for x in [4,25]:
                rect(x,4,3,24,b[0]);rect(x-1,4,3,22,b[1]);rect(x,4,1,21,b[2]);rect(x-1,3,4,2,b[2]);rect(x,26,2,2,t[0]);rect(x,13,2,3,t[0]);rect(x-1,13,2,2,t[2])
            rect(9,22,5,1,'white');rect(16,22,2,1,'white');stone(24,24,3,t);stone(24,24,1,g)
        if i==1:
            rect(5,5,3,21,d[1]);rect(6,5,1,21,d[2]);rect(8,26,18,1,'#fff3b5');rect(11,25,3,5,g[0]);rect(11,25,1,4,g[1]);rect(25,13,4,4,t[1]);stone(26,14,1,g)
            for y in (6,10,20,24):rect(4,y,5,2,t[1]);rect(4,y,4,1,t[2])
        if i==2:
            rect(4,4,24,3,d[1]);rect(4,24,24,4,d[1]);rect(4,6,2,19,d[2]);rect(26,6,2,19,d[0]);rect(13,25,7,1,g[1]);rect(13,4,6,1,s[2]);
            for x in (4,24):
                for y in (4,24):rect(x,y,4,4,t[1]);rect(x,y,3,1,t[2]);rect(x+1,y+1,1,1,d[0])
        c='#efffff'; line([(11,13),(16,10),(21,13),(16,16),(11,13),(11,18),(16,21),(21,18),(21,13)],c)
        rect(16,16,1,6,c);rect(10,9,3,1,c);rect(20,21,3,1,c)
    else:
        shaft(3,19,1,d if i!=0 else m);shaft(3,4,2,t);shaft(6,6,1,t);shaft(12,13,2,t)
        if master: shaft(7,11,1,m);shaft(9,9,1,g);stone(4,27,2,g)
        if i==0:
            shaft(14,18,2,d);shaft(16,16,2,g);shaft(18,19,3,t)
            x,y=22,9
            for r,col in [(8 if master else 6,t[0]),(7 if master else 5,t[1]),(6 if master else 4,d[0])]:
                draw.ellipse((x-r,y-r,x+r,y+r),col)
            for h,k in ([(0,-1),(1,0),(0,1),(-1,0),(1,-1),(-1,-1),(1,1),(-1,1)] if master else [(0,-1),(1,0),(0,1),(-1,0)]):
                u=x+h*((5 if h*k else 7) if master else 5);v=y+k*((5 if h*k else 7) if master else 5)
                rect(u-1,v-1,3,3,t[1]);rect(u-1,v-1,3,1,t[2]);rect(u+1,v,1,2,t[0])
            stone(x,y,5 if master else 4,g);rect(20,5,2,1,'#ffffff')
            if master:rect(12,16,2,6,'#a12335');rect(11,20,2,5,'#dc4544');rect(10,24,2,2,'#ffb53a')
        if i==1:
            shaft(14,17,1,m);shaft(16,17,2,t)
            for side in (0,1):
                for k in range(8 if master else 5):
                    x=16+k;y=13+min(2,k//2)-max(0,k-5)
                    if side:x,y=31-y,31-x
                    rect(x,y,3,3,t[0]);rect(x,y,2,2,t[1]);rect(x,y,1,1,t[2])
            stone(22,9,6 if master else 4,g)
            if master:
                stone(14,6,2,g);stone(26,17,2,g);stone(17,14,2,t);sparkle(28,3);sparkle(9,12)
            else:sparkle(27,4)
        if i==2:
            shaft(12,21,2,s);shaft(15,17,2,d);shaft(18,21,3,m);shaft(21,22,3,t);shaft(23,26,1,g)
            for side in (0,1):
                for k in range(7 if master else 4):
                    x=16+k;y=8-k
                    if side:x,y=31-y,31-x
                    rect(x,y,3,3,d[0]);rect(x,y,2,2,m[1]);rect(x,y,2,1,m[2]);
                    if k==2:rect(x,y,3,2,t[1])
            stone(20,11,3,d);stone(20,11,2,g);shaft(9,10,1,t)
            if master: stone(27,4,2,g);rect(11,15,2,2,g[1]);rect(16,20,2,2,g[1])
    return outlined(im)


def texture(theme,mat,w,h):
    """Paint at 2 pixels per game model unit; preserve scale on narrow side faces."""
    p=theme.p; key=mat.split(':')[0]; mode=mat.partition(':')[2]; lo,mid,hi=p[key];rng=random.Random(mat+str(w)+'x'+str(h))
    img=Image.new('RGB',(w,h),mid); draw=ImageDraw.Draw(img)
    def bar(x,y,a,b,c):
        if a <= 0 or b <= 0:return
        draw.rectangle((x,y,x+a-1,y+b-1),c)
    def line(path,c):draw.line(path,c)
    for y in range(h):
        for x in range(w):
            delta=rng.choice([-6,-4,0,0,0,0,4,6]);v=ImageColor.getrgb(mid)
            img.putpixel((x,y),tuple(max(0,min(c+delta,255)) for c in v))
    if theme.i==0 and key=='shell' and not theme.creative:
        for y in range(3,h-1,5):
            bar(0,y,w,1,lo);bar(rng.randrange(w),y-2,3,1,hi)
            for _ in range(w//5):bar(rng.randrange(w),y-1,rng.randrange(1,5),1,'#ad6936')
    if key in ['trim','silver','light']:
        for x in range(w//4,w//4+max(1,w//8)):bar(x,0,1,h,hi)
        if w>6:bar(w-3,0,1,h,lo)
    if key=='plan':
        for j in range(1,max(w,h),4):bar(j,0,1,h,hi);bar(0,j,w,1,hi)
        c='#e8ffff';x,y=w//2,h//2
        line([(x-5,y-3),(x,y-6),(x+5,y-3),(x,y),(x-5,y-3),(x-5,y+3),(x,y+6),(x+5,y+3),(x+5,y-3)],c)
        bar(x,y,1,6,c);bar(2,2,4,1,c);bar(2,4,2,1,c);bar(w-6,h-3,4,1,c)
    if min(w,h)>=3:
        bar(0,0,w,1,hi);bar(0,0,1,h,hi);bar(w-1,0,1,h,lo);bar(0,h-1,w,1,lo)
    elif h==2:bar(0,1,w,1,lo)
    elif w==2:bar(1,0,1,h,lo)
    if min(w,h)>=7 and key in ['base','shell','silver'] and not mode:
        for x in (1,w-3):
            for y in (1,h-3):bar(x,y,2,2,lo);bar(x,y,1,1,hi)
    if mode=='vent':
        for x in range(2,w-2,3):bar(x,2,2,h-4,INK);bar(x,2,1,h-5,p['light'][0]);bar(x,2,1,1,p['light'][2])
    if mode=='core':
        for k in range(min(w,h)//2):
            c=[INK,p['light'][0],p['light'][1],p['light'][2],'white'][min(4,k)];bar(k,k,w-2*k,h-2*k,c)
    if mode=='gauge':
        bar(1,1,w-2,h-2,INK)
        for x in range(2,w-2,2):bar(x,1 if h<5 else 2,1,max(1,h-4),p['light'][1] if x<w*.7 else p['trim'][1])
    if mode=='rune':
        x,y=w//2,h//2;r=min(x,y)-2
        if r>0:
            line([(x,y-r),(x+r,y),(x,y+r),(x-r,y),(x,y-r)],p['trim'][2]);bar(x,y-1,1,3,p['light'][2])
    if mode=='stripe':
        for x in range(1,w-1):
            for y in range(1,h-1):
                if (x+y)%6<3:img.putpixel((x,y),ImageColor.getrgb(INK))
    if mode=='crystal':
        for x in range(1,w-1):
            for y in range(1,h-1):
                if x+y < (w+h)*.38:bar(x,y,1,1,hi)
                if x+y > (w+h)*.7:bar(x,y,1,1,lo)
    return img

class Model:
    def __init__(self,i,block):
        self.i=i; self.creative=block==1;self.p=palette(i,self.creative)
        self.atlas=Image.new('RGB',(256,256),self.p['base'][1]);self.rects={};self.x=self.y=self.row=0
        self.parts=[];self.name=BLOCKS[block]
    def uv(self,m,w,h):
        w,h=max(1,round(w*2)),max(1,round(h*2));k=m,w,h
        if k in self.rects:return self.rects[k]
        if self.x+w+4>256:self.x=0;self.y+=self.row;self.row=0
        x,y=self.x+2,self.y+2
        assert y+h+2<=256, (self.name,self.i,y+h)
        tile=texture(self,m,w,h)
        for a in range(-2,w+2):
            for b in range(-2,h+2):
                self.atlas.putpixel((x+a,y+b),tile.getpixel((min(w-1,max(0,a)),min(h-1,max(0,b)))))
        self.row=max(self.row,h+4);self.x+=w+4
        self.rects[k]=[x/16,y/16,(x+w)/16,(y+h)/16];return self.rects[k]
    def box(self,m,x,y,z,w,h,d,rot=None,**face):
        assert min(w,h,d)>0
        faces={}
        for side in ('south','north','west','east','up','down'):
            tex=face.get(side,m)
            if not tex: continue
            size=(w,d) if side in ('up','down') else (d,h) if side in ('east','west') else (w,h)
            faces[side]=dict(texture='#sheet',uv=self.uv(tex,*size))
        e={'from':[x,y,z],'to':[x+w,y+h,z+d],'faces':faces}
        if rot:e['rotation']=dict(axis=rot[0],angle=rot[1],origin=rot[2])
        self.parts.append(e)
    def ring(self,m,x,y,z,w,h,r,rot=None):
        b=self.box
        for a in [0,w-r]:
            b(m,x+a,y,z,r,h,w,rot)
            b(m,x+r,y,z+a,w-2*r,h,r,rot)
    def output(self):
        path='smartbuilder:block/'+self.name+'_sheet'
        # South is the front. Keep the muzzle visible in inventory.
        return dict(parent='minecraft:block/block',textures=dict(sheet=path,particle=path),elements=self.parts,
                    display={'gui':dict(rotation=[30,35,0],translation=[0,0,0],scale=[.64]*3)})


def brass(o):
    b=o.box;c=o.creative
    b('base',1,0,1,14,1.5,14);b('shell',1.5,1.5,1.5,13,3,13)
    b('trim',1,4.5,1,14,1,14);b('base',2,5.5,2,12,1,12)
    for x in (0.5,12.5):
        for z in (.5,12.5):
            b('base',x,0,z,3,2,3);b('trim',x+.25,2,z+.25,2.5,2.5,2.5)
            b('light' if c else 'silver',x+.75,4.5,z+.75,1.5,1.5,1.5)
    for z in (1,14.5):b('base:gauge',5,2,z,6,2,.5)
    # Stepped trunnions and toothed wheels on both flanks.
    for x in (2,11.5):
        b('shell',x,6.5,4,2.5,4,7);b('trim',x,10.5,5,2.5,1,5)
    for x in (1,14):
        b('base',x,5,4.5,1,6,6)
        for j in range(4):
            y,z=[(4.5,6.5),(10.5,6.5),(7,4),(7,10)][j]
            b('trim',x-.15,y,z,1.3,1 if j<2 else 2,2 if j<2 else 1)
        x0=.5 if x==1 else 14.5
        b('trim',x0,6,5.5,1,4,4);b('base',x0+(-.4 if x==1 else .4),6.5,6,1,3,3,east='dark:core',west='dark:core')
    rot=('x',45,[8,8,7]);tube=lambda m,y,w,h: b(m,8-w/2,y,7-w/2,w,h,w,rot)
    tube('base',5,6,8.8);tube('trim',5,6.5,1);tube('trim',9,6.5,1)
    tube('light',10,6.1,1);tube('shell',11,6.25,2.5)
    tube('trim',13.5,8,1);tube('dark',14.5,6,.25)
    o.ring('base',4,14.5,3,8,1.5,1,rot);o.ring('trim',4,16,3,8,.5,1,rot)
    o.ring('light',5.5,14.76,4.5,5,.3,.65,rot)
    if c:
        o.ring('light',4,12.5,3,8,.5,1,rot)
        for x in (3.5,11):
            b('trim',x,10.8,6,1.5,5,2,rot);b('light',x+.25,15.8,6.5,1,1,1,rot)
        for x in (3,11):
            b('trim',x,6.5,2,2,4,2);b('light',x,10.5,2,2,2,2);b('trim',x,12.5,2,2,1,2)


def astral(o):
    b=o.box;c=o.creative
    b('base',1,0,1,14,2,14);b('trim',1.5,2,1.5,13,.5,13)
    b('shell',2,2.5,2,12,2.5,12,south='shell:rune',north='shell:rune')
    b('base',1,5,1,14,1,14);b('trim',3,6,3,10,.5,10);b('base',3.5,6.5,3.5,9,.5,9)
    for x in (.5,12.5):
        for z in (.5,12.5):
            b('trim',x,0,z,3,1,3);b('base',x+.25,1,z+.25,2.5,4.5,2.5)
            b('light',x+.5,5.5,z+.5,2,1,2);b('trim',x+.5,6.5,z+.5,2,.5,2)
    for z in (1,14):
        b('trim',6.4,2,z,3.2,3.2,1,('z',45,[8,3.6,z]));b('light:crystal',7,2.6,z-.15,2,2,1.3,('z',45,[8,3.6,z]))
    # Golden half-moons and a suspended diamond focus.
    for x,k in [(2,-1),(12,1)]:
        b('shell',x,6,5,2,4,6);b('trim',x,10,5,2,1,6)
        b('trim',x+.05,10.5,6.5,1.9,4,3,('z',k*22.5,[x+1,10.5,8]))
        b('light:crystal',x-.3,7,6.5,2.6,2.5,3,east='light:core',west='light:core')
        if c:
            for z in (3,11):
                b('trim',x,6,z,2,2,2);b('light:crystal',x+.25,8,z+.25,1.5,3,1.5);b('trim',x+.5,11,z+.5,1,1.5,1)
    o.ring('light',5,7,5,6,.45,.5);o.ring('trim',4.5,8,4.5,7,.5,.5)
    # Square muzzle in a diamond gimbal, with a hollow space around the central shard.
    rot=('z',45,[8,11,8]);r=3.5 if c else 3
    for z,mat in [(7,'shell'),(8.5,'trim')]:
        for a in (-r,r-.6):
            b(mat,8-r,11+a,z,2*r,.6,1.3,rot);b(mat,8+a,11-r+.6,z,.6,2*r-1.2,1.3,rot)
    b('light:crystal',6,9,6,4,4,4,rot,south='light:core');b('light:crystal',7,10,10,2,2,1,rot)
    if c:
        for x in (5,10):b('light',x,12.5,11,1,1,1,('z',45,[x+.5,13,11]))
        o.ring('light',3,9.5,3,10,.5,.5)


def vector(o):
    b=o.box;c=o.creative
    b('base',1,0,1,14,3,14);b('trim',1,3,1,14,.75,14);b('shell',1.5,3.75,1.5,13,2,13)
    for x in (0,12):
        for z in (0,12):
            b('base',x,0,z,4,2,4);b('shell',x+.25,2,z+.25,3.5,3,3.5);b('trim',x+.75,5,z+.75,2.5,.5,2.5)
    for z in (.5,15):b('base:gauge',5,.5,z,6,2,.5)
    for x in (0,15):b('base:vent',x,1,4.5,1,3,7)
    b('base',3,5.75,3,10,2,10)
    for x in (1,12):
        b('shell',x,5.75,4,3,5,7,west='base:vent',east='base:vent');b('trim',x,10.75,4,3,.75,5)
        b('base',x+.5,6.5,11,2,3,.6);b('light',x+.75,7,11.6,1.5,2,.4)
    rot=('x',45,[8,9,7]);b('base',4,5,4,8,7,6,rot)
    b('trim:stripe',4,6,3,8,2,1,rot);b('shell',4,8,3,8,3,1,rot)
    if not c:
        b('dark',5,12,4,6,4,6,rot,up='dark:core')
        for x in (4,10):
            b('shell',x,11,3.5,2,5.5,7,rot);b('trim',x-.08,15,3.25,2.16,1,7.5,rot)
            b('base',x+.25,16.5,4,1.5,.5,6,rot)
        for z in (3.5,10):b('light',6.5,12,z,3,3,.5,rot)
    else:
        for x in (3.5,8.5):
            b('shell',x,10,4,4,6,6,rot);b('trim',x-.08,14,3.75,4.16,1,6.5,rot)
            b('base',x,16,4,4,1,6,rot,up='dark:core');b('light',x+1,11,3.5,2,2.5,.5,rot)
        for x in (1.5,12.5):
            b('base',x,5.75,1.5,2,6,2);b('trim',x,11.75,1.5,2,1,2);b('light',x+.5,12.75,2,1,2,1)


def table(o):
    b=o.box;i=o.i
    # Solid cabinet behind the detailed facade keeps adjacent opaque block faces covered.
    b('base',.5,.5,.5,15,12,15);b('base',0,0,0,16,1,16)
    b('trim',.25,1,.25,15.5,.75,15.5);b('shell',0,12.5,0,16,2.5,16)
    for x in (0,13):
        for z in (0,13):
            b('shell',x,1.75,z,3,9.75,3);b('trim',x,11.5,z,3,1,3)
    for x in (0,15.5):
        b('shell' if i==0 else 'base:rune' if i==1 else 'base:vent',x,2,3,.5,9.5,10)
        b('trim',x-.06,10,3,.62,.75,10)
    for z in (0,15.5):
        if i==0:
            for j in range(2):
                y=2+3.25*j;b('shell',3.25,y,z,9.5,3,.5);b('trim',6.5,y+1,z-.3,3,1,1.1)
            for j in range(6):b(['plan','paper','base','shell','plan','paper'][j],3.5+1.5*j,8.75,z,1.4,3 if j%2 else 2.5,.5)
        elif i==1:
            b('shell:rune',3.5,2,z,9,9.5,.5)
            for x in (3.5,11.5):b('trim',x,2,z-.1,1,9.5,.7)
            b('light:crystal',7,5.5,z-.35,2,2,1.2,('z',45,[8,6.5,z]))
        else:
            b('base:vent',3.5,2,z,9,4,.5);b('shell',3.5,6.5,z,9,5,.5);b('base:gauge',5,7.5,z-.2,6,3,.9)
    b('base',.5,15,.5,15,.5,15);b('plan',2,15.5,2,12,.3,12)
    if i==0:
        for x in (1,13.5):
            b('paper',x,15.5,1.5,1.5,.4,13);b('trim',x-.05,15.5,4,1.6,.5,1)
        b('trim',5,15.8,13,6,.2,.7);b('dark',11,15.8,13,1,.2,.7)
    else:
        for x in (0,13.5):
            for z in (0,13.5):b('trim',x,15,z,2.5,.8,2.5);b('light',x+.5,15.8,z+.5,1.5,.2,1.5)
        for x in (1,14):b('light',x,15.5,4,1,.5,8)
        if i==1:
            for z in (1,14):b('trim',4,15.5,z,8,.5,1)
        else:
            b('trim:stripe',4,15.5,14,8,.5,1.5);b('base:gauge',5,15.5,.5,6,.5,1.5)


def png(image):
    f=io.BytesIO();image.save(f,'PNG');return f.getvalue()

def data(bytes_):return 'data:image/png;base64,'+base64.b64encode(bytes_).decode()
def js(obj):return json.dumps(obj,ensure_ascii=False,separators=(',',':'))

def build():
    OUT.mkdir(parents=True,exist_ok=True);gallery=[]
    for i,(slug,name) in enumerate(LOOKS):
        looks={'name':name,'slug':slug,'icons':[],'models':[]};gallery.append(looks)
        files={};base='assets/smartbuilder/'
        for item in ITEMS:
            pic=icon(i,item);raw=png(pic);looks['icons'].append(data(raw));files[base+'textures/item/'+item+'.png']=raw
            if item==ITEMS[1]:
                logo=Image.new('RGBA',(32,32),palette(i)['base'][1]);logo.alpha_composite(pic);files['pack.png']=png(logo.resize((128,128),0))
        for j,block in enumerate(BLOCKS):
            model=Model(i,j);(table if j==2 else [brass,astral,vector][i])(model)
            obj=model.output();raw=png(model.atlas)
            files[base+'models/block/'+block+'.json']=js(obj).encode()
            files[base+'textures/block/'+block+'_sheet.png']=raw
            looks['models'].append({'parts':model.parts,'image':data(raw)})
            print(slug,block,len(model.parts),'cuboids')
        looks['builtin'] = slug == DEFAULT
        assets = {key: raw for key, raw in files.items() if key.startswith(base)}
        for item in BLOCKS:
            model = json.loads(assets[base+f'models/block/{item}.json'])
            assert base+'textures/'+model['textures']['sheet'].split(':')[1]+'.png' in assets
            for part in model['elements']:
                assert all(-16<=a<b<=32 for a,b in zip(part['from'],part['to']))
                assert part.get('rotation',{}).get('angle',0) in [-45,-22.5,0,22.5,45]
                for f in part['faces'].values():assert all(0<=a<=16 for a in f['uv'])
        if looks['builtin']:
            for key, raw in assets.items():
                dest = RESOURCES / key
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(raw)
            continue
        for mc,fmt in [('1.20.1',15),('1.21.1',34)]:
            files['pack.mcmeta']=js({'pack':{'pack_format':fmt,'description':f'SmartBuilder · {name} / {mc}'}}).encode()
            path=OUT/f'SmartBuilder-{slug}-{mc}.zip'
            if path.exists():
                with zipfile.ZipFile(path) as z:
                    if set(z.namelist())==set(files) and all(z.read(k)==v for k,v in files.items()):
                        continue
            with zipfile.ZipFile(path,'w') as z:
                for key,raw in files.items():
                    z.writestr(zipfile.ZipInfo(key),raw,compress_type=zipfile.ZIP_DEFLATED)
    assert sum(p['builtin'] for p in gallery)==1
    tpl=(HERE/'catalog.html').read_text('utf8')
    (OUT/'SmartBuilder.html').write_text(tpl.replace('/*PACKS*/[]',js(gallery)), 'utf8')

if __name__=='__main__':build()
