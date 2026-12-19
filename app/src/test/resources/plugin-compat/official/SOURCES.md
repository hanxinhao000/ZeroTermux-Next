# Official plugin packages (compatibility corpus)

These `.ztplugin` files are the packages the project has published for the official
plugins. They are copied byte for byte from the release channel. None of them was
rebuilt or repacked, so their zip entries, modes and compression are the published ones.
Each file is stored as `<plugin id>/<version>.ztplugin`.

Source of every package: the project's published release package for that plugin version,
taken from the release channel as served to the app.

| Package | Size (bytes) | SHA-256 |
| --- | ---: | --- |
| dev.zerotermux.locale/1.0.2.ztplugin | 15990 | 6594aa95de60cbda8a1d7495407851840e2663a963bfd031043e3ffcd208a38a |
| dev.zerotermux.locale/1.0.3.ztplugin | 16635 | d5def67e579c3a77b275e7b9c708dc80d4aee526c0063c4983c516ae503522a7 |
| dev.zerotermux.mirrors/1.2.0.ztplugin | 49138 | 525770dea9809efa3489608931d8a027aeb821d06632103ef5767cecee4f86ad |
| dev.zerotermux.mirrors/1.2.1.ztplugin | 49436 | 98adee0004df050bdb131799b5944a577239591b45115b160b2eac0f22bc56a9 |
| dev.zerotermux.shell/1.0.0.ztplugin | 15918 | 2105c5191f19ff53cc41087da975784eb5bd4a55dbdcc18e91f5cc23df5781c6 |
| dev.zerotermux.shell/1.0.1.ztplugin | 16148 | 247b31cb0a1a6bb715c9bc84769c84cafeca246cc730a2ad6ae51e4056dc304b |
| dev.zerotermux.termux-config/1.0.0.ztplugin | 16338 | 376cac5fff34fa12e3733326b5a9672e7ac4980538396689338b1e57ae7f8b08 |
| dev.zerotermux.termux-config/1.0.1.ztplugin | 16657 | 732aae4a60dacc902e3dc27448dfd456c38047efc0f9bf3bf5eca7252efe10a6 |

The current version of each plugin (locale 1.0.3, mirrors 1.2.1, shell 1.0.1,
termux-config 1.0.1) matches the entry in the signed catalog the app reads, both in size
and SHA-256. The older versions have no signed record, so their hashes only show that
these are the bytes that were served.

Not included: earlier versions that the release channel does not serve. Locale 1.0.0 and
1.0.1, and mirrors 1.0.0 through 1.1.3, are missing there.

Community plugins: the signed catalog lists no community plugin entries, so none is
included.
