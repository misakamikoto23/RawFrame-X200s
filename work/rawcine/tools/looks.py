"""Export Standard 709 and fourteen creative transforms for every RawFrame Log profile.

python -B looks.py D:\\RawFrame\\looks
Desktop cubes use normalized lattice endpoints and floating-point outputs.
The phone evaluates a 10-bit-indexed lattice and quantizes the nodes to 8 bits.
These transforms are complete Log-to-display LUTs, applied once to full-range RGB.
The six original film approximations model colour and contrast only, with no
grain, halation or measured stock calibration. No external LUT data is used.
"""
from pathlib import Path
import math
import sys
from monitor_lut import PROFILES, MATRICES, linear, oetf


NAMES = {2: "Amber", 3: "Mono", 4: "Air", 5: "Teal", 6: "Neon", 7: "Bleach",
         8: "Portrait", 9: "Chrome", 10: "NegD", 11: "NegT", 12: "Print",
         13: "50D", 14: "500T", 15: "K64", 16: "Standard709"}
TITLES = {10: "Neg D", 11: "Neg T", 16: "Standard 709"}


def standard(scene):
    """Gentle midtone lift and a tangent shoulder followed by a continuous 709 OETF."""
    if scene <= 0:
        return 0.
    x = 1.5*scene/(1+2*scene/3) if scene <= .75 else 1-.25/(1+8*(scene-.75)/3)
    return 4.5*x if x < .018053968510807 else 1.09929682680944*x**.45-.09929682680944


def luma(r, g, b):
    return .2126*r + .7152*g + .0722*b


def smooth(u):
    u = min(1., max(0., u))
    return u*u*(3-2*u)


def bounded(u):
    if u < .012:
        return .012/(1+(.012-u)/.012)
    if u > .975:
        return 1-.025/(1+(u-.975)/.025)
    return u


def creative(r, g, b, look):
    """The six 1.3.1 transforms. Keep the formulas in sync with LogMonitor.Cube."""
    red, green, blue = max(0., r-max(g,b)), max(0., g-max(r,b)), max(0., b-max(r,g))
    cyan, yellow, magenta = max(0., min(g,b)-r), max(0., min(r,g)-b), max(0., min(r,b)-g)
    orange = 2*max(0., min(r-g,g-b))
    skin = smooth((orange-.025)/.195)*(1-smooth((r-b-.38)/.34))
    y = luma(r,g,b)
    t, p = y*(1-y), 2*y-1
    m = 4*t
    lo, hi, dr, dg, db = m*(1-y), m*y, r-y, g-y, b-y
    if look == 4:
        a, s = .036+.946*(y+t*(.49-.13*p)), .78+.07*m
        r = a+s*dr-.064*green-.080*blue-.032*cyan+.017*yellow+.005*(1-y)-.025*lo+.040*red
        g = a+s*dg+.035*blue+.025*green+.030*cyan+.010*(1-y)+.014*m
        b = a+s*db+.190*green+.018*blue+.069*yellow+.020*(1-y)+.022*m
    elif look == 5:
        a, s = .011+.972*(y+t*(.025+.38*p)), 1.02-.20*skin
        r = a+s*dr-.070*lo+.059*hi+.095*orange+.038*red-.059*green+.013*y
        g = a+s*dg+.045*lo+.012*hi+.014*orange+.044*blue-.047*green
        b = a+s*db+.074*lo-.077*hi-.066*orange+.165*green+.046*cyan-.025*y
    elif look == 6:
        a, s = .002+.977*(y+t*(-.09+.54*p)), 1.12+.06*m
        r = a+s*dr-.014*lo+.094*hi+.012*y+.128*red+.168*blue+.182*magenta-.055*cyan
        g = a+s*dg+.029*lo-.091*hi-.032*y-.086*red-.090*blue-.140*green+.079*cyan
        b = a+s*db+.128*lo+.114*hi+.014*y+.104*blue+.154*red+.242*green+.118*cyan
    elif look == 7:
        a, s = .011+.971*(y+t*(-.028+.71*p)), .39+.068*red-.092*m
        r = a+s*dr-.037*lo-.014*hi+.050*red+.024*yellow-.075*green
        g = a+s*dg+.003*lo+.009*hi+.006*y+.014*cyan-.055*green
        b = a+s*db+.045*lo+.019*hi+.010*y+.025*cyan+.016*blue+.025*yellow
    elif look == 8:
        a, s = .031+.943*(y+t*(.245-.102*p)), .856-.108*skin
        r = a+s*dr+.028*m+.019*y+.022*skin+.074*red+.032*yellow
        g = a+s*dg+.001*m-.007*y+.010*skin-.040*green-.017*red
        b = a+s*db+.016*lo-.045*hi-.043*y+.021*skin+.026*red+.047*green
    elif look == 9:
        a, s = .002+.979*(y+t*(.055+.62*p)), 1.22-.11*m
        r = a+s*dr-.006*lo+.021*hi+.006*y+.117*red-.098*green+.059*yellow+.015*magenta
        g = a+s*dg+.028*lo+.009*hi+.010*y-.190*green-.071*red-.063*blue
        b = a+s*db+.016*lo-.052*hi-.014*y-.041*red-.026*green+.065*blue-.094*yellow
    else:
        raise ValueError("Unknown creative look")
    return bounded(r), bounded(g), bounded(b)


def layer(exposure, midpoint, slope):
    """Normalized layer response, a sigmoid on log exposure with a toe and shoulder."""
    if exposure <= 0:
        return 0.
    d = (exposure/midpoint)**slope
    return d/(1+d)


def negative(x, mid, slope, slow):
    """Normalized rising density after base subtraction. Slower layer protects highlights."""
    return (1-slow)*layer(x,mid,slope)+slow*layer(x,mid*4.2,.79)


DARK_SLIDE = 10**(-3.15/2.25)


def slide(x, mid, slope):
    """Falling density, relative projected transmission and display black compensation."""
    density = .20+3.15*(1-layer(x,mid,slope))
    projected = 10**((.20-density)/2.25)
    return (projected-DARK_SLIDE)/(1-DARK_SLIDE)


def stock(r, g, b, look):
    """Original interpretations of daylight and tungsten negatives and daylight reversal.

    Inputs are already white-balanced. Optical density, layer responses and print choices
    are approximations for display, not measurements of a specific physical stock.
    """
    if look == 13:
        a = negative(.945*r+.045*g+.010*b,.192,.986,.12)
        c = negative(.029*r+.950*g+.021*b,.195,.976,.12)
        d = negative(.011*r+.061*g+.928*b,.199,.959,.12)
    elif look == 14:
        a = negative(.930*r+.056*g+.014*b,.216,1.096,.29)
        c = negative(.046*r+.928*g+.026*b,.198,1.046,.29)
        d = negative(.016*r+.074*g+.910*b,.183,.951,.29)
    elif look == 15:
        a = slide(.948*r+.042*g+.010*b,.085,1.700)
        c = slide(.031*r+.946*g+.023*b,.088,1.657)
        d = slide(.012*r+.066*g+.922*b,.091,1.614)
    else:
        raise ValueError("Unknown film interpretation")
    y = luma(a,c,d)
    t = y*(1-y)
    curve = t*(2*y-1)
    dr,dg,db,lo,hi = a-y,c-y,d-y,4*t*(1-y),4*t*y
    red,leaf,blue = max(0.,a-max(c,d)),max(0.,c-max(a,d)),max(0.,d-max(a,c))
    if look == 13:
        skin = smooth(11*max(0.,min(a-c,c-d)))
        base,s = .010+.985*(y+.19*curve),1.09-.13*skin
        r = base+s*dr-.026*dg+.011*hi+.018*skin-.041*blue
        g = base+s*dg+.016*dr+.006*lo+.028*blue+.032*leaf
        b = base+s*db+.021*dg+.014*lo-.014*hi-.054*leaf+.024*blue
    elif look == 14:
        lamp = max(0.,a-d)*smooth(2*y)
        base,s = .006+.985*(y+.21*curve),1.17-.24*y
        r = base+s*dr-.032*lo+.045*hi+.108*lamp-.053*blue
        g = base+s*dg-.020*lo+.020*hi-.056*red+.073*blue
        b = base+s*db+.112*lo-.051*hi-.062*lamp+.082*leaf+.051*blue
    else:
        base,s = .001+.993*y,1.055+.16*t
        r = base+s*dr+.091*red-.042*leaf+.030*hi
        g = base+s*dg-.086*red-.070*leaf-.097*blue+.008*hi
        b = base+s*db-.026*red-.072*leaf+.093*blue-.029*hi
    return bounded(r),bounded(g),bounded(b)


def film(r, g, b, look):
    """Model linear-light sensitivity overlap, layer density and a positive print."""
    if look >= 13:
        return stock(r,g,b,look)
    if look == 10:
        a = layer(.921*r+.063*g+.016*b,.217,.826)
        c = layer(.038*r+.927*g+.035*b,.209,.790)
        d = layer(.016*r+.087*g+.897*b,.214,.774)
    elif look == 11:
        a = layer(.919*r+.064*g+.017*b,.277,1.035)
        c = layer(.046*r+.918*g+.036*b,.253,.985)
        d = layer(.027*r+.112*g+.861*b,.213,.886)
    elif look == 12:
        a = layer(.958*r+.032*g+.010*b,.231,1.025)
        c = layer(.020*r+.960*g+.020*b,.231,1.025)
        d = layer(.006*r+.061*g+.933*b,.231,1.025)
    else:
        raise ValueError("Unknown film look")
    y = luma(a,c,d)
    t = y*(1-y)
    curve = t*(2*y-1)
    dr,dg,db,lo,hi = a-y,c-y,d-y,4*t*(1-y),4*t*y
    if look == 10:
        skin = smooth(12*max(0.,min(a-c,c-d)))
        leaf = max(0.,c-max(a,d))
        base,s = .029+.933*(y+.11*curve),.99-.17*skin
        r = base+s*dr-.048*dg-.056*lo+.048*hi+.012*skin
        g = base+s*dg+.040*dr+.022*lo+.011*hi+.006*skin
        b = base+s*db-.029*dr+.028*lo-.052*hi+.122*leaf+.010*skin
    elif look == 11:
        amber = max(0.,min(a,c)-d)
        base = .009+.974*(y+.30*curve)
        r = base+1.10*dr-.042*dg+.039*db-.040*lo+.032*hi+.054*amber
        g = base+1.016*dg-.022*dr+.010*db+.001*lo-.025*hi-.070*amber
        b = base+.97*db-.041*dr+.069*lo-.045*hi+.178*amber
    else:
        base,s = .003+.992*(y+.56*curve),1.12+.72*t
        r = base+s*dr+.065*(dg-db)+.220*curve
        g = base+s*dg+.028*(db-dr)+.024*curve
        b = base+s*db+.032*(dr-dg)-.208*curve
    return bounded(r),bounded(g),bounded(b)


def display_look(r, g, b, look):
    """The arguments are linear Rec.709/sRGB channels after profile conversion."""
    if look == 16:
        return standard(r), standard(g), standard(b)
    if look == 1:
        return oetf(r), oetf(g), oetf(b)
    if look >= 10:
        return film(r,g,b,look)
    if look == 3:
        u = oetf(luma(r, g, b))
        v = .006 + .988*(u + .66*u*(1-u)*(2*u-1))
        return v, v, v
    r, g, b = oetf(r), oetf(g), oetf(b)
    if look != 2:
        return creative(r, g, b, look)
    y = luma(r, g, b)
    t = min(1., max(0., (y-.10)/.80))
    t = t*t*(3-2*t)
    return (.026 + .934*(y + .92*(r-y)) - .009 + .044*t,
            .026 + .934*(y + .92*(g-y)) + .002 + .006*t,
            .026 + .934*(y + .92*(b-y)) + .026 - .064*t)


def node(profile, look, x, y, z, ev_tenths=0):
    """Convert a decoded scene-linear node. Exposure precedes the look response."""
    m = MATRICES[profile]
    gain = 2**(max(-30, min(30, ev_tenths))/10) if ev_tenths else 1.
    return display_look((m[0][0]*x + m[0][1]*y + m[0][2]*z)*gain,
                        (m[1][0]*x + m[1][1]*y + m[1][2]*z)*gain,
                        (m[2][0]*x + m[2][1]*y + m[2][2]*z)*gain, look)


def save(path, profile, look):
    values = [linear(i*1023/32, profile) for i in range(33)]
    with path.open("w", encoding="ascii", newline="\n") as out:
        out.write(f'TITLE "RawFrame {profile} {TITLES.get(look,NAMES[look])}"\n')
        out.write(f"# Full-range {profile} RGB to Rec.709 display. Apply once. RawFrame original.\n")
        out.write("LUT_3D_SIZE 33\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n")
        for z in values:
            for y in values:
                for x in values:
                    out.write("%.8f %.8f %.8f\n" % node(profile, look, x, y, z))
    rows = [tuple(map(float, line.split())) for line in path.read_text(encoding="ascii").splitlines()[5:]]
    if len(rows) != 33**3 or not all(len(v)==3 and all(0 <= c <= 1 for c in v) for v in rows):
        raise ValueError("Invalid cube size or range")
    if look == 3 and not all(r==g==b for r, g, b in rows):
        raise ValueError("Monochrome channel mismatch")
    gray = rows[::1123]
    if any(a>b for row, following in zip(gray, gray[1:]) for a,b in zip(row, following)):
        raise ValueError("Neutral reversal")
    if look==2 and not (gray[0][0]<gray[0][2] and gray[-1][0]>gray[-1][2]):
        raise ValueError("Warm/cool split polarity")
    # Compare the floating desktop diagonal to the display's 8-bit integer lattice.
    phone = []
    for i in range(33):
        v = linear(min(1023, i*32), profile)
        phone.append(tuple(math.floor(t*255+.5) for t in node(profile, look, v, v, v)))
    worst = 0.
    for code in range(1024):
        i, f = divmod(code, 32)
        u = code*32/1023
        j = min(31, int(u))
        for c in range(3):
            value = ((32-f)*phone[i][c]+f*phone[i+1][c]+16)//32
            ref = gray[j][c] + (gray[j+1][c] - gray[j][c])*(u-j)
            worst = max(worst, abs(value-255*ref))
    print(f"{path.name}   {len(rows)} nodes   max neutral delta {worst:.3f} display codes")


def main():
    directory = Path(sys.argv[1]) if len(sys.argv)>1 else Path.cwd()/"looks"
    directory.mkdir(parents=True, exist_ok=True)
    for profile in PROFILES:
        for look, name in NAMES.items():
            save(directory / f"RawFrame_{profile}_{name}.cube", profile, look)


if __name__ == "__main__":
    main()
