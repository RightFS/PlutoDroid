"""Local debug transport for an Android emulator. Requires pyusb and libusb."""
import secrets
import socket
import struct
import subprocess
import sys
import traceback

import usb.core
import usb.util


def session(conn, token):
    conn.settimeout(20)
    with conn.makefile('rb') as stream:
        if not secrets.compare_digest(stream.read(len(token)), token):
            return
        dev = usb.core.find(idVendor=0x0456, idProduct=0xb673)
        if dev is None:
            raise RuntimeError("Pluto not connected")
        iface = next(i for i in dev.get_active_configuration() if
                     i.iInterface and usb.util.get_string(dev, i.iInterface) == 'IIO')
        read_ep, write_ep = list(iface)[:2]
        idx = iface.bInterfaceNumber
        usb.util.claim_interface(dev, idx)
        try:
            for request in (0, 1):
                dev.ctrl_transfer(0x41, request, 0, idx, None, 1500)
            conn.sendall(b'Y')
            bulk = False
            while True:
                header = stream.read(4)
                if not header:
                    return
                size, = struct.unpack('>I', header)
                if size > 16384:
                    raise ValueError('Invalid frame')
                if size:
                    data = stream.read(size)
                    if len(data) != size or write_ep.write(data, 2000) != size:
                        raise IOError('short write')
                    bulk = data.startswith(b'READBUF ')
                else:
                    data = bytes(read_ep.read(16384, 3000))
                    if bulk and data == b'131072\n':
                        # Aggregate the separate count, mask and data packets for the emulator.
                        bulk = False
                        data += bytes(read_ep.read(16384, 3000))
                        data += bytes(read_ep.read(131072, 3000))
                    conn.sendall(struct.pack('>I', len(data)) + data)
        finally:
            try:
                dev.ctrl_transfer(0x41, 2, 0, idx, None, 1500)
            finally:
                usb.util.dispose_resources(dev)


if __name__ == '__main__':
    token = secrets.token_hex(32).encode()
    with socket.socket() as server:
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(('127.0.0.1', 39433))
        server.listen(1)
        subprocess.run(['adb', '-s', sys.argv[1], 'shell',
                        'run-as org.plutodroid sh -c "umask 077; cat > bridge.key; chmod 600 bridge.key"'], input=token, check=True)
        print('Ready for emulator', flush=True)
        while True:
            client, _ = server.accept()
            with client:
                try:
                    session(client, token)
                except Exception:
                    traceback.print_exc()
