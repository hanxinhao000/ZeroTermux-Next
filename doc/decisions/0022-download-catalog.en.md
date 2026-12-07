[中文](0022-download-catalog.md)

# 0022 Plugins and rootfs share one catalog on the download site

Status: Accepted, supersedes the "Market" section of [0020](0020-plugin-architecture.en.md)

## Background

The plugin marketplace needs a catalog, and "Download a distribution" in environment creation needs a list; the original ZeroTermux rootfs packages are also on the download site. If plugins and rootfs each had their own catalog, signature and cache, the app would maintain two nearly identical sets of download and verification code, and the download site maintainers would update two places.

The original rootfs packages use the same format as original backup packages: the outer layer is the Termux files under `data/data/com.termux/files`, with the distribution's rootfs embedded in `home` (see [0017](0017-legacy-backup-import.en.md)).

## Decision

- The app gets downloadable content only from the download site. Under the site's root there is one catalog, `catalog.json`, and its signature, `catalog.json.sig`; plugins and rootfs are all listed in this one catalog.
- The download site has two addresses with the same origin and the same content: `https://download.example.org/ZeroTermux-Next/` and `https://mirror.example.org/ZeroTermux-Next/`. File paths are the same as when browsing; requesting a path directly returns the file itself. Both sites support range requests (HTTP 206). The file name `README.md` is not used on the download site (the site treats it as a page).
- Automatic selection: when refreshing the catalog, the app requests both sites at the same time and uses the first result whose signature is valid. When downloading a large file, segments can be fetched from both sites at once; when a segment fails, it is retried from the other site. Every download is checked against `sha256` at the end, so it does not matter which site a part came from.
- Multi-connection downloads: files smaller than 4 MB use a single connection. Larger files are split into ranges and start with 8 connections; every few seconds the total speed is compared, and while it is still rising clearly (more than 10%) more connections are added, up to 24; once it stops rising, the count stays. Segment progress is saved on the device, so after a network interruption or an app restart the download continues from where it stopped. Plugins, rootfs and any later feature that downloads files share this downloader.
- For poor networks (weak signal, frequent drops, high latency, switching between Wi-Fi and mobile data, public networks that require a web sign-in):
  - Resume to the byte: segment progress is written to the device every 256 KB or every 2 seconds; after an interruption a segment continues from the byte where it stopped instead of starting over.
  - If a connection cannot be made within 10 seconds, or no data arrives for 20 seconds, the segment's connection is dropped and reopened instead of waiting for the system's long timeout.
  - Temporary errors are retried with growing intervals (from 1 second up to 30 seconds, with random jitter), alternating between the two sites. Only after 5 minutes without any progress does the download stop, telling the person why; they can continue it.
  - Without a network the download pauses and resumes by itself when the network returns; when the network type changes, connections are reopened right away.
  - Near the end, the remainder of the slowest segment is split among idle connections, so one slow connection does not hold up the whole download.
  - Every response is checked: the status code and `Content-Range` must match the requested range and the content type must not be a web page. A mismatch (for example a public network's sign-in page or the site's error page) is treated as a failure and retried, and is never written to the file.
  - Files larger than 16 MB carry chunk checksums in the catalog: the `chunks` field gives the chunk size (4 MB) and each chunk's SHA256, computed by the catalog generator. Each chunk is verified as soon as it is complete and only chunks that fail are downloaded again; the whole file is still verified at the end.
  - Large downloads run in a foreground service with a notification, so they continue when the app is in the background.
- Signature: ECDSA P-256 / SHA-256 over the raw bytes of `catalog.json`, DER encoded, then Base64. The app has the download site's public key built in and verifies the signature before parsing.
- Catalog format:

```json
{
  "schema": 1,
  "generatedAt": 1765000000,
  "items": [
    {
      "kind": "plugin",
      "id": "dev.example.mirror",
      "origin": "official",
      "version": "1.2.0",
      "url": "plugins/dev.example.mirror-1.2.0.ztplugin",
      "sha256": "…",
      "size": 12345,
      "manifest": { "the complete plugin.json": "…" },
      "developerVerified": true,
      "installs": 25000
    },
    {
      "kind": "rootfs",
      "id": "debian-12-cli",
      "origin": "community",
      "sharedBy": "…",
      "publishedAt": 1714537800,
      "version": "2024.05.01",
      "name": { "en": "Debian 12", "zh": "Debian 12" },
      "summary": { "en": "Command line only", "zh": "仅命令行" },
      "distribution": "debian",
      "release": "12",
      "arch": "arm64",
      "format": "zerotermux-backup",
      "compression": "gz",
      "url": "rootfs/Debian12_cli.tar.gz",
      "sha256": "…",
      "size": 346352489,
      "installedSize": 830413861,
      "chunks": { "size": 4194304, "sha256": ["…", "…"] }
    }
  ]
}
```

- `url` is a path relative to the download site's root, or a full https address. Every download is checked against `sha256` and `size`.
- `origin` tells official items (`official`) from community shares (`community`). Community sharing is a tradition of the original ZeroTermux: people upload packages to the download site, and maintainers review them before adding them to the catalog; community items carry the sharer `sharedBy` and the publication time `publishedAt`. The interface does not mention "download site"; it is still "Download a distribution" and the plugin marketplace. Each item is tagged official or community, and the list can be searched and filtered like the plugin marketplace.
- The rootfs `format` is `zerotermux-backup` (original format), `zerotermux-rootfs` (new distribution export package) or `rootfs-tar` (plain rootfs archive); how each is imported is described in [0023](0023-rootfs-export-format.en.md). `installedSize` is used to check free space before installing.
- Text fields are always objects with both `en` and `zh` ([0021](0021-bilingual-text.en.md)); a plugin's text comes from its manifest.
- The app no longer parses the images.linuxcontainers.org directory pages at run time. Official rootfs images to be offered are fetched and verified by the download site's generator following the upstream process of [0019](0019-upstream-sync.en.md), then written into the catalog.
- The catalog is cached on the device. When the network fails, the app says plainly that it cannot reach the download site; whether to show the last cached content is up to the screen, and the cache time is shown with it.

## Rationale

- One catalog, one signature and one set of download and verification code keep both the app and the download site simpler.
- The original rootfs packages are in the backup package format; listing them in the same catalog lets downloads reuse the import process directly, without a second one.
- The app trusts only the download site's signature. Where a rootfs comes from is vetted by the download site maintainers, and the list people see cannot break because a third-party directory page changed.

## Alternatives considered

- **One catalog for plugins and another for rootfs**: two nearly identical formats and code paths, twice the maintenance.
- **The app reads images.linuxcontainers.org directly**: gets the latest official images, but the list and verification depend on a third-party page structure, and the original rootfs packages cannot be listed.
