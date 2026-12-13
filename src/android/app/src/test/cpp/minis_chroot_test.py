"""Offline arm64 musl verification. No su, mount, unshare, chroot or device APIs."""
import array
import hashlib
import os
from pathlib import Path
import socket
import select
import struct
import subprocess as sp
import tempfile

main = Path(__file__).resolve().parents[2] / 'main'
source = main / 'cpp/minis_chroot.c'
shipped = main / 'jniLibs/arm64-v8a/libminischroot.so'
cc = ['gcc', '-std=c11', '-Os', '-Wall', '-Wextra', '-Werror', '-static-pie',
      '-fPIE', '-fstack-protector-strong', '-Wl,-z,max-page-size=65536,-z,relro,-z,now', '-s']


def field(s):
    return struct.pack('>I', len(s)) + s


def exercise(binary, wd, mode):
    client, server = socket.socketpair()
    client.settimeout(4)
    a, b = os.pipe()
    c, d = os.pipe()
    e, f = os.pipe()
    fresh = mode == 'fresh'
    if fresh:
        os.close(a)
        a = os.open('/dev/null', os.O_RDONLY)
    with sp.Popen([binary, str(server.fileno()), str(int(not fresh))], pass_fds=[server.fileno()]) as p:
        server.close()
        assert client.recv(1) == b'M'
        client.sendmsg([b'P'], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array('i', [a,d,d if fresh else f]))])
        for fd in (a, d, f):
            os.close(fd)
        assert client.recv(1) == b'F'
        command = b'read line; printf "%s:%s:%s" "$PWD" "$line" "$TEST"; printf diagnostic >&2; exit 37'
        cwd = b'bad' if mode == 'relative' else os.fsencode(wd)
        frame = field(cwd) + field(command) + field(b'TEST=hello world') + field(b'')
        client.sendall(frame + (b'' if mode == 'truncated' else b'!'))
        if mode in ('commit','fresh'): assert client.recv(1) == b'C'
        if not fresh:
            os.write(b, b'protocol\n')
        os.close(b)
        if mode == 'truncated':
            client.close()
        ok = mode in ('commit', 'fresh')
        assert p.wait(timeout=4) == (37 if ok else 125)
        out = cwd + (b'::hello worlddiagnostic' if fresh else b':protocol:hello world')
        assert os.read(c, 512) == (out if ok else b'')
        assert os.read(e, 128) == (b'diagnostic' if mode == 'commit' else b'')
        os.close(c)
        os.close(e)
        client.close()


def tty(binary, wd):
    client, server = socket.socketpair()
    client.settimeout(4)
    with sp.Popen([binary, str(server.fileno()), '2'], pass_fds=[server.fileno()]) as p:
        server.close()
        assert client.recv(1) == b'M'
        byte, anc, *_ = client.recvmsg(1, socket.CMSG_SPACE(4))
        assert byte == b'T' and anc[0][:2] == (socket.SOL_SOCKET, socket.SCM_RIGHTS)
        m, = struct.unpack('i', anc[0][2])
        assert os.isatty(m) and client.recv(1) == b'F'
        client.sendall(field(os.fsencode(wd)) + field(b'') + field(b'TERM=xterm') + field(b'') + b'!')
        assert client.recv(1)==b'C'
        os.write(m, b'test -t 0 && test -t 1 && test -t 2 && exit 19; exit 1\r')
        assert select.select([m], [], [], 4)[0]
        assert p.wait(timeout=4) == 19
        os.close(m)
        client.close()


with tempfile.TemporaryDirectory() as work:
    binary = Path(work) / 'helper'
    sp.run([*cc, source, '-o', binary], check=True)
    for arg in ('', '../x', '.', 'bad;shell', 'bad/path', 'a' * 129):
        assert sp.run([binary, 'test', 'pkg', arg, '1', '0', '1']).returncode == 125
    print('Rebuilt:', hashlib.sha256(binary.read_bytes()).hexdigest())
    print('Shipped:', hashlib.sha256(shipped.read_bytes()).hexdigest())
    assert shipped.read_bytes() == binary.read_bytes()
    test = source.read_text().replace('int main(int argc', 'int setup_unused(int argc')
    test = test.replace('#define SHELL "/system/bin/sh"', '#define SHELL "/bin/sh"')
    test = test.replace('    CHECK((!private_pid || getpid()==1) && getuid()==uid && geteuid()==uid && uid!=0);', '')
    test += '\nint main(int n, char **v){ CHECK(n==3); int fd=atoi(v[1]); CHECK(!fcntl(fd,F_SETFD,FD_CLOEXEC)); init_guest(fd,atoi(v[2])); }\n'
    sp.run([*cc, '-x', 'c', '-', '-o', binary], input=test.encode(), check=True)
    wd = Path(work) / '目录 with spaces'
    wd.mkdir()
    for mode in ('commit', 'fresh', 'truncated', 'relative'):
        exercise(binary, wd, mode)
        print('passed', mode)
    tty(binary, wd)
    print('passed PTY')
