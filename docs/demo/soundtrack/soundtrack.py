"""Synthesizes the music and sound effects of the README demo video, without any samples.

Usage: python3 soundtrack.py cues.json soundtrack.wav

Needs Python 3 and numpy. cues.json has the times of the film, and extra-cues.json, which must be in
the same folder, has the easing curves and offsets that the film uses. The same input always gives
the same bytes. ../README.md says how to export the cues and encode the result.
"""
import argparse
import json
import wave
from pathlib import Path
import numpy as np

MUSIC_LEVEL = 1.0
EFFECTS_LEVEL = .62
SR = 48000
TAU = 2 * np.pi
SEED = 190126
R = np.random.default_rng(SEED)
rand = R.uniform


def ticks(seconds):
    return np.arange(round(SR * seconds), dtype=np.float32) / SR


def hz(note):
    letter = dict(C=0, D=2, E=4, F=5, G=7, A=9, B=11)[note[0]]
    accidental = {'':0,'#':1,'b':-1}[note[1:-1]]
    return 440*2**((letter+accidental-9+12*(int(note[-1])-4))/12)


def edge(x):
    a = np.clip(x, 0, 1)
    return a * a * (3 - 2 * a)


def grain(t, low, high):
    # A soft band of noise, normalized before shaping its envelope.
    f = np.fft.rfftfreq(len(t), 1 / SR).astype('f')
    h = (1 - np.exp(-(f / low)**2)) * np.exp(-(f / high)**2)
    z = np.fft.irfft(np.fft.rfft(R.standard_normal(len(t), dtype='f')) * h, len(t))
    return z / np.std(z)


class Bus:
    def __init__(self, length):
        self.kicks = []
        self.dry = np.zeros((2, round(length * SR)), 'f')
        self.send = np.zeros(self.dry.shape[1], 'f')

    def put(self, at, x, level, pan=0, room=.16):
        i = round(at * SR)
        j = max(0, -i)
        i = max(0, i)
        y = x[j:j+max(0, self.send.size-i)] * level
        if not y.size:
            return
        if isinstance(pan, np.ndarray):
            pan = pan[j:j+y.size]
        sl = slice(i, i+y.size)
        self.dry[0, sl] += y * np.sqrt(1 - pan)
        self.dry[1, sl] += y * np.sqrt(1 + pan)
        self.send[sl] += y * room


# Shared instruments. Every pitched layer is built from finite partials.
# The polysynth crossfades dark and bright spectra under one moving envelope.
def poly(bus, at, pitches, span, level, color, *, attack=.18, release=.52,
         wide=.52, haze=.26, final=False):
    t = ticks(span+release)
    for voice, pitch in enumerate(pitches.split()):
        f = hz(pitch)
        seed = rand(0,TAU)
        sweep = edge(t/(attack*2+.12)) * edge((t[-1]-t)/(.4+release))
        sweep *= .69+.22*np.sin(t*rand(1.1,2.45)+seed)+.08*np.sin(t*4.8)
        if final:
            sweep *= np.exp(-t*.58)
        cutoff = color*(.12+.94*sweep)
        envelope = edge(t/(attack*rand(.86,1.14))) * edge((t[-1]-t)/release)
        envelope *= .92+.071*np.sin(2.03*t+seed)
        if final:
            envelope *= (.62+.38*np.exp(-t*1.6))*np.exp(-.16*t)
        # Free-running oscillators drift in opposite directions. Only the
        # upper band widens fully so the bass survives mono playback.
        for side in (-1,1):
            phase = (TAU*f*rand(.9995,1.0005))*(1+side*rand(.0015,.0037))*t
            phase += seed+side*(.28+.27*np.sin(t*2.51+seed))+.46*np.sin(t*1.77+side)
            low = np.sin(phase) + .39*np.sin(2*phase+.32)
            high = np.zeros_like(t)
            for k in range(3,min(17, int(12400/f))):
                high += np.sin(k*phase + k*.25) * ((1 if k%2 else .74)/k**.97)
            x = low + high*cutoff
            width = wide*min(1,f/215)
            pan = side*width + (-.11 if voice%2 else .11)
            bus.put(at+rand(-.002,.012),x*envelope,level*.036*rand(.91,1.08),pan,haze)


def dust(bus, at, span, level, airy):
    # Overlapping little bands of air. Density follows the phrase, never
    # the clock, so space between notes doesn't turn into a noise floor.
    for _ in range(int(span*12)):
        length = rand(.10,.42)
        t = ticks(length)
        pos = rand(0,max(.001,span-length))
        grit = grain(t,rand(900,2400),rand(4400,10000)*airy)
        x = grit*np.sin(np.pi*t/t[-1])**2
        bus.put(at+pos,x,level*rand(.0015,.0063),rand(-.8,.8),.19)


def muted(bus, at, pitch, vel, length, pan, bright, delay=0, wet=.2):
    # Low-pass pluck. The filter closes much faster than the VCA.
    f = hz(pitch)*rand(.9988,1.0012)
    t = ticks(length+.12)
    life = length*.57*rand(.93,1.08)
    phase = TAU*f*(t+.00022*(1-np.exp(-t/.025)))
    body = np.sin(phase)+.24*np.sin(phase*1.0031+.18)
    harmonics = np.zeros_like(t)
    for k in range(2,min(14,int(13600/f))):
        weight = .91/k**.94 if k%2 else .76/k
        harmonics += weight*np.sin(k*phase+k*.38)*np.exp(-t*(k+1)/life)
    env = edge(t/.0045)*np.exp(-t/life)*edge((t[-1]-t)/.13)
    x = np.tanh(body+bright*harmonics)*env
    h = ticks(.052)
    x[:len(h)] += grain(h,650,rand(3100,5300))*.041*edge(h/.002)*np.exp(-h/.007)
    level = vel*rand(.91,1.07)*.317
    bus.put(at,x,level,pan,wet)
    if delay:
        # Feedback loses top and alternates sides, with a quieter third tap.
        for j,amount in enumerate((.31,.16,.072),1):
            echo = np.tanh(body+bright*harmonics*(.58**j))*env
            bus.put(at+j*delay,echo,level*amount,(-1)**j*.57,.31)


def sub(bus, at, pitch, span, level, edge_amount=.74):
    # Controlled sub plus an independently damped upper layer for small speakers.
    t = ticks(span+.078)
    phase = TAU*hz(pitch)*(t+.00069*(1-np.exp(-t/.016)))
    base = np.sin(phase)
    top = .56*np.sin(2*phase-.74)+.39*np.sin(3*phase+.5)+.14*np.sin(4*phase)
    top += .13*np.sin(5*phase+.38)+.07*np.sin(7*phase)
    x = np.tanh(base + edge_amount*top*(.47+.63*np.exp(-t/.29)))
    env = edge(t/.014)*edge((t[-1]-t)/.105)*(.54+.46*np.exp(-t/.34))
    bus.put(at,x*env,level*.274,0,.015)


def kick(bus, at, weight):
    t = ticks(.25)
    base = 57
    phase = TAU*(base*t+1.72*(1-np.exp(-t/.014))+.47*(1-np.exp(-t/.004)))
    x = np.sin(phase)+.23*np.sin(2*phase+.3)+.14*np.sin(3*phase)
    x += .18*grain(t,600,4200)*np.exp(-t/.006)
    env = edge(t/.0015)*np.exp(-t/.074)*edge((t[-1]-t)/.043)
    bus.put(at,np.tanh(x*1.19)*env,.44*weight,0,.009)
    # Only the sustained parts breathe with the kick.
    bus.kicks.append((at,weight))


def backbeat(bus, at, weight):
    t = ticks(.146)
    low = grain(t,180,670)*np.exp(-t/.028)
    wires = grain(t,1550,7800)*np.exp(-t/.029)
    body = np.sin(TAU*(185*t+.37*(1-np.exp(-t/.008))))*np.exp(-t/.033)
    env = edge(t/.0012)*edge((t[-1]-t)/.042)
    snap = 1.72*np.tanh((low*.76+wires+body)*env/1.72)
    bus.put(at,snap,weight*.123,-.068,.054)


def hat(bus, at, level, open_hat=False):
    t = ticks(.19 if open_hat else .078)
    dry = grain(t,4500,rand(9100,12300))
    x = dry*np.exp(-t/(.047 if open_hat else rand(.011,.021)))
    bus.put(at,x*edge(t/.002)*edge((t[-1]-t)/.022),.049*level,rand(-.42,.42),.062)


class Grid:
    """A local beat grid between two edits, with fractional pickup bars."""
    def __init__(self, bus, start, end, beats):
        self.bus, self.start, self.end = bus, start, end
        self.beats = beats
        self.dt = (end-start)/beats

    def time(self, n):
        return self.start+n*self.dt

    def bass(self, b, pitch, duration, power, bite=.74):
        sub(self.bus,self.time(b),pitch,duration*self.dt,power,bite)

    def hit(self, b, pitch, power, length, pan, color, delay):
        muted(self.bus,self.time(b)+rand(-.004,.006),pitch,power,length*self.dt,
              pan,color,delay*self.dt)


def cuts(c,e):
    scene = {s['id']:s['start'] for s in c['scenes']}
    moves = [m['drop'] for m in c['moves'] if m['mode']!='hidden']
    lead = e['flood']['lead']
    return [scene['s01']+.055,scene['s02'],moves[0],moves[1],moves[2],
            scene['s08'],moves[3],scene['s10']-lead,moves[4],
            c['mergedStampHits'],moves[5],scene['s13']-lead,scene['s14'],
            moves[6],moves[7],scene['s16'],c['FILM']]


def grids(bus,c,e,counts):
    points = cuts(c,e)
    return [Grid(bus,a,b,n) for a,b,n in zip(points[:-1],points[1:],counts,strict=True)]


def breathe(bus,bed):
    # Sum only after applying the short sidechain envelope to the pad stem.
    for at,weight in bus.kicks:
        t = ticks(.224)
        i = round(at*SR)
        env = 1-.185*weight*edge(t/.01)*edge((t[-1]-t)/.214)
        bed.dry[:,i:i+len(t)] *= env
        bed.send[i:i+len(t)] *= env
    bus.dry += bed.dry
    bus.send += bed.send


def finish(bus, grid, root, chord, color):
    # Hold an open voicing while the filter closes. The tail has no pulse.
    at, span = grid.start, grid.end-grid.start
    poly(bus,at,chord,span*.48,2.04,color,attack=.04,
         release=span*.34,wide=.74,haze=.46,final=True)
    sub(bus,at,root,span*.38,1.01,.87)
    dust(bus,at,span*.61,.76,.93)


# The score. F# minor, 3+3+2 subdivisions. The single three-pitch cell
# keeps changing emphasis underneath the screen movements.
def score(c,e,bus,bed):
    # Each automatic drop occupies three eighths. End on the poster cut.
    last = c['moves'][-1]['drop']
    trim = (c['scenes'][-1]['start']-last)/(last-c['moves'][-2]['drop'])
    counts = (7.5,22,7,21,14,9,17,6.5,3.5,8,2,14,6,4,1.5*(7+trim),1)
    parts = grids(bus,c,e,counts)
    # Bass changes reframe the same top notes. The two middle voices move
    # only a step at a time. A major arrives without a dominant.
    chords = {
        'f':('F#1','C#3 A3 E4 G#4'), 'd':('D2','A2 F#3 C#4 E4'),
        's':('E2','B2 F#3 C#4 G#4'), 'a':('A1','E3 B3 C#4 E4'),
        'o':('F#1','C#3 B3 E4 G#4')}
    # Each row marks harmony entries, pad intensity, rhythm density,
    # pluck velocity and brightness for a single edit.
    plan = [
        ([(0,'o')],.85,0,.87,.79),
        ([(0,'f'),(8,'d'),(16,'o')],.72,0,.68,.55),
        ([(0,'s')],.9,2,.78,.95),
        ([(0,'f'),(8,'d'),(16,'o')],.86,2,.78,.9),
        ([(0,'d'),(8,'o')],.77,0,.56,.5),
        ([(0,'s')],.82,1,.68,.7),
        ([(0,'f'),(8,'d')],.87,2,.71,.82),
        ([(0,'s')],.98,2,.88,.98),
        ([(0,'s')],1.1,2,.76,.82),
        ([(0,'a')],1.34,3,1.02,1.42),
        ([(0,'a')],1.03,1,.62,.88),
        ([(0,'o'),(8,'d')],.7,0,.54,.48),
        ([(0,'s')],.87,1,.76,.91),
        ([(0,'o')],.96,2,.77,1.09),
        ([(0,'f'),(6,'d')],1.02,3,.43,1.23)]
    # Offbeat bass leaves headroom for the handoffs. Each phrase
    # has its own placement of quiet extra hits.
    cells = [
        [(0,0),(.75,1),(1.5,0),(2.5,2),(3,1)],
        [(.5,0),(1.5,1),(2.25,0),(3.5,2)],
        [(0,0),(1.5,1),(2,0),(2.75,2),(3.5,0)],
        [(.25,1),(1,0),(1.75,1),(3,2)]]
    pitches = ('C#4','G#3','E4')
    kicks = [(0,1.75,2.5),(0,1.5,2,3.5),(0,2,2.75),(0,1.5,2.5,3.25)]
    bar = 0
    for i,(g,(changes,power,drive,pluck,color)) in enumerate(zip(parts[:-1],plan,strict=True)):
        dt = g.dt
        for j,(b,key) in enumerate(changes):
            end = changes[j+1][0] if j+1<len(changes) else g.beats
            root,voicing = chords[key]
            span = end-b
            poly(bed,g.time(b),voicing,dt*(span-.14),power,color,
                 attack=.055 if i in (0,9,10) else .22,release=.39,
                 wide=.69 if i==9 else .47,haze=.23)
            if i==9:
                poly(bed,g.time(b),'A3 E4 B4',dt*7.5,.86,1.4,attack=.035,wide=.76)
            # Two different bass articulations alternate with the syncopation.
            for k in range(0,int(np.ceil(span)),4):
                left = span-k
                if left<.48:
                    continue
                off = .09 if drive else 0
                g.bass(b+k+off,root,min(left-.16,1.43 if drive else 2.14),
                       (.86 if drive else .62)*power,.95)
                if left>2.8 and (drive or (k//4)%2==0):
                    offset = 2.25 if drive and k==0 else 2.5
                    g.bass(b+k+offset,root,min(left-offset-.09,1.17),power*.62,.78)
        dust(bed,g.start,g.end-g.start,power*.63,.94)
        for b in range(0,int(np.ceil(g.beats)),4):
            bar += 1
            variant = (bar+i)%4
            for j,(off,index) in enumerate(cells[variant]):
                pos = b+off
                if pos>=g.beats-.17 or (not drive and j%2 and i!=0):
                    continue
                if i==1 and (b,j) in ((4,2),(8,0),(16,2)):
                    continue
                if i==14 and j!=1:
                    continue
                swing = .034 if (pos*4)%2 else 0
                tone = pitches[index]
                if i==1 and (b,j) in ((8,2),(12,2),(20,0)):
                    tone = 'E4'
                if i in (3,6) and b==8 and index==1:
                    tone = 'A3'
                if i==9 and index==1:
                    tone = 'B3'
                if i in (4,11) and j==2 and b!=4:
                    tone = 'C#3'
                # Leave the contact transients free of coincident plucks.
                if i in (3,6) and b in (4,12) and j==1:
                    continue
                extent = (.75,.5,.75,1)[variant] if drive else .75
                g.hit(pos+swing,tone,pluck*(1,.61,.8,.53,.71)[j],
                      .61 if drive else .89,(-.24,.31,.12,-.18,.07)[j],
                      color*rand(.73,1.29),extent)
            if not drive:
                continue
            # A gated pickup leads into the merge without a drum fill.
            if i==8:
                g.hit(2.26,'C#3',.75,.49,-.33,.59,.5)
            for off in kicks[variant]:
                pos = b+off
                if pos>=g.beats-.2 or (drive==1 and off!=0) or (not pos and i in (9,10)):
                    continue
                kick(bus,g.time(pos),(.91 if off in (0,2) else .59)*power)
            for off in (1,3):
                if b+off<g.beats-.08 and (drive>=2 or off==3):
                    backbeat(bus,g.time(b+off)+rand(.005,.014),.93*power)
            for step in range(1,16):
                pos = b+step/4
                if pos>=g.beats-.12 or step%4==0:
                    continue
                if step%2 and (drive<2 or (step+variant)%5>drive-1):
                    continue
                if drive==1 and step not in (6,14):
                    continue
                when = g.time(pos+.037*(step%2))+rand(-.004,.006)
                velocity = (.93 if step%4==2 else .38)*rand(.78,1.06)*power
                hat(bus,when,velocity,step==14 and variant in (1,2))
    finish(bus,parts[-1],'F#1','C#3 A3 E4 G#4 C#5',1.21)
    return dict(rides={'stamp':1.24,'writing':-4.07,'selection':-.61,'done':.42,
                      'mark':1.82,'pickup':-2.12,'work':1.36},
                checks='G#4 E4 G#4 E4',done='B3 E4',stamp='A1',
                queue='C#4 G#3 C#4 E4 C#4 A3 C#4 E4',color=1.07)


def burst(bus, at, length, band, level, pan, rise=.001, hold=.24, send=.02):
    # A soft finite collision. Normalize after shaping so very short noise
    # bursts still read consistently when their random phases change.
    t = ticks(length)
    x = grain(t, *band) * edge(t/rise) * np.exp(-t/(length*hold))
    x *= edge((t[-1]-t)/(length*.28))
    x /= max(np.std(x), .01)
    bus.put(at, 2*np.tanh(x*.5), level*rand(.91,1.09), pan, send)


def keyboard(bus, at, pan, accent, space=False):
    # Felt-lined key well, bottom contact and a separate, much quieter return.
    body = rand(300,420) * (.74 if space else 1)
    weight = accent * (1.08 if space else .86)
    burst(bus,at,rand(.027,.038),(120,body),.048*weight,pan,.0017,.29,0)
    burst(bus,at+rand(.0003,.002),rand(.005,.008),(1400,rand(3700,5400)),
          .035*weight,pan,.00065,.4,0)
    burst(bus,at+rand(.053,.087),.008,(1050,3400),.009*accent,pan,.001,.37,0)


def mouse(bus, at, pan, level):
    # The switch trips twice, with less force on the return stroke.
    for delay,weight in [(0,1),(rand(.051,.076),.57)]:
        burst(bus,at+delay,.012,(510,2450),.169*level*weight,pan,.0006,.3)
        burst(bus,at+delay+.0016,.005,(2150,6400),.107*level*weight,pan,.0004,.28)


def glass(bus, at, pan, level, tap=False):
    # Padded fingertip making contact with a rigid surface.
    length = rand(.026,.032) if tap else rand(.014,.021)
    burst(bus,at,length,(105,rand(390,555)),level*(.147 if tap else .036),pan,.002,.35,0)
    burst(bus,at+.001,.008,(780,2900),level*(.071 if tap else .016),pan,.001,.38,0)


def lift(bus, at, pan, level):
    burst(bus,at,.032,(270,1440),.102*level,pan,.002)
    burst(bus,at+.012,.14,(910,5200),.049*level,pan,.032,.33,.09)
    burst(bus,at+.041,.096,(420,2000),.037*level,pan*.66,.013,.28,.08)


def landing(bus, at, pan, level, stack=False):
    # Dense felt absorbs the attack. A short downward pitch drift gives
    # weight without sustain. Upper partials carry the hit on small speakers.
    f = rand(82,94) if stack else rand(99,116)
    t = ticks(.225 if stack else .158)
    phase = TAU*(t*f + .89*(1-np.exp(-t/.014)))
    drum = np.sin(phase)+.5*np.sin(phase*2-.55)+.28*np.sin(phase*3+.38)
    env = edge(t/.002)*np.exp(-t/(.063 if stack else .047))*edge((t[-1]-t)/.05)
    bus.put(at,drum*env,level*(.43 if stack else .36),pan*.45,.07)
    burst(bus,at,.029,(350,3100),.109*level,pan,.001,.32)
    for i in range(4 if stack else 1):
        burst(bus,at+.009+i*.013,.047,(935,rand(3800,5650)),.049*level/(1+.32*i),pan,.002,.3)


def glide(bus, at, duration, curve, level, left, right, band):
    # Sample the actual easing. Air follows the velocity of the object.
    u = np.linspace(0, 1, 501)
    def cubic(a,b):
        return 3*(1-u)**2*u*a + 3*(1-u)*u*u*b + u**3
    t = ticks(duration)
    travel = np.interp(t/duration, cubic(curve[0],curve[2]), cubic(curve[1],curve[3]))
    speed = np.gradient(travel)
    env = (speed / speed.max())**.69 * edge(t/.023) * edge((t[-1]-t)/.033)
    pan = left + (right-left)*travel
    low, high = band
    # Independent eddies follow the leading and trailing edges.
    for side in (-1,1):
        color = grain(t, low, high*.62)*(1-travel) + grain(t,low*1.22,high)*travel
        bus.put(at, color*env, level*.76, pan+side*.29, .105)


def field(bus, at, pan, level, e):
    flood = e['flood']
    glide(bus,at,flood['duration'],flood['ease'],.077*level,
          pan*1.44,-pan*1.42,(235,2230))
    t = ticks(flood['duration'])
    bloom = grain(t,87,257)*edge(t/.095)*np.exp(-t/.24)*edge((t[-1]-t)/.23)
    bus.put(at,bloom,.13*level,pan*.55,.13)


def marker(bus, at, pan, end, duration, level, e):
    # Friction varies with felt pressure. Keep it dry to suggest a close mic.
    glide(bus,at,duration,e['markerEase'],level*.06,pan,end,(840,4600))
    t = ticks(duration)
    pressure = (1+.25*np.tanh(grain(t,45,145)))*edge(t/.045)*edge((t[-1]-t)/.06)
    bus.put(at,grain(t,320,1360)*pressure,.036*level,np.linspace(pan,end,len(t)),.02)


def reward(bus, at, pan, level, pitch, done=False):
    color = bus.tones['color']
    if done:
        landing(bus,at,pan,level)
        low,high = bus.tones['done'].split()
        muted(bus,at+.023,low,.68*level,.47,-.26,color)
        muted(bus,at+.13,high,.83*level,.65,.28,color)
    else:
        burst(bus,at,.041,(890,5200),.049*level,pan,.002)
        muted(bus,at+.011,pitch,1.04*level,.29,pan,color)


def impact(bus, at, pan, level):
    # The drum settles on the new bass note of the merge.
    t = ticks(1.48)
    phase = TAU*(hz(bus.tones['stamp'])*t + 2.4*(1-np.exp(-t/.027)))
    x = np.zeros_like(t)
    for h,amp,life in [(1,.68,.36),(2,.83,.25),(3,.49,.22),(4,.23,.14),(6,.16,.09)]:
        x += amp*np.sin(phase*h+.31*h**2)*np.exp(-t/life)
    x *= edge(t/.003)*edge((t[-1]-t)/.4)
    bus.put(at,np.tanh(x),.73*level,0,.12)
    burst(bus,at,.06,(330,4700),.141*level,pan,.001,.29,.26)
    for side in (-1,1):
        burst(bus,at+.013,.18,(200,1200),.095*level,side*.55,.008,.31,.34)
        burst(bus,at+.04,.56,(2800,9800),.026*level,side*.68,.03,.31,.29)
        # A soft wash of brushes spreads outward behind the drum.
        burst(bus,at+.018,1.55,(4100,11100),.009*level,side*.79,.081,.25,.31)


def foley(bus, e, kind, at, pan, level=1, duration=None, end=0, pitch=None):
    if kind in ('key','space'):
        keyboard(bus,at,pan,level,kind=='space')
    elif kind=='mouse':
        mouse(bus,at,pan,level)
    elif kind in ('phone key','tap'):
        glass(bus,at,pan,level,kind=='tap')
    elif kind=='lift':
        lift(bus,at,pan,level)
    elif kind in ('card','stack'):
        landing(bus,at,pan,level,kind=='stack')
    elif kind=='flip':
        glide(bus,at,duration or .62,e['markerEase'],.061*level,pan,end,(420,4300))
    elif kind=='window in':
        glide(bus,at,duration or e['window']['enter'],e['outEase'],.076*level,pan,end,(260,3100))
    elif kind=='window out':
        glide(bus,at,duration or e['window']['leave'],e['inEase'],.071*level,pan,end,(235,2500))
    elif kind=='camera':
        glide(bus,at,duration or .78,e['markerEase'],.033*level,pan,end,(155,1450))
    elif kind=='flood':
        field(bus,at,pan,level,e)
    elif kind=='diff':
        burst(bus,at,.04,(440,3400),.045*level,pan,.002)
        glide(bus,at,duration or .35,e['markerEase'],.022*level,pan,end,(945,3600))
    elif kind=='writing':
        glide(bus,at,duration or .54,[0,0,1,1],.014*level,pan,end,(880,3300))
    elif kind=='marker':
        marker(bus,at,pan,end,duration or .43,level,e)
    elif kind in ('check','done'):
        reward(bus,at,pan,level,pitch,kind=='done')
    elif kind=='stamp':
        impact(bus,at,pan,level)
    else:
        raise ValueError(kind)


def effects(c, e, bus):
    start = {s['id']:s['start'] for s in c['scenes']}
    def play(*args, **kwargs):
        foley(bus,e,*args,**kwargs)
    task = c['taskCard']
    a,b,d,end = [task['landsOnBoard']-lead for lead in e['flipBeforeLanding']]
    play('flip',a,.35,.87,d-a,-.25)
    play('flip',b,.16,.64,end-b,-.32)
    play('card',end,-.23,.72)
    play('mouse',task['opens'],-.2,.84)
    play('window out',task['closes'],.18,.77,task['closed']-task['closes'],-.21)
    play('card',task['closed'],-.21,.62)
    for i,entry in enumerate(c['typing']):
        phone = i >= 2
        keys, text = entry['keys'], entry['text']
        if len(keys) != len(text):
            raise ValueError(f'{len(keys)} key times for the {len(text)} typed characters of {text!r}')
        if phone:
            play('tap',keys[0]-e['phone']['tapPeakBeforeFirstKey'],.18,1.14)
        # Pick the visible key nearest each natural keystroke. Bias toward
        # spaces, while keeping the density near ten per second.
        j = 0
        while j < len(keys):
            at = keys[j]
            accent = rand(.82,1.07)*(1.17 if j==0 or text[j-1]==' ' else 1)
            if phone:
                play('phone key',at,.19+.12*j/len(keys),accent)
            else:
                kind = 'space' if text[j]==' ' else 'key'
                play(kind,at,-.27+.45*((j%50)/50),accent)
            target = at+rand(.079,.121)
            candidates = [k for k in range(j+1,len(keys)) if at+.062 < keys[k] < at+.17]
            if not candidates:
                break
            j = min(candidates,key=lambda k:abs(keys[k]-target)-.024*(text[k]==' '))

    moves = [m for m in c['moves'] if m['mode']!='hidden']
    origins = {}
    for m,(left,right) in zip(moves[:-8],[(-.26,.23),(-.23,.25),(-.24,.21),(.32,-.32),
                                         (-.24,.25),(-.2,.22),(-.31,.04)],strict=True):
        origins[m['drop']] = right
        stack = len(m['cards'])>1
        play('lift',m['pickUp'],left,1.15 if stack else 1)
        play('camera',m['pickUp'],left,.85,m['drop']-m['pickUp'],right)
        kind = 'done' if m['to']=='Done' else ('stack' if stack else 'card')
        play(kind,m['drop'],right,1.02 if kind=='done' else 1)
    for at in c['select']:
        play('mouse',at,-.32)
    # Split the rapid queue between two players, without extra clicks.
    for i,(m,pitch) in enumerate(zip(moves[-8:],bus.tones['queue'].split())):
        pan = .32 if i%2 else 0
        origins[m['drop']] = pan
        muted(bus,m['drop'],pitch,1.04+i*.024,.47,pan,bus.tones['color']*(.8 if i%2 else 1.2))

    previous = c['scenes'][0]['actor']
    for s in c['scenes'][1:]:
        if s['actor'] != previous:
            time = s['start']-e['flood']['lead']
            drop = max(t for t in origins if t<=s['start'])
            # A hidden move behind the review window does not move the origin.
            play('flood',time,origins[drop],.77 if s['id']=='s13' else 1)
            previous = s['actor']

    for w in c['windows']:
        play('window in',w['from'],.24,1.12,end=-.14)
        play('window out',w['to']-e['window']['leave'],-.14,end=.18)
        if w['id']=='fix':
            diff = e['diff']
            for i in range(diff['lines']):
                at = w['from']+diff['afterFixWindow']+i*diff['interval']
                play('diff',at,-.23,rand(.93,1.18),diff['duration'],.11)
    phone = e['phone']
    play('window in',start['s13']+phone['enterAt'],.34,.78,phone['enter'],.13)
    play('window out',start['s14']-phone['leaveBeforeEnd']-phone['leave'],.1,.88,phone['leave'],.35)
    for at,pitch in zip(c['workpadTicks'],bus.tones['checks'].split()):
        play('check',at,-.29,.8,pitch=pitch)
    for w in c['writtenLines']:
        at = w['at']
        for duration in w['durations']:
            play('writing',at,-.17,rand(.89,1.09),duration,.14)
            at += duration
    for w,(left,right) in zip(c['highlights'],[(.04,.31),(-.28,-.1),(.05,.23),(-.29,.07)]):
        play('marker',w['at'],left,1 if w['window']=='review' else 1.37,w['duration'],right)
    play('stamp',c['mergedStampHits'],-.22)


def space(bus):
    # Compact early reflections around drums and keys. The longer,
    # darker send below carries the tails beyond the edge of the frame.
    for ch in range(2):
        source = bus.dry[ch].copy()
        for ms,level in [(8,.056),(13,-.043),(21,.033),(29,.026),(39,-.021),(55,.017)]:
            n = round((ms+rand(-1,1))*SR/1000)
            bus.dry[ch,n:] += source[:-n]*level


def narrow(x, start, end):
    # Collapse the sides and crossfade to two increasingly dark FIRs.
    i,j = round(start*SR),round(end*SR)
    n = j-i
    t = np.linspace(0,1,n,dtype='f')
    y = x[:,i:j]
    mono = y.mean(axis=0)
    y += (mono-y)*.94*edge(t*1.28)
    freq = np.fft.rfftfreq(n+4096,1/SR)
    for ch in y:
        for cutoff,position in [(2750,.0),(650,.43)]:
            h = np.exp(-(freq/cutoff)**2)
            filtered = np.fft.irfft(np.fft.rfft(ch,n+4096)*h,n+4096)[:n]
            ch += (filtered-ch)*edge((t-position)/.52)


def room(bus):
    # A small hall with discrete early walls and a diffuse stereo tail.
    # High frequencies have the shorter RT60. Use overlap-add to bound memory.
    n = 262144
    block = n//2
    t = ticks(2.52)
    shared = grain(t,320,4900)
    responses = []
    for side in (-1,1):
        body = grain(t,420,4400) + .46*shared
        air = grain(t,2400,7200)
        ir = (body*np.exp(-3.55*t) + .69*air*np.exp(-6.5*t)) * edge((t-.022)/.05)
        ir *= .72/np.linalg.norm(ir)
        for ms,weight in [(14,.23),(21,.17),(26,-.14),(31,.16),(38,-.14),(46,.12),(54,-.1),(68,.07)]:
            ir[round((ms+side*rand(-2,2))*SR/1000)] += weight
        responses.append(np.fft.rfft(ir,n))
    for i in range(0,len(bus.send),block):
        signal = np.fft.rfft(bus.send[i:i+block],n)
        out = bus.dry[:,i:i+n]
        for ch,ir in enumerate(responses):
            out[ch] += np.fft.irfft(signal*ir,n)[:out.shape[1]]
    # Trim subsonics and low mids while keeping fine contact noise clear.
    f = np.fft.rfftfreq(8192,1/SR)
    h = 1-np.exp(-(f/31)**4)
    h *= 1 - .227*np.exp(-((f-355)/211)**2) + .43*edge((f-940)/4200)
    h *= np.exp(-(f/13700)**6)
    eq = np.fft.fftshift(np.fft.irfft(h)).astype('f')
    kernel = np.fft.rfft(eq,n)
    for ch in bus.dry:
        dry = ch.copy()
        ch.fill(0)
        for i in range(0,len(ch),block):
            part = np.fft.irfft(np.fft.rfft(dry[i:i+block],n)*kernel,n)
            j = max(0,i-4096)
            out = ch[j:j+n-4096]
            out += part[j-i+4096:j-i+4096+len(out)]
    return bus.dry


def meter(x):
    # BS.1770 K filters at 48 kHz, evaluated in the frequency domain.
    # Gate overlapping 400 ms blocks on both channels together.
    n = 2**18
    z = np.exp(-2j*np.pi*np.fft.rfftfreq(n))
    h = (1.53512486-2.69169619*z+1.19839281*z*z)/(1-1.69065929*z+.73248077*z*z)
    h *= (1-2*z+z*z)/(1-1.99004745*z+.99007225*z*z)
    power = np.zeros(x.shape[1],'f')
    for i in range(0,len(power),n-8192):
        j = max(0,i-4096)
        b = power[i:i+n-8192]
        for ch in x:
            y = np.fft.irfft(np.fft.rfft(ch[j:j+n],n)*h)
            b += y[i-j:i-j+len(b)]**2
    energy = power[:len(power)//4800*4800].reshape(-1,4800).mean(axis=1)
    energy = np.convolve(energy,np.ones(4)/4,'valid')
    gated = energy[energy > 10**((-70+.691)/10)]
    return -.691+10*np.log10(gated[gated>gated.mean()*.1].mean())


def shape(c, e, x, rides):
    # Dynamics expressed relative to the film edit, with smooth crossfades.
    s = {scene['id']:scene['start'] for scene in c['scenes']}
    stamp = c['mergedStampHits']
    drops = [m['drop'] for m in c['moves'] if m['mode']!='hidden'][:7]
    relay,work,review,fix,merge,done,batch = drops
    t = ticks(c['FILM'])
    waypoints = [(0,-.52),(s['s02'],-.75),(s['s03'],-.93),(relay,.25),
                 (work,-.28),(s['s06'],.17),(review,-1.86),(s['s08'],-1.84),
                 (fix,-.9),(s['s10'],-.9),(merge,-.34),(stamp,.46),
                 (done,.42),(s['s13'],-1.75),(s['s14'],-1),(batch,-.26),
                 (s['s16'],1.15),(c['FILM'],.4)]
    gain = np.full_like(t,waypoints[0][1])
    previous = waypoints[0][1]
    for at,db in waypoints[1:]:
        gain += (db-previous)*edge((t-at+.35)/.42)
        previous = db
    # Reserve space for collisions without attenuating the whole section.
    cues = drops+[c['taskCard']['landsOnBoard'],c['taskCard']['closed']]
    for scene,last in zip(c['scenes'][1:],c['scenes']):
        if scene['actor']!=last['actor']:
            at = scene['start']-e['flood']['lead']
            if min(abs(at-cue) for cue in cues)>.15:
                cues.append(at)
    for at in cues:
        gain -= 1.6*edge((t-at+.045)/.044)*edge((at+.56-t)/.38)
    # Let the first chord speak more strongly than the following groove.
    gain += 1.52*edge((t-merge)/.54)*edge((stamp-t)/.24)
    gain += 2.82*edge((t-stamp)/.14)*edge((stamp+.77-t)/.48)
    beat = (done-stamp)/8
    gain -= edge((t-stamp-beat)/beat)*edge((done-t)/.46)*(
        .78+.94*edge((stamp+4*beat-t)/beat))
    # Short fader rides around the established Foley. Keep the physical
    # takes intact as the notes and drum attacks move between arrangements.
    def ride(at, length, db, ramp=.21):
        i = max(0,round((at-ramp)*SR))
        j = round((at+length+ramp)*SR)
        u = t[i:j]-at
        gain[i:j] += db*edge(1+u/ramp)*edge(1+(length-u)/ramp)
    ride(c['typing'][1]['keys'][0],.41,rides['writing'],.31)
    ride(c['moves'][0]['pickUp'],.36,2.08)
    ride(c['typing'][0]['keys'][0],.39,-1.38)
    ride(relay+.29,.32,-2.46)
    ride(review,.42,3.31)
    ride(fix,.36,.28)
    ride(work,.36,rides['work'])
    ride(c['workpadTicks'][-1],.39,-1.85)
    ride(c['highlights'][0]['at'],.45,rides['mark'])
    ride(c['highlights'][2]['at'],.36,1.98)
    ride(c['moves'][5]['pickUp'],.35,rides['pickup'])
    ride(s['s16'],.4,-1.72)
    ride(stamp,.46,rides['stamp'],.18)
    ride(done,.41,rides['done'])
    ride(c['typing'][2]['keys'][0]-.05,.51,-5.15,.28)
    ride(c['select'][0],.71,rides['selection'])
    x *= 10**(gain/20)
    # Mute the preceding reverb, then open cleanly.
    narrow(x,s['s10'],stamp)
    before = t < stamp
    x[:,before] *= edge((stamp-.185-t[before])/.23)
    # Let the drum own the downbeat. The synth enters just behind it.
    after = t[~before]-stamp
    x[:,~before] *= edge(after/.004)*(.59+.41*edge(after/.066))


def master(m, fx):
    mix = m+fx
    size = SR//1000
    # Short, linked RMS compression followed by a lookahead peak envelope.
    blocks = np.pad(mix, ((0,0),(0,-mix.shape[1]%size))).reshape(2,-1,size)
    rms = np.sqrt(np.mean(blocks**2,axis=(0,2)))
    def follow(values, attack, release):
        env = np.empty_like(values)
        prev = 0
        for i,value in enumerate(values):
            prev += (value-prev)*(attack if value > prev else release)
            env[i] = prev
        return env
    reduction = follow(np.maximum(0,20*np.log10(np.maximum(rms,.0001)/.188))*.105,.050,.008)
    points = (np.arange(len(rms))+.5)*size
    def curve(values):
        return np.interp(np.arange(mix.shape[1]),points,values).astype('f')
    base = 10**(-reduction/20)
    gain = 10**((-16-meter(mix*curve(base)))/20)
    peak = np.max(np.abs(blocks),axis=(0,2))
    for _ in range(2):
        need = np.maximum(0,20*np.log10(np.maximum(peak*gain*base,.0001))+3.22)
        # Ramp into transients over 3 ms. Recover quickly enough that
        # the sustained chord behind an impact doesn't disappear.
        ahead = np.maximum.reduce([np.roll(need,k)*w for k,w in
                                   [(-4,.24),(-3,.54),(-2,.83),(-1,1),(0,1),(1,1)]])
        limit = follow(ahead,1,.037)
        g = curve(gain*base*10**(-limit/20))
        gain *= 10**((-16-meter(mix*g))/20)
    print(f'Compression and peak control, max {max(reduction):.2f} and {max(limit):.2f} dB')
    print(f'{100*np.mean(need>1):.2f}% of 1 ms blocks needed over 1 dB of peak control')
    # Remove the tiny DC bias from the gain envelopes without altering silence.
    def centered(x):
        x *= g
        weight = np.minimum(1,np.abs(x)*300)
        x -= weight * (x.sum(axis=1,dtype='d')/weight.sum(axis=1,dtype='d').clip(1))[:,None]
        return x
    return centered(m),centered(fx)


def save(path,x):
    with wave.open(str(path),'wb') as out:
        out.setparams((2,2,SR,x.shape[1],'NONE',''))
        out.writeframes(x.T.astype('<i2').tobytes())


def render(source,path):
    c = json.loads(source.read_text())
    e = json.loads(source.with_name('extra-cues.json').read_text())
    R.bit_generator.state = np.random.default_rng(SEED).bit_generator.state
    bus, bed = Bus(c['FILM']), Bus(c['FILM'])
    tones = score(c,e,bus,bed)
    breathe(bus,bed)
    del bed
    space(bus)
    music = room(bus)
    shape(c,e,music,tones['rides'])
    # An independent seed keeps the physical takes when the music changes.
    R.bit_generator.state = np.random.default_rng(SEED+1).bit_generator.state
    bus = Bus(c['FILM'])
    bus.tones = tones
    effects(c,e,bus)
    fx = room(bus)
    t = ticks(c['FILM'])
    mask = edge((c['FILM']-t-.1)/.38)*edge((t-.026)/.02)
    music *= mask*MUSIC_LEVEL
    fx *= mask*EFFECTS_LEVEL
    m,fx = master(music,fx)
    def pcm(x):
        dither = R.random(x.shape,dtype='f')-R.random(x.shape,dtype='f')
        return np.rint(x*32768+dither*np.minimum(1,np.abs(x)*32768))
    data = pcm(m)+pcm(fx)
    if np.max(np.abs(data)) >= 32767:
        raise ValueError('The mix is too loud for a 16-bit file')
    save(path,data)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('cues',type=Path)
    parser.add_argument('out',type=Path)
    args = parser.parse_args()
    render(args.cues,args.out)
