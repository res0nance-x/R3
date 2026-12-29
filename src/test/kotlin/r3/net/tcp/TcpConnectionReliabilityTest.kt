package r3.net.tcp

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TcpConnectionReliabilityTest {

	@Test
	fun testTCPNodeConcurrentWritesPreserveCipherOrder() {
		val keyAtoB = ByteArray(32) { (it + 1).toByte() }
		val keyBtoA = ByteArray(32) { (it + 33).toByte() }

		val receivedCount = AtomicInteger(0)
		val totalExpected = 1600
		val allReceived = CountDownLatch(totalExpected)
		val handshakeDone = CountDownLatch(1)

		val serverHandler = SimpleBlockHandler { node, data, _ ->
			if (data.contentEquals("HANDSHAKE".toByteArray())) {
				node.rxCipher = TransportCipher(keyAtoB)
				handshakeDone.countDown()
			} else {
				receivedCount.incrementAndGet()
				allReceived.countDown()
			}
		}

		val server = TCPServer(serverHandler, address = InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
		server.start(true)
		val port = server.socketServer.localPort

		val clientSock = Socket("127.0.0.1", port)
		val clientHandler = SimpleBlockHandler { _, _, _ -> }
		val client = TCPNode(clientSock, clientHandler)
		client.rxCipher = TransportCipher(keyBtoA)
		client.sendHandshakeResponseAndEnableTx("HANDSHAKE".toByteArray(), TransportCipher(keyAtoB))

		assertTrue(handshakeDone.await(5, TimeUnit.SECONDS), "Handshake should complete")

		val pool = Executors.newFixedThreadPool(6)
		try {
			val start = CountDownLatch(1)
			val payload = ByteArray(4096) { 0x42 }
			repeat(totalExpected) { i ->
				pool.submit {
					start.await()
					val id = (i + 1).toLong()
					val block = TCPBlock(id, payload, true)
					if (i % 7 == 0) {
						client.sendPriority(block)
					} else {
						client.send(block)
					}
				}
			}
			start.countDown()
			assertTrue(
				allReceived.await(15, TimeUnit.SECONDS),
				"Expected all $totalExpected encrypted blocks, got ${receivedCount.get()}"
			)
			assertFalse(client.isClosed(), "Client connection must remain open after concurrent encrypted writes")
		} finally {
			pool.shutdownNow()
			client.close()
			server.close()
		}
	}

	@Test
	fun testTCPNodeCloseInvokesOnCloseExactlyOnce() {
		val server = TCPServer(SimpleBlockHandler(), address = InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
		server.start(true)
		val sock = Socket("127.0.0.1", server.socketServer.localPort)
		val node = TCPNode(sock, SimpleBlockHandler())

		val closeCalls = AtomicInteger(0)
		node.onClose = { closeCalls.incrementAndGet() }

		val pool = Executors.newFixedThreadPool(8)
		try {
			val start = CountDownLatch(1)
			val done = CountDownLatch(8)
			repeat(8) {
				pool.submit {
					try {
						start.await()
						node.close()
					} finally {
						done.countDown()
					}
				}
			}
			start.countDown()
			assertTrue(done.await(5, TimeUnit.SECONDS))
			assertEquals(1, closeCalls.get(), "onClose must be invoked exactly once")
		} finally {
			pool.shutdownNow()
			server.close()
		}
	}

	@Test
	fun testTCPServerDefaultNodeListIsThreadSafeAndOnAcceptFailureCleansUp() {
		val acceptCount = AtomicInteger(0)
		val accepted = CountDownLatch(1)
		val server = TCPServer(
			blockHandler = SimpleBlockHandler(),
			address = InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
			onAccept = {
				if (acceptCount.incrementAndGet() == 1) {
					throw IllegalStateException("Simulated onAccept failure")
				}
				accepted.countDown()
			}
		)
		assertTrue(server.nodeList is CopyOnWriteArrayList, "Default nodeList should be CopyOnWriteArrayList")
		server.start(true)
		val port = server.socketServer.localPort

		val s1 = Socket("127.0.0.1", port)
		Thread.sleep(150)
		assertEquals(0, server.nodeList.size, "Failed onAccept node must be removed from nodeList")

		val s2 = Socket("127.0.0.1", port)
		try {
			assertTrue(accepted.await(5, TimeUnit.SECONDS), "Server must stay healthy after onAccept error")
			assertEquals(1, server.nodeList.size)
		} finally {
			s1.close()
			s2.close()
			server.close()
		}
	}
}
