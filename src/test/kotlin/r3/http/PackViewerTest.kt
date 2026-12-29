package r3.http

import r3.content.BinaryContent
import r3.org.json.JSONArray
import r3.org.json.JSONObject
import r3.pack.RAMPack
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PackViewerTest {

	private data class HttpResult(val status: Int, val body: String, val csp: String?)

	private fun httpGet(port: Int, path: String): HttpResult {
		val conn = URI("http://localhost:$port$path").toURL().openConnection() as HttpURLConnection
		conn.requestMethod = "GET"
		conn.instanceFollowRedirects = false
		conn.connectTimeout = 5000
		conn.readTimeout = 5000
		return try {
			val status = conn.responseCode
			val stream = if (status < 400) conn.inputStream else conn.errorStream
			val body = stream?.use { it.readBytes().decodeToString() } ?: ""
			HttpResult(status, body, conn.getHeaderField("Content-Security-Policy"))
		} finally {
			conn.disconnect()
		}
	}

	private fun withServer(handlers: List<ContentHandler>, block: (Int) -> Unit) {
		val tmpDir: File = createTempDirectory("r3-packviewer-test-").toFile()
		val ws = WebServer("localhost", 0, tmpDir)
		ws.handlers.addAll(handlers)
		ws.start(0, true)
		try {
			block(ws.listeningPort)
		} finally {
			ws.stop()
			tmpDir.deleteRecursively()
		}
	}

	@Test
	fun testLoadViewerResource() {
		val bytes = PackViewer.loadViewerHtmlBytes()
		assertTrue(bytes.isNotEmpty())
		val html = bytes.decodeToString()
		assertTrue(html.contains("""<meta name="graffiti-pack-viewer" content="true">"""))
		assertTrue(html.contains("SEARCH_MACROS"))
		assertTrue(html.contains("searchErrorHint"))
		assertTrue(html.contains("evaluateSearch"))
		assertTrue(html.contains("markdown-viewer"))
		assertTrue(html.contains("downloadBtn"))

		val content = PackViewer.loadViewerContent()
		assertEquals("index.html", content.path)
		assertEquals("html", content.ext)

		val defaultPack = PackViewer.createDefaultTemplatePack()
		assertEquals(1, defaultPack.count())
	}

	@Test
	fun testCreateHandlersWebsitePackDefaultRoot() {
		val pack = RAMPack(
			listOf(
				BinaryContent("<html><body>Site Home</body></html>".toByteArray(), "index.html", "html"),
				BinaryContent(byteArrayOf(1, 2, 3, 4), "photo.jpg", "jpg")
			)
		)
		withServer(PackViewer.createHandlers(pack, packName = "site.pack", serveViewerAtRoot = false)) { port ->
			val viewerRes = httpGet(port, PackViewer.VIEWER_PATH)
			assertEquals(200, viewerRes.status)
			assertTrue(viewerRes.body.contains("graffiti-pack-viewer"))
			assertTrue(viewerRes.csp?.contains("connect-src 'self'") == true)

			val infoRes = httpGet(port, PackViewer.INFO_PATH)
			assertEquals(200, infoRes.status)
			assertEquals("site.pack", JSONObject(infoRes.body).getString("name"))

			val listRes = httpGet(port, "/pack_list")
			assertEquals(200, listRes.status)
			val listJson = JSONArray(listRes.body)
			val paths = (0 until listJson.length()).map { listJson.getJSONObject(it).getString("path") }
			assertTrue(paths.containsAll(listOf("index.html", "photo.jpg")))

			val siteRes = httpGet(port, "/index.html")
			assertEquals(200, siteRes.status)
			assertTrue(siteRes.body.contains("Site Home"))

			val rootRes = httpGet(port, "/")
			assertEquals(200, rootRes.status)
			assertTrue(rootRes.body.contains("url=index.html"))
		}
	}

	@Test
	fun testCreateHandlersServeViewerAtRoot() {
		val pack = RAMPack(
			listOf(
				BinaryContent("<html><body>Site Home</body></html>".toByteArray(), "index.html", "html")
			)
		)
		withServer(PackViewer.createHandlers(pack, packName = "site.pack", serveViewerAtRoot = true)) { port ->
			val rootRes = httpGet(port, "/")
			assertEquals(200, rootRes.status)
			assertTrue(rootRes.body.contains("graffiti-pack-viewer"))
			assertTrue(rootRes.csp?.contains("connect-src 'self'") == true)

			val viewerRes = httpGet(port, PackViewer.VIEWER_PATH)
			assertEquals(200, viewerRes.status)
			assertTrue(viewerRes.body.contains("graffiti-pack-viewer"))
			assertTrue(viewerRes.csp?.contains("connect-src 'self'") == true)

			val siteRes = httpGet(port, "/index.html")
			assertEquals(200, siteRes.status)
			assertTrue(siteRes.body.contains("Site Home"))
		}
	}

	@Test
	fun testCreateHandlersFallbackWithoutIndexHtml() {
		val pack = RAMPack(
			listOf(
				BinaryContent("Hello Notes".toByteArray(), "notes.txt", "txt")
			)
		)
		withServer(PackViewer.createHandlers(pack, packName = "notes.pack")) { port ->
			val indexRes = httpGet(port, "/index.html")
			assertEquals(200, indexRes.status)
			assertTrue(indexRes.body.contains("graffiti-pack-viewer"))

			val notesRes = httpGet(port, "/notes.txt")
			assertEquals(200, notesRes.status)
			assertEquals("Hello Notes", notesRes.body)
		}
	}

	@Test
	fun testCreateHandlersTemplateOverridePreservesPackList() {
		val pack = RAMPack(
			listOf(
				BinaryContent("Pack Index".toByteArray(), "index.html", "html"),
				BinaryContent("hello".toByteArray(), "media.txt", "txt")
			)
		)
		val templatePack = RAMPack(
			listOf(
				BinaryContent("Custom Template".toByteArray(), "index.html", "html")
			)
		)
		withServer(
			PackViewer.createHandlers(
				pack = pack,
				packName = "custom.pack",
				templatePack = templatePack,
				overrideTemplate = true
			)
		) { port ->
			val indexRes = httpGet(port, "/index.html")
			assertEquals(200, indexRes.status)
			assertEquals("Custom Template", indexRes.body)

			val listRes = httpGet(port, "/pack_list")
			assertEquals(200, listRes.status)
			val listJson = JSONArray(listRes.body)
			assertEquals(2, listJson.length())
			val paths = (0 until listJson.length()).map { listJson.getJSONObject(it).getString("path") }
			assertTrue(paths.containsAll(listOf("index.html", "media.txt")))

			val viewerRes = httpGet(port, PackViewer.VIEWER_PATH)
			assertEquals(200, viewerRes.status)
			assertTrue(viewerRes.body.contains("graffiti-pack-viewer"))
		}
	}

	@Test
	fun testCreateHandlersCustomViewerContentProvider() {
		val pack = RAMPack(
			listOf(
				BinaryContent("data".toByteArray(), "file.txt", "txt")
			)
		)
		val customHandlers = PackViewer.createHandlers(
			pack = pack,
			packName = "custom-viewer.pack",
			viewerContentProvider = { BinaryContent("custom-viewer".toByteArray(), "index.html", "html") }
		)
		withServer(customHandlers) { port ->
			val viewerRes = httpGet(port, PackViewer.VIEWER_PATH)
			assertEquals(200, viewerRes.status)
			assertEquals("custom-viewer", viewerRes.body)
		}
	}
}
