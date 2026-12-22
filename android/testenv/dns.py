"""A network's resolver whose answers never fit in UDP: the names under
big.test have 100 addresses, 203.0.113.1-100, told only over TCP; UDP gets
the truncated flag. The rest is refused, so the tunnel asks DoH."""
import socketserver, struct, threading

NAME = b"\x03big\x04test\x00"
A = 1

def answer(q, tcp):
    end = q.index(0, 12) + 1
    question, qtype = q[12:end + 4], struct.unpack("!H", q[end:end + 2])[0]
    flags, records = 0x8180, []
    if not q[12:end].lower().endswith(NAME):
        flags |= 5
    elif qtype == A and tcp:
        records = [b"\xc0\x0c" + struct.pack("!HHIH4B", A, 1, 300, 4, 203, 0, 113, i) for i in range(1, 101)]
    elif qtype == A:
        flags |= 0x0200
    return q[:2] + struct.pack("!HHHHH", flags, 1, len(records), 0, 0) + question + b"".join(records)

class UDP(socketserver.BaseRequestHandler):
    def handle(self):
        q, sock = self.request
        sock.sendto(answer(q, tcp=False), self.client_address)

class TCP(socketserver.StreamRequestHandler):
    def handle(self):
        while size := self.rfile.read(2):
            a = answer(self.rfile.read(struct.unpack("!H", size)[0]), tcp=True)
            self.wfile.write(struct.pack("!H", len(a)) + a)

threading.Thread(target=socketserver.ThreadingUDPServer(("", 53), UDP).serve_forever).start()
socketserver.ThreadingTCPServer(("", 53), TCP).serve_forever()
