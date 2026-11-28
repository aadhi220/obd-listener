"""Server sockets that fail loudly when their port is taken.

On Windows, SO_REUSEADDR (which Python's HTTP and TCP servers set by default) lets a second server bind a port
another program is already listening on. The second server then "starts" fine but never gets any traffic: a
second dashboard looks up and running while the browser keeps talking to the first one. Using
SO_EXCLUSIVEADDRUSE instead makes the bind fail, so the error is clear (and the sync listener can fall back to
another port).
"""
from __future__ import annotations

import socket
import socketserver
import sys
from http.server import ThreadingHTTPServer

WINDOWS = sys.platform == "win32"


class ExclusivePortMixin:
    allow_reuse_address = not WINDOWS

    def server_bind(self):
        if WINDOWS and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()


class ExclusiveHTTPServer(ExclusivePortMixin, ThreadingHTTPServer):
    daemon_threads = True


class ExclusiveTCPServer(ExclusivePortMixin, socketserver.ThreadingTCPServer):
    daemon_threads = True
