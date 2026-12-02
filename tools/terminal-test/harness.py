"""Run mc (arm64, via qemu-user) in a pty with a terminal emulator (pyte) and send mouse clicks.
Used to reproduce terminfo/mouse problems without the phone. See tools/terminal-test/README.md."""
import os, pty, sys, time, select, fcntl, termios, struct, signal, pyte, subprocess, shutil

# Working directory with the (arm64) mc binary and share/mc; override with MCT_DIR.
MCT = os.environ.get('MCT_DIR', '/tmp/mct')

def run(terminfo_dir, term, events, label, wait=3.0):
    env = dict(os.environ)
    env.update(TERM=term, HOME=MCT + '/home', MC_DATADIR=MCT + '/share/mc', LANG='en_US.UTF-8', LC_ALL='C.UTF-8')
    env.pop('TERMINFO_DIRS', None)
    if terminfo_dir:
        env['TERMINFO'] = terminfo_dir
    else:
        env.pop('TERMINFO', None)
    os.makedirs(MCT + '/home', exist_ok=True)
    pid, fd = pty.fork()
    if pid == 0:
        os.chdir(MCT)
        os.execvpe(CMD[0], CMD, env)
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack('HHHH', 24, 80, 0, 0))
    screen = pyte.Screen(80, 24)
    stream = pyte.ByteStream(screen)
    raw = b''
    def pump(t):
        nonlocal raw
        end = time.time() + t
        while time.time() < end:
            r, _, _ = select.select([fd], [], [], 0.1)
            if r:
                try:
                    d = os.read(fd, 65536)
                except OSError:
                    return
                if not d: return
                raw += d
                stream.feed(d)
    pump(wait)
    first = list(screen.display)
    mouse_on = b'\x1b[?1000h' in raw or b'\x1b[?1002h' in raw
    sgr_req = b'\x1b[?1006h' in raw
    for ev in events:
        os.write(fd, ev)
        pump(0.6)
    final = list(screen.display)
    try:
        os.kill(pid, signal.SIGKILL); os.waitpid(pid, 0)
    except Exception: pass
    menu_open = any('Listing mode' in l or 'Quick view' in l and 'Left' not in l for l in final[1:8])
    print('=== %s | TERM=%s TERMINFO=%s' % (label, term, terminfo_dir))
    print('mouse tracking requested:', mouse_on, '| 1006 requested:', sgr_req, '| initial UI drawn:', 'Left' in first[0])
    print('menu opened after click:', any('Listing mode' in l for l in final))
    print('\n'.join(l.rstrip() for l in final[:5]))
    print('...')
    print('\n'.join(l.rstrip() for l in final[-4:]))
    return final

EXTRA = []
# Command to run in the pty: default is the arm64 mc under qemu; tests of a launcher wrapper set
# harness.CMD = ['/bin/sh', '/path/to/wrap_mc'].
CMD = ['qemu-aarch64-static', './mc']
if __name__ == '__main__':
    pass
