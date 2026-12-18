import asyncio
import socket
import sys
from pathlib import Path
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import proxy_failover
from proxy_failover import Route


class RouteTest(unittest.TestCase):
    def test_requires_direct_failure_with_healthy_provider_and_ssh(self):
        route = Route()
        for sample in [
            ("", False, True), ("", False, True),
            ("A", False, False), ("A", False, False),
            ("A", False, True), ("B", False, True),
            ("B", True, True), ("B", False, True),
        ]:
            self.assertEqual(route.observe(*sample), "")
            self.assertEqual(route.mode, "direct")
        self.assertEqual(route.observe("B", False, True), "direct_failed_ssh_verified")
        self.assertEqual(route.mode, "ssh")
        self.assertEqual(route.fallback_provider, "B")

    def test_returns_after_two_direct_confirmations_on_changed_ip(self):
        route = Route("ssh", "A")
        for sample in [
            ("A", True, True), ("A", True, True),
            ("B", False, True), ("B", True, True),
            ("C", True, True), ("", True, True),
            ("C", True, True),
        ]:
            self.assertEqual(route.observe(*sample), "")
            self.assertEqual(route.mode, "ssh")
        self.assertEqual(route.observe("C", True, True), "provider_changed_direct_verified")
        self.assertEqual(route.mode, "direct")

    def test_initial_ssh_remembers_first_known_ip(self):
        route = Route("ssh")
        route.observe("", False, True)
        route.observe("A", True, True)
        route.observe("A", True, True)
        self.assertEqual(route.mode, "ssh")
        self.assertEqual(route.fallback_provider, "A")


class RelayTest(unittest.IsolatedAsyncioTestCase):
    async def open_relay(self, upstream):
        client_sock, inbound_sock = socket.socketpair()
        outbound_sock, server_sock = socket.socketpair()
        client = await asyncio.open_connection(sock=client_sock)
        inbound = await asyncio.open_connection(sock=inbound_sock)
        outbound = await asyncio.open_connection(sock=outbound_sock)
        server = await asyncio.open_connection(sock=server_sock)
        for _, writer in (client, inbound, outbound, server):
            self.addCleanup(writer.close)
        relay = asyncio.create_task(proxy_failover.forward_streams(*inbound, *outbound))
        peer = asyncio.create_task(upstream(*server))
        return client, relay, peer

    async def test_preserves_response_after_client_half_close(self):
        payload = b"response" * 32768

        async def server(reader, writer):
            self.assertEqual(await reader.read(), b"request")
            writer.write(payload)
            await writer.drain()
            writer.close()

        (reader, writer), relay, peer = await self.open_relay(server)
        writer.write(b"request")
        writer.write_eof()
        self.assertEqual(await asyncio.wait_for(reader.read(), 3), payload)
        await asyncio.wait_for(asyncio.gather(relay, peer), 3)

    async def test_releases_both_sockets_when_peer_never_finishes(self):
        release_peer = asyncio.Event()
        peer_closed = asyncio.Event()

        async def server(reader, writer):
            await reader.read()
            await release_peer.wait()
            writer.close()
            peer_closed.set()

        with patch.object(proxy_failover, "HALF_CLOSE_TIMEOUT", .04):
            (reader, writer), relay, peer = await self.open_relay(server)
            writer.write_eof()
            try:
                self.assertEqual(await asyncio.wait_for(reader.read(), 2), b"")
            finally:
                release_peer.set()
            await asyncio.wait_for(peer_closed.wait(), 1)
            await asyncio.wait_for(asyncio.gather(relay, peer), 1)


if __name__ == "__main__":
    unittest.main()
