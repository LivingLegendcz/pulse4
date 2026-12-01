#!/usr/bin/env python3
"""
SMOKE-ONLY: Pulse4 Local TCP Broadcast Relay (Kotlin <-> Kotlin).
WARNING: This is a raw HDLC TCP broadcast relay and does NOT parse or verify
the Reticulum/LXMF protocol. It MUST NOT be used as an interop test.
For real RNS/LXMF 1.6.0/1.3.0 interop testing, use tools/rns-interop/.
"""
import argparse
import collections
import socket
import select

DEFAULT_PORT = 4242
DEFAULT_HOST = "127.0.0.1"
MAX_CLIENT_QUEUE_BYTES = 2 * 1024 * 1024


def main():
    parser = argparse.ArgumentParser(description="Pulse4 local smoke-only HDLC TCP relay")
    parser.add_argument("--host", default=DEFAULT_HOST, help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="Bind port (default: 4242)")
    args = parser.parse_args()

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((args.host, args.port))
    server.listen(10)
    server.setblocking(False)

    print(f"[RNS Hub] Listening on {args.host}:{args.port}")
    clients = []
    send_queues = {}
    queued_bytes = {}

    def drop_client(sock):
        if sock in clients:
            clients.remove(sock)
        send_queues.pop(sock, None)
        queued_bytes.pop(sock, None)
        try:
            sock.close()
        except Exception:
            pass

    try:
        while True:
            writable_candidates = [c for c in clients if send_queues.get(c)]
            readable, writable, exceptional = select.select(
                [server] + clients, writable_candidates, clients, 0.5
            )

            for s in readable:
                if s is server:
                    client_sock, client_addr = server.accept()
                    client_sock.setblocking(False)
                    client_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    clients.append(client_sock)
                    send_queues[client_sock] = collections.deque()
                    queued_bytes[client_sock] = 0
                    print(f"[RNS Hub] New client connected: {client_addr} (total: {len(clients)})")
                else:
                    try:
                        data = s.recv(65536)
                        if data:
                            for other in list(clients):
                                if other is not s:
                                    if queued_bytes.get(other, 0) + len(data) > MAX_CLIENT_QUEUE_BYTES:
                                        print("[RNS Hub] Dropping slow client exceeding send queue limit")
                                        drop_client(other)
                                        continue
                                    send_queues[other].append(data)
                                    queued_bytes[other] = queued_bytes.get(other, 0) + len(data)
                        else:
                            print(f"[RNS Hub] Client disconnected (total: {len(clients) - 1})")
                            drop_client(s)
                    except Exception as e:
                        print(f"[RNS Hub] Recv error: {e}")
                        drop_client(s)

            for s in writable:
                q = send_queues.get(s)
                if not q:
                    continue
                try:
                    chunk = q[0]
                    sent = s.send(chunk)
                    if sent == len(chunk):
                        q.popleft()
                    else:
                        q[0] = chunk[sent:]
                    queued_bytes[s] = max(0, queued_bytes.get(s, 0) - sent)
                except BlockingIOError:
                    pass
                except Exception as e:
                    print(f"[RNS Hub] Send error: {e}")
                    drop_client(s)

            for s in exceptional:
                drop_client(s)

    except KeyboardInterrupt:
        print("\n[RNS Hub] Stopping...")
    finally:
        for c in list(clients):
            drop_client(c)
        server.close()


if __name__ == "__main__":
    main()
