Used by GraffitiCore (and other projects)

`R3` is the base layer providing networking primitives, cryptography, content handling, UPnP port mapping, and lightweight HTTP/WebSocket serving.

* **Embedded/Vendorized Packages**:
  * `org.nanohttpd.*`: Lightweight HTTP server & WebSocket engine
  * `r3.org.json.*`: JSON parser and object serialization.
* **Core Subsystems Provided**:
  * `r3.net`: Socket, IP discovery, and JSON communication.
  * `r3.http`: Request routing, captive portal, range requests, file and resource handlers.
  * `r3.pack`: Pack file format packaging, hashing, and streaming (see [BinaryPack Specification](docs/BINARY_PACK_SPEC.md)).
  * `r3.encryption` & `r3.pke`: Asymmetric and symmetric cryptography (AES, RSA, ECC).
  * `r3.upnp`: UPnP Gateway discovery and NAT port mapping.

### License

Original `R3` code is licensed under the [MIT License](LICENSE).

Embedded third-party packages retain their original licenses:
- `org.nanohttpd.*` (NanoHTTPD / NanoWSD `.java` sources): **BSD 3-Clause License** (`WebSocketManager.kt` is original MIT-licensed code)
- `r3.org.json.*` (JSON-java): **Public Domain**
- `r3.upnp.*` (WaifUPnP): **GNU Lesser General Public License v2.1 or later (`LGPL-2.1-or-later`)**

See [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) for full license texts and attribution details.

