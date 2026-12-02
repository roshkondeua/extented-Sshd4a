"""Mouse matrix: terminfo variants x mouse protocols against mc. Usage: python3 mouse-matrix.py
Needs: qemu-user-static, ncurses-bin (tic/infocmp), pip install pyte; MCT_DIR with mc + share/mc."""
import os, sys, subprocess, io, contextlib
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import harness

MCT = harness.MCT
SGR = [b'\x1b[<0;3;1M', b'\x1b[<0;3;1m']                       # click on the "Left" menu, SGR (1006)
X10 = [b'\x1b[M' + bytes([32, 35, 33]), b'\x1b[M' + bytes([35, 35, 33])]  # same, X10


def build(variant, mod):
    """Compile xterm from the host terminfo with mod() applied to the infocmp source."""
    d = os.path.join(MCT, 'ti_' + variant)
    os.makedirs(d, exist_ok=True)
    src = subprocess.run(['infocmp', '-1', 'xterm'], capture_output=True, text=True).stdout
    p = os.path.join(d, 'src')
    open(p, 'w').write(mod(src))
    subprocess.run(['tic', '-o', d, p], check=True)
    return d


variants = {
    'system (kmous=ESC[<)': '/usr/share/terminfo',
    'kmous=ESC[M': build('kmousM', lambda s: s.replace('kmous=\\E[<,', 'kmous=\\E[M,')),
    'no kmous': build('nokmous', lambda s: '\n'.join(l for l in s.split('\n') if 'kmous=' not in l)),
}
for label, ti in variants.items():
    for pname, ev in (('SGR', SGR), ('X10', X10)):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            final = harness.run(ti, 'xterm', ev, label)
        menu = any('File listing' in l for l in final) and any('Quick view' in l for l in final)
        garbage = any(';1M' in l or '[<' in l for l in final)
        print('%-22s %-4s menu opened: %-5s garbage in input line: %s' % (label, pname, menu, garbage))
